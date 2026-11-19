package tserver.launcher.cluster

import tserver.launcher.deployment.DeploymentCleanup
import com.google.gson.*
import com.sun.net.httpserver.HttpServer
import tserver.room.*
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.*
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.*

internal data class TimedRoomReport(val descriptor: RoomDescriptor, val sequence: Long, val remainingNanos: Long)

/** Explicit versioned JSON envelope. No engine objects or domain classes are deserialized by Gson. */
internal object RoomWire {
    val gson = Gson()
    fun obj(vararg fields: Pair<String, Any?>): JsonObject = JsonObject().apply {
        fields.forEach { (k,v) -> add(k, gson.toJsonTree(v)) }
    }
    fun ref(ref: RoomRef) = obj("cluster" to ref.server.cluster.value, "server" to ref.server.server.value, "instance" to ref.instance.value)
    fun ref(o: JsonObject) = RoomRef(ServerRef(ClusterId(o.str("cluster")), ServerId(o.str("server"))), RoomInstanceId(o.str("instance")))
    fun connection(ref: ConnectionRef) = ref(ref.room).apply { addProperty("connection", ref.id.value) }
    fun connection(o: JsonObject) = ConnectionRef(ref(o), ConnectionId(o.str("connection")))
    fun endpoint(e: RedirectEndpoint) = obj("host" to e.host, "port" to e.port, "query" to e.query)
    fun endpoint(o: JsonObject) = RedirectEndpoint(o.str("host"), o.get("port").asInt, o.get("query")?.takeUnless { it.isJsonNull }?.asString)
    fun ok(value: JsonElement = JsonNull.INSTANCE) = obj("version" to 1, "status" to "VALUE").apply { add("value", value) }
    fun reject(reason: RoomFailure) = obj("version" to 1, "status" to reason.name)
    fun descriptor(d: RoomDescriptor) = ref(d.ref).apply {
        addProperty("spec", d.spec.id.value); addProperty("role", d.spec.role.name)
        addProperty("protocol", d.spec.compatibility.protocol); addProperty("content", d.spec.compatibility.content)
        addProperty("mode", (d.spec as? EntryRoomSpec)?.mode?.name)
        addProperty("lifecycle", d.lifecycle.name); addProperty("phase", d.gamePhase?.name)
        addProperty("admission", d.admission.name); addProperty("limit", d.capacity.limit)
        addProperty("occupied", d.capacity.occupied); addProperty("pending", d.capacity.pending)
        d.endpoint?.let { add("endpoint", endpoint(it)) }
        add("capabilities", gson.toJsonTree(d.capabilities.map { it.name })); add("pools", gson.toJsonTree(d.pools.map { it.value }))
    }
    fun timed(report: TimedRoomReport) = descriptor(report.descriptor).apply {
        addProperty("sampleSchema", 1)
        addProperty("sampleSequence", report.sequence)
        addProperty("sampleRemainingNanos", report.remainingNanos)
    }
    fun timed(o: JsonObject): TimedRoomReport {
        require(o.get("sampleSchema")?.asInt == 1) { "Unsupported room sample schema" }
        val seq = o.get("sampleSequence").asLong
        val remaining = o.get("sampleRemainingNanos").asLong
        require(seq >= 0 && remaining in 0..TimeUnit.SECONDS.toNanos(5))
        return TimedRoomReport(descriptor(o), seq, remaining)
    }
    fun descriptor(o: JsonObject): RoomDescriptor {
        val compatibility = CompatibilityKey(o.str("protocol"), o.str("content"))
        val spec = if (o.str("role") == "GAME") GameRoomSpec(RoomSpecId(o.str("spec")), compatibility)
            else EntryRoomSpec(RoomSpecId(o.str("spec")), compatibility, EntryMode.valueOf(o.str("mode")))
        return RoomDescriptor(ref(o), spec, RoomLifecycle.valueOf(o.str("lifecycle")),
            o.get("phase")?.takeUnless { it.isJsonNull }?.asString?.let(GamePhase::valueOf), AdmissionMode.valueOf(o.str("admission")),
            RoomCapacity(o.get("limit").asInt, o.get("occupied").asInt, o.get("pending").asInt),
            o.getAsJsonObject("endpoint")?.let(::endpoint), o.getAsJsonArray("capabilities").map { RoomCapability.valueOf(it.asString) }.toSet(),
            o.getAsJsonArray("pools").map { PoolId(it.asString) }.toSet())
    }
}
internal fun JsonObject.str(key: String): String = requireNotNull(get(key)) { "Missing $key" }.asString

/** Bounded authenticated control service. Handlers never include credentials in error output. */
internal class RoomControlServer(bind: InetSocketAddress, token: String,
    private val credentials: Map<String, String> = emptyMap(),
    private val preserveResponseNulls: (JsonObject) -> Boolean = { false },
    private val handler: (JsonObject) -> JsonObject) : AutoCloseable {
    constructor(bind: InetSocketAddress, token: String, credentials: Map<String, String>,
        handler: (JsonObject) -> JsonObject) : this(bind, token, credentials, { false }, handler)

    // A rejected constructor cannot be closed; validate before acquiring a listener or executor.
    init {
        require(token.length >= 24)
        require("admin" !in credentials) { "Admin is reserved for the primary credential" }
        require(credentials.values.all { it.length >= 24 } && (credentials.values + token).distinct().size == credentials.size + 1)
    }
    private val bindAddress = bind
    private val secret = "Bearer $token".toByteArray(UTF_8)
    private val stateLock = Any()
    private var startAttempted = false
    private var closed = false
    private var executor: ExecutorService? = null
    private var server: HttpServer? = null
    @Volatile private var actualAddress: InetSocketAddress? = null
    val address: InetSocketAddress get() = checkNotNull(actualAddress) { "Room control server has not started" }

    private fun installHandler(server: HttpServer) {
        server.createContext("/v1/rooms") { exchange ->
            try {
                val supplied = exchange.requestHeaders.getFirst("Authorization").orEmpty().toByteArray(UTF_8)
                val principal = if (MessageDigest.isEqual(secret, supplied)) "admin" else credentials.entries.firstOrNull {
                    MessageDigest.isEqual(("Bearer " + it.value).toByteArray(UTF_8), supplied)
                }?.key
                if (principal == null) { exchange.sendResponseHeaders(401, -1); return@createContext }
                if (exchange.requestMethod != "POST" || exchange.requestURI.path != "/v1/rooms") {
                    exchange.sendResponseHeaders(405, -1); return@createContext
                }
                val bytes = exchange.requestBody.readNBytes(65537)
                if (bytes.size > 65536) { exchange.sendResponseHeaders(413, -1); return@createContext }
                var preserveNulls = false
                val result = try {
                    val request = JsonParser.parseString(String(bytes, UTF_8)).asJsonObject
                    require(request.get("version").asInt == 1)
                    require(request.str("requestId").matches(Regex("[A-Za-z0-9_.-]{1,128}")))
                    request.addProperty("_principal", principal)
                    preserveNulls = preserveResponseNulls(request)
                    if (request.str("op") in setOf("command", "command-result", "command-context") && principal != "admin")
                        RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
                    else handler(request)
                } catch (_: Exception) { RoomWire.reject(RoomFailure.INVALID_ARGUMENT) }
                // New response contracts can opt in without changing legacy optional-field encoding.
                val output = (if (preserveNulls) result.toString() else RoomWire.gson.toJson(result)).toByteArray(UTF_8)
                exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
                exchange.sendResponseHeaders(200, output.size.toLong())
                exchange.responseBody.write(output)
            } finally { exchange.close() }
        }
    }
    fun start() {
        var created: HttpServer? = null
        var workers: ExecutorService? = null
        val failure = synchronized(stateLock) {
            check(!closed && !startAttempted) { "Room control server cannot be started again" }
            startAttempted = true
            try {
                val newExecutor = ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(64),
                    ThreadFactory { Thread(it, "room-control").apply { isDaemon = true } }, ThreadPoolExecutor.AbortPolicy())
                    .also { workers = it }
                val newServer = HttpServer.create().also { created = it }
                newServer.executor = newExecutor
                installHandler(newServer)
                // No user setup between bind and start. A JDK dispatcher-thread creation failure
                // after bind still has the JDK limitation: stop cannot guarantee selector FD release.
                newServer.bind(bindAddress, 32)
                newServer.start()
                actualAddress = newServer.address
                server = newServer
                executor = newExecutor
                null
            } catch (error: Throwable) {
                closed = true
                error
            }
        }
        // Unpublished startup resources must also be released outside the lifecycle lock.
        if (failure != null) releaseResources(created, workers, failure)
    }

    override fun close() {
        val resources = synchronized(stateLock) {
            if (closed) return
            closed = true
            (server to executor).also {
                server = null
                executor = null
            }
        }
        // stop may wait for the dispatcher; handlers must remain free to read address or close.
        releaseResources(resources.first, resources.second)
    }

    private fun releaseResources(server: HttpServer?, executor: ExecutorService?, primary: Throwable? = null) {
        val cleanup = DeploymentCleanup()
        cleanup.release { server?.stop(0) }
        cleanup.release { executor?.shutdownNow() }
        cleanup.finish(primary)
    }
}

internal class RoomControlClient(private val uri: URI, private val token: String) : AutoCloseable {
    init {
        require(token.length >= 24)
        require(uri.scheme == "https" || uri.scheme == "http" && uri.hasControlLoopbackHost()) {
            "Remote control requires HTTPS"
        }
        require(uri.userInfo == null && uri.query == null && uri.fragment == null)
    }
    private val executor = Executors.newFixedThreadPool(2) { Thread(it, "room-rpc").apply { isDaemon = true } }
    private val client = HttpClient.newBuilder().executor(executor).connectTimeout(Duration.ofSeconds(2)).build()
    fun call(op: String, body: JsonObject = JsonObject(), requestId: String = java.util.UUID.randomUUID().toString()): CompletableFuture<JsonObject> {
        val request = body.deepCopy().apply { addProperty("version", 1); addProperty("op", op); addProperty("requestId", requestId) }
        return client.sendAsync(HttpRequest.newBuilder(uri.resolve("/v1/rooms"))
            .timeout(Duration.ofSeconds(4)).header("Authorization", "Bearer $token").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(RoomWire.gson.toJson(request), UTF_8)).build(), HttpResponse.BodyHandlers.ofString(UTF_8))
            .thenApply { response ->
                require(response.statusCode() == 200 && response.body().length <= 1_048_576)
                JsonParser.parseString(response.body()).asJsonObject.also { require(it.get("version").asInt == 1) }
            }
    }
    /** Query the original operation after an uncertain response; never repeat the mutation. */
    fun awaitCall(op: String, body: JsonObject, requestId: String): CompletableFuture<JsonObject> {
        val started = System.nanoTime()
        fun follow(reply: JsonObject): CompletableFuture<JsonObject> {
            if (reply.str("status") != "OUTCOME_UNKNOWN" || System.nanoTime() - started > TimeUnit.SECONDS.toNanos(8))
                return CompletableFuture.completedFuture(reply)
            return CompletableFuture.supplyAsync({ Unit }, CompletableFuture.delayedExecutor(100, TimeUnit.MILLISECONDS))
                .thenCompose { call("operation", RoomWire.obj("operationId" to requestId).apply {
                    listOf("epoch","lease","target").forEach { key -> body.get(key)?.let { add(key,it.deepCopy()) } }
                }) }.thenCompose(::follow)
        }
        return call(op, body, requestId).thenCompose(::follow)
    }
    override fun close() { client.close(); executor.shutdownNow() }
}
