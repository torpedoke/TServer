package tserver.launcher

import tserver.game.*
import tserver.room.*
import tserver.runtime.GameSession
import tserver.runtime.room.*
import com.google.gson.*
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

/** Worker HTTP only accesses atomic admission metadata or posts bounded work to the room loop. */
internal class WorkerControl private constructor(val ref: RoomRef, private val spec: RoomSpec,
    private val endpoint: RedirectEndpoint, private val pools: Set<PoolId>, capacity: Int,
    private val token: String, port: Int,
) : AutoCloseable {
    val ledger = RoomAdmissionLedger(ref, spec.compatibility, endpoint, capacity, mode = AdmissionMode.OPEN)
    private val archiveStore = DurableControlStore(requireNotNull(ServerDirectory.resolve()).resolve("data/admission.sqlite"))
    private val archive = AdmissionArchive(archiveStore)
    private val snapshot = AtomicReference(RoomWire.obj("ready" to false))
    private val queue = ArrayBlockingQueue<JsonObject>(64)
    private val input = ArrayBlockingQueue<Pair<PlayerId, String>>(64)
    private val selections = mutableMapOf<ConnectionRef, String>()
    private val greeted = mutableSetOf<ConnectionRef>()
    fun entryInput(player: PlayerId, text: String) { input.offer(player to text) }
    private val results = ConcurrentHashMap<String, Pair<String, JsonObject>>()
    @Volatile private var draining = false
    private val server = RoomControlServer(InetSocketAddress("127.0.0.1", port), token, handler = ::handle)
    val entry get() = spec.role == RoomRole.ENTRY
    fun start() = server.start()
    private fun handle(o: JsonObject): JsonObject {
        if (RoomWire.ref(o.getAsJsonObject("target")) != ref) return RoomWire.reject(RoomFailure.STALE_ROOM)
        return when (o.str("op")) {
            "snapshot" -> RoomWire.ok(snapshot.get())
            "reserve" -> {
                if (entry) return RoomWire.reject(RoomFailure.INVALID_STATE)
                val r = ReservationRequest(TransferId(o.str("transfer")), RoomWire.connection(o.getAsJsonObject("source")), ref,
                    CompatibilityKey(o.str("protocol"), o.str("content")), RequestBudget(Duration.ofMillis(o.get("budgetMs").asLong)))
                when (val result = ledger.reserve(r).poll()) {
                    is RoomResult.Value -> RoomWire.ok(RoomWire.obj("id" to result.value.id.value, "transfer" to r.transfer.value,
                        "token" to result.value.token.value).apply { add("target", RoomWire.ref(ref)); add("endpoint", RoomWire.endpoint(endpoint)) })
                    is RoomResult.Rejected -> RoomWire.reject(result.reason)
                    else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
                }
            }
            "lookup" -> when (val result = ledger.lookup(ref, TransferId(o.str("transfer"))).poll()) {
                is RoomResult.Value -> if (archive.confirmed(result.value)) RoomWire.ok(AdmissionArchive.encode(result.value)) else RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
                is RoomResult.Rejected -> RoomWire.reject(result.reason)
                else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
            }
            "cancel" -> when (val result = ledger.cancel(ref, TransferId(o.str("transfer"))).poll()) {
                is RoomResult.Value -> RoomWire.ok()
                is RoomResult.Rejected -> RoomWire.reject(result.reason)
                else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
            }
            "drain" -> { draining = true; ledger.publish(false, 0); RoomWire.ok() }
            "redirect", "message", "stop" -> {
                val id = o.str("requestId")
                val fingerprint = RoomWire.gson.toJson(o)
                synchronized(results) {
                    results[id]?.let { return if (it.first == fingerprint) it.second else RoomWire.reject(RoomFailure.KEY_CONFLICT) }
                    if (results.size >= 4096) return RoomWire.reject(RoomFailure.LIMIT_REACHED)
                    val pending = RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
                    results[id] = fingerprint to pending
                    if (!queue.offer(o)) { results.remove(id); return RoomWire.reject(RoomFailure.LIMIT_REACHED) }
                    pending
                }
            }
            "operation" -> results[o.str("operationId")]?.second ?: RoomWire.reject(RoomFailure.NOT_FOUND)
            else -> RoomWire.reject(RoomFailure.UNSUPPORTED)
        }
    }
    fun guardStart(start: () -> OperationResult): OperationResult {
        if (entry || ledger.beginStart() !is RoomResult.Value) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val result = start()
        if (result is OperationResult.Rejected) ledger.endStart()
        return result
    }
    private var wasMatch = false
    fun step(session: GameSession?, stop: () -> Unit) {
        val parentPid = System.getenv("TSERVER_PARENT_PID")?.toLongOrNull()
        if (parentPid != null) {
            val parent = ProcessHandle.of(parentPid).orElse(null)
            if (parent?.isAlive != true || parent.info().startInstant().orElse(null)?.toString() != System.getenv("TSERVER_PARENT_STARTED")) {
                ledger.publish(false, 0); stop(); return
            }
        }
        ledger.maintain()
        archive.capture(ledger.snapshots())
        if (session == null) {
            ledger.publish(false, 0); snapshot.set(RoomWire.obj("ready" to false))
            repeat(8) {
                val request = queue.poll() ?: return@repeat
                val result = if (request.str("op") == "stop") { stop(); RoomWire.ok() } else RoomWire.reject(RoomFailure.NOT_READY)
                results.computeIfPresent(request.str("requestId")) { _, old -> old.first to result }
            }
            return
        }
        val report = session.report()
        val lobby = report.phase == EnginePhase.LOBBY
        if (wasMatch && lobby) ledger.endStart()
        wasMatch = report.phase == EnginePhase.IN_MATCH
        val transport = SessionConnectionTransport(ref, session)
        // Stable transport identity is retained separately below.
        val current = activeTransport?.takeIf { activeSession === session } ?: transport.also { activeSession = session; activeTransport = it }
        if (entry) {
            val connected = current.snapshot().orEmpty().map { it.ref }.toSet()
            selections.keys.retainAll(connected); greeted.retainAll(connected)
            connected.filter { greeted.add(it) }.forEach { current.message(it, "输入 join 池名称 进入游戏；cancel 取消等待。入口禁止开局。") }
            repeat(16) {
                val (player, text) = input.poll() ?: return@repeat
                val ref = current.connectionForPlayer(player) ?: return@repeat
                val value = text.trim().removePrefix(".").removePrefix("/")
                if (value == "cancel") selections.remove(ref)
                else if (value.startsWith("join ")) {
                    val pool = value.removePrefix("join ").trim()
                    try { selections[ref] = PoolId(pool).value } catch (_: IllegalArgumentException) { current.message(ref, "池名称无效") }
                }
            }
        }
        ledger.publish(lobby && !draining, session.snapshot().players.count { it.ai == true })
        repeat(8) {
            val request = queue.poll() ?: return@repeat
            val result = try {
                when (request.str("op")) {
                    "stop" -> { draining = true; ledger.publish(false, 0); stop(); RoomWire.ok() }
                    "message" -> when (val r = current.message(RoomWire.connection(request.getAsJsonObject("source")), request.str("text"))) {
                        is RoomResult.Value -> RoomWire.ok()
                        is RoomResult.Rejected -> RoomWire.reject(r.reason)
                        else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
                    }
                    else -> {
                        if (!lobby && !entry) RoomWire.reject(RoomFailure.INVALID_STATE)
                        else when (val r = current.redirect(RoomWire.connection(request.getAsJsonObject("source")), RoomWire.endpoint(request.getAsJsonObject("endpoint")))) {
                            RedirectSubmission.Submitted -> RoomWire.ok()
                            is RedirectSubmission.Rejected -> RoomWire.reject(r.reason)
                            else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
                        }
                    }
                }
            } catch (_: Exception) { RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN) }
            results.computeIfPresent(request.str("requestId")) { _, old -> old.first to result }
        }
        val phase = if (entry) null else if (lobby) GamePhase.LOBBY else if (wasMatch) GamePhase.IN_MATCH else null
        val descriptor = RoomDescriptor(ref, spec, if (draining) RoomLifecycle.DRAINING else RoomLifecycle.READY, phase,
            if (lobby && !draining) AdmissionMode.OPEN else AdmissionMode.CLOSED, ledger.capacitySnapshot(), endpoint,
            current.capabilities + RoomCapability.BATTLEROOM + if (entry) emptySet() else setOf(RoomCapability.AUTHORITATIVE_GAME), pools)
        snapshot.set(RoomWire.descriptor(descriptor).apply {
            addProperty("ready", lobby || wasMatch)
            add("connections", JsonArray().apply { current.snapshot().orEmpty().forEach { state ->
                add(RoomWire.connection(state.ref).apply { selections[state.ref]?.let { addProperty("selection", it) } })
            } })
        })
    }
    private var activeSession: GameSession? = null
    private var activeTransport: SessionConnectionTransport? = null
    override fun close() { archive.capture(ledger.snapshots()); ledger.close(); try { server.close() } finally { archiveStore.close() } }
    companion object {
        fun fromEnvironment(): WorkerControl? {
            val json = System.getenv("TSERVER_ROOM_WORKER") ?: return null
            val o = JsonParser.parseString(json).asJsonObject
            val ref = RoomWire.ref(o)
            val key = CompatibilityKey(o.str("protocol"), o.str("content"))
            val spec = if (o.str("role") == "GAME") GameRoomSpec(RoomSpecId(o.str("spec")), key)
                else EntryRoomSpec(RoomSpecId(o.str("spec")), key, EntryMode.valueOf(o.str("mode")))
            return WorkerControl(ref, spec, RoomWire.endpoint(o.getAsJsonObject("endpoint")),
                o.getAsJsonArray("pools").map { PoolId(it.asString) }.toSet(), o.get("capacity").asInt,
                System.getenv("TSERVER_WORKER_TOKEN"), o.get("controlPort").asInt)
        }
    }
}
