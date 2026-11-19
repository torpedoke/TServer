package tserver.launcher.cluster

import tserver.launcher.bootstrap.ServerDirectory
import com.google.gson.*
import tserver.room.*
import tserver.runtime.room.*
import java.net.InetSocketAddress
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** A single coordinator owns the lease directory; targets remain the only admission authority. */
internal class ClusterCoordinator(private val config: ClusterConfiguration, private val store: DurableControlStore,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private data class TimedEntry(val descriptor: RoomDescriptor, val sequence: Long, val expiresAt: Long)
    private class Member(val id: ServerId, val instance: String, val generation: Long, val lease: String,
        val callback: RoomControlClient, var refreshed: Long) {
        var sequence = -1L
        var reportHash = ""
        var rooms = emptyList<TimedEntry>()
        val sampleHistory = mutableMapOf<RoomRef, TimedEntry>()
        var challenge = UUID.randomUUID().toString()
        var challengeAt = refreshed
    }
    private class Operation(val owner: String, val fingerprint: String, val created: Long,
        @Volatile var result: JsonObject = RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN))
    val epoch = "${config.id}-${store.nextGeneration("coordinator")}-${UUID.randomUUID()}"
    private val members = mutableMapOf<ServerId, Member>()
    private val fences = store.rows("member-fence").toMutableMap()
    // Short-lived RPC receipts only. Reservation ownership and replay evidence stay in SQLite.
    private val operations = ConcurrentHashMap<String, Operation>()
    private val gateways = config.gateways.associate { it.cluster to RoomControlClient(it.url,it.token) }
    private val stopping = AtomicBoolean(false)
    private val credentials = config.members.associate { "server:${it.server.value}" to it.token } +
        config.trustedGateways.mapKeys { "gateway:${it.key.value}" }
    private val server = RoomControlServer(InetSocketAddress(config.bind,config.port),config.adminToken,credentials,::handle)
    val address get() = server.address
    fun start() = server.start()
    private fun live(m: Member) = nanoTime() - m.refreshed < TimeUnit.MILLISECONDS.toNanos(config.leaseMillis)
    @Synchronized private fun active(o: JsonObject): Member? {
        val principal = o.str("_principal")
        if (!principal.startsWith("server:")) return null
        return members[ServerId(principal.removePrefix("server:"))]?.takeIf {
            live(it) && o.get("epoch")?.asString == epoch && o.get("lease")?.asString == it.lease
        }
    }
    @Synchronized private fun directory(): List<RoomDescriptor> = members.values.filter(::live)
        .flatMap { member -> member.rooms.filter { nanoTime() < it.expiresAt }.map { it.descriptor } }
    @Synchronized private fun directoryJson() = JsonArray().apply {
        val now = nanoTime()
        members.values.filter(::live).flatMap { it.rooms }.filter { now < it.expiresAt }.forEach {
            add(RoomWire.timed(TimedRoomReport(it.descriptor, it.sequence, it.expiresAt - now)))
        }
    }
    private fun handle(o: JsonObject): JsonObject {
        val op = o.str("op"); val principal = o.str("_principal")
        if (principal == "admin") return when (op) {
            "directory" -> RoomWire.ok(directoryJson())
            "health" -> synchronized(this) { RoomWire.ok(RoomWire.obj("id" to config.id,"epoch" to epoch).apply {
                add("members", JsonArray().apply { members.values.forEach { add(RoomWire.obj("server" to it.id.value,
                    "instance" to it.instance,"generation" to it.generation,"live" to live(it),"sequence" to it.sequence,"rooms" to it.rooms.size)) } })
            }) }
            "shutdown" -> { stopping.set(true); RoomWire.ok() }
            else -> RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        }
        if (op == "register") return register(o)
        if (principal.startsWith("server:") && active(o) == null) return RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        if (op == "report") return report(o)
        if (op == "leave") return synchronized(this) { active(o)?.let { members.remove(it.id); it.rooms = emptyList() }; RoomWire.ok() }
        if (op == "directory") return RoomWire.ok(directoryJson())
        if (op == "operation") return operations[o.str("operationId")]?.takeIf { it.owner == principal }?.result ?: RoomWire.reject(RoomFailure.NOT_FOUND)
        if (op !in setOf("select","reserve","lookup","cancel")) return RoomWire.reject(RoomFailure.UNSUPPORTED)
        val path = o.getAsJsonArray("path")?.map { ClusterId(it.asString) }.orEmpty()
        if (path.size >= 8 || path.distinct().size != path.size || config.cluster in path) return RoomWire.reject(RoomFailure.INVALID_ARGUMENT)
        if (principal.startsWith("gateway:") && path.lastOrNull()?.value != principal.removePrefix("gateway:")) return RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        val targetCluster = if (op == "select") ClusterId(o.str("cluster")) else RoomWire.ref(o.getAsJsonObject("target")).server.cluster
        if (op == "select" && targetCluster == config.cluster) return select(o)
        val requestId = o.str("requestId")
        val fingerprint = ControlFingerprint.of(o)
        synchronized(operations) {
            operations[requestId]?.let { return if (it.owner == principal && it.fingerprint == fingerprint) it.result else RoomWire.reject(RoomFailure.KEY_CONFLICT) }
            if (operations.size >= 4096) return RoomWire.reject(RoomFailure.LIMIT_REACHED)
            val failure = authorizeAdmission(o,op)
            if (failure != null) return RoomWire.reject(failure)
            val record = Operation(principal,fingerprint,nanoTime())
            operations[requestId] = record
            val future = if (targetCluster != config.cluster) {
                val gateway = gateways[targetCluster] ?: run { record.result = RoomWire.reject(RoomFailure.NOT_FOUND); return record.result }
                gateway.awaitCall(op,o.deepCopy().apply {
                    remove("epoch"); remove("lease"); remove("_principal")
                    add("path", JsonArray().apply { path.forEach { add(it.value) }; add(config.cluster.value) })
                },requestId)
            } else {
                val target = RoomWire.ref(o.getAsJsonObject("target"))
                val member = synchronized(this) { members[target.server.server]?.takeIf(::live) }
                    ?: run { record.result = RoomWire.reject(RoomFailure.UNAVAILABLE); return record.result }
                if (op == "reserve" && directory().none { it.ref == target && it.acceptsNewPlayers }) {
                    record.result = RoomWire.reject(RoomFailure.NOT_READY); return record.result
                }
                member.callback.awaitCall(op,o.deepCopy().apply {
                    remove("_principal"); addProperty("epoch",epoch); addProperty("lease",member.lease)
                },requestId)
            }
            future.whenComplete { reply, _ -> record.result = reply ?: RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN) }
            return record.result
        }
    }
    @Synchronized private fun register(o: JsonObject): JsonObject {
        val principal = o.str("_principal")
        val memberConfig = config.members.firstOrNull { principal == "server:${it.server.value}" } ?: return RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        if (o.str("coordinator") != config.id || o.str("cluster") != config.cluster.value || o.str("server") != memberConfig.server.value)
            return RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        val instance = ServerInstanceId(o.str("instance")).value
        val generation = o.get("generation").asLong; require(generation > 0)
        val callbackToken = o.str("callbackToken").also { require(it.length in 24..256) }
        val old = fences[memberConfig.server.value]
        if (old != null && (generation < old.get("generation").asLong || generation == old.get("generation").asLong && instance != old.str("instance")))
            return RoomWire.reject(RoomFailure.STALE_ROOM)
        members[memberConfig.server]?.takeIf { it.instance == instance && it.generation == generation && live(it) }?.let { return grant(it) }
        val fence = RoomWire.obj("generation" to generation,"instance" to instance)
        store.put("member-fence",memberConfig.server.value,fence) // commit the fence before granting ownership
        fences[memberConfig.server.value] = fence
        val member = Member(memberConfig.server,instance,generation,UUID.randomUUID().toString(),RoomControlClient(memberConfig.url,callbackToken),nanoTime())
        members.put(member.id,member)?.let { oldMember -> CompletableFuture.runAsync { oldMember.callback.close() } }
        return grant(member)
    }
    private fun grant(m: Member) = RoomWire.ok(RoomWire.obj("coordinator" to config.id,"epoch" to epoch,"lease" to m.lease,"leaseMs" to config.leaseMillis,
        "freshnessChallenge" to m.challenge, "reportSequence" to m.sequence))
    @Synchronized private fun report(o: JsonObject): JsonObject {
        val member = active(o) ?: return RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        if (o.str("instance") != member.instance || o.get("generation").asLong != member.generation) return RoomWire.reject(RoomFailure.STALE_ROOM)
        val sequence = o.get("sequence").asLong; require(sequence >= 0)
        val reports = o.getAsJsonArray("rooms").map { RoomWire.timed(it.asJsonObject) }
        require(reports.size <= 64 && reports.all { it.descriptor.ref.server == ServerRef(config.cluster,member.id) } &&
            reports.map { it.descriptor.ref }.distinct().size == reports.size && reports.map { it.descriptor.spec.id }.distinct().size == reports.size)
        require(directory().count { it.ref.server.server != member.id } + reports.size <= 1024)
        val hash = digest(RoomWire.gson.toJson(o.get("rooms")))
        if (sequence < member.sequence || sequence == member.sequence && hash != member.reportHash) return RoomWire.reject(RoomFailure.KEY_CONFLICT)
        if (sequence > member.sequence) {
            if (o.get("freshnessChallenge")?.asString != member.challenge) return RoomWire.reject(RoomFailure.STALE_ROOM)
            val previous = member.sampleHistory
            if ((previous.keys + reports.map { it.descriptor.ref }).size > 4096) return RoomWire.reject(RoomFailure.LIMIT_REACHED)
            if (reports.any { report -> previous[report.descriptor.ref]?.let { report.sequence < it.sequence } == true })
                return RoomWire.reject(RoomFailure.KEY_CONFLICT)
            member.rooms = reports.map { report ->
                val previousEntry = previous[report.descriptor.ref]
                val deadline = member.challengeAt + report.remainingNanos
                TimedEntry(report.descriptor, report.sequence,
                    if (previousEntry?.sequence == report.sequence) minOf(previousEntry.expiresAt, deadline) else deadline)
            }
            member.rooms.forEach { member.sampleHistory[it.descriptor.ref] = it }
            member.sequence = sequence; member.reportHash = hash; member.refreshed = nanoTime()
            member.challenge = UUID.randomUUID().toString(); member.challengeAt = nanoTime()
        }
        return RoomWire.ok(RoomWire.obj("coordinator" to config.id,"epoch" to epoch,"leaseMs" to config.leaseMillis,
            "freshnessChallenge" to member.challenge).apply { add("rooms",directoryJson()) })
    }
    private fun select(o: JsonObject): JsonObject {
        val target = o.getAsJsonObject("room")?.let { JoinTarget.Room(RoomWire.ref(it)) } ?:
            JoinTarget.Pool(PoolRef(config.cluster,PoolId(o.str("pool"))))
        val view = object : RoomDirectory {
            override fun rooms() = directory()
            override fun find(ref: RoomRef) = directory().firstOrNull { it.ref == ref }
        }
        return when (val result = DirectoryTargetSelector(view).select(RouteRequest(target,CompatibilityKey(o.str("protocol"),o.str("content")))).poll()) {
            is RoomResult.Value -> RoomWire.ok(RoomWire.ref((result.value as SelectedTarget.Managed).room))
            is RoomResult.Rejected -> RoomWire.reject(result.reason)
            else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
        }
    }
    @Synchronized private fun authorizeAdmission(o: JsonObject, op: String): RoomFailure? {
        if (op == "select") return null
        val id = TransferId(o.str("transfer")); val owner = o.str("_principal")
        val target = RoomWire.ref(o.getAsJsonObject("target"))
        val prior = store.get("cluster-reservation",id.value)
        if (op != "reserve") return when {
            prior == null -> RoomFailure.NOT_FOUND
            prior.str("owner") != owner || RoomWire.ref(prior.getAsJsonObject("target")) != target -> RoomFailure.NOT_AUTHORIZED
            else -> null
        }
        val source = RoomWire.connection(o.getAsJsonObject("source"))
        if (owner.startsWith("server:")) {
            val m = active(o) ?: return RoomFailure.NOT_AUTHORIZED
            if (source.room.server != ServerRef(config.cluster,m.id) || directory().none { it.ref == source.room }) return RoomFailure.NOT_AUTHORIZED
        } else if (owner.startsWith("gateway:")) {
            val sourceCluster = o.getAsJsonArray("path")?.firstOrNull()?.asString ?: return RoomFailure.NOT_AUTHORIZED
            if (source.room.server.cluster.value != sourceCluster) return RoomFailure.NOT_AUTHORIZED
            // A gateway is explicitly trusted to route for the path's origin, with hop and duplicate checks above.
        } else return RoomFailure.NOT_AUTHORIZED
        val fingerprint = ControlFingerprint.of(o)
        if (prior != null) return if (prior.str("owner") == owner && prior.str("fingerprint") == fingerprint) RoomFailure.OUTCOME_UNKNOWN else RoomFailure.KEY_CONFLICT
        val intent = RoomWire.obj("owner" to owner,"fingerprint" to fingerprint).apply { add("target",RoomWire.ref(target)) }
        store.put("cluster-reservation",id.value,intent) // Commit before forwarding; this coordinator serializes authorization.
        return null
    }
    fun step() { operations.entries.removeIf { nanoTime() - it.value.created > TimeUnit.MINUTES.toNanos(2) } }
    fun run(): Int {
        val done = CountDownLatch(1)
        val hook = Thread({ stopping.set(true); done.await(15,TimeUnit.SECONDS) },"coordinator-stop")
        Runtime.getRuntime().addShutdownHook(hook)
        try { start(); println("[协调器] ${config.id} cluster=${config.cluster.value} port=${config.port}"); while (!stopping.get()) { step(); Thread.sleep(100) } }
        finally { try { close() } finally { done.countDown() }; try { Runtime.getRuntime().removeShutdownHook(hook) } catch (_: IllegalStateException) {} }
        return 0
    }
    override fun close() { server.close(); members.values.forEach { it.callback.close() }; gateways.values.forEach { it.close() }; store.close() }
    companion object {
        private fun canonical(o: JsonElement): String = when {
            o.isJsonObject -> o.asJsonObject.keySet().sorted().joinToString(",","{","}") { RoomWire.gson.toJson(it) + ":" + canonical(o.asJsonObject.get(it)) }
            o.isJsonArray -> o.asJsonArray.joinToString(",","[","]") { canonical(it) }
            else -> o.toString()
        }
        private fun digest(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        fun run(path: Path): Int = try {
            val config = ClusterConfiguration.load(path)
            ClusterCoordinator(config,DurableControlStore(requireNotNull(ServerDirectory.resolve()).resolve("data/coordinator.sqlite"))).run()
        } catch (e: Exception) { System.err.println("协调器启动失败：${e.javaClass.simpleName}：${e.message}"); 1 }
    }
}
