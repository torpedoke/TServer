package tserver.launcher.deployment

import tserver.launcher.bootstrap.ServerDirectory
import tserver.launcher.cluster.AdmissionArchive
import tserver.launcher.cluster.DurableControlStore
import tserver.launcher.cluster.DurableRemoteCommandJournal
import tserver.launcher.cluster.RemoteRoomCommand
import tserver.launcher.cluster.RemoteRoomCommands
import tserver.launcher.cluster.RemoteRoomManagement
import tserver.launcher.cluster.RoomControlServer
import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import tserver.launcher.entry.AuthenticatedGameAdmission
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
internal class WorkerControl internal constructor(val ref: RoomRef, private val spec: RoomSpec,
    private val endpoint: RedirectEndpoint, private val pools: Set<PoolId>, capacity: Int,
    private val token: String, port: Int, private val joinInMatch: Boolean = false,
    connectionAdmissionRequired: Boolean = false,
    archivePath: java.nio.file.Path? = null,
    authenticationRequired: Boolean = false,
    private val reconnectInMatch: Boolean = false,
) : AutoCloseable {
    val authentication = if (authenticationRequired) AuthenticatedGameAdmission() else null
    val configuredCapacity = capacity
    val ledger = RoomAdmissionLedger(ref, spec.compatibility, endpoint, capacity, mode = AdmissionMode.OPEN)
    private val startAdmissionGuard = StartAdmissionGuard(ledger)
    private var registrationCapacity: (() -> Int?)? = null
    fun attachRegistrationCapacity(source: () -> Int?) { registrationCapacity = source }
    private var actualCapacity: Int? = null
    private var lastStartResult: OperationResult? = null
    private val reserves = DeferredReservationQueue(ledger, connectionAdmissionRequired)
    private var connectionAdmission: ConnectionAdmissionRuntime? = null
    private var advanceConnectionAdmission = true
    fun prepareNewRoomSession() {
        authentication?.reset()
        ledger.resetAfterConfirmedRoomRelease()
        reserves.resetAfterConfirmedRoomRelease()
        connectionAdmission = null
        advanceConnectionAdmission = true
        lastStartResult = null
        wasMatch = false
        sawMatch = false
        samplingFailed = false
        actualCapacity = null
        snapshot.set(null)
        synchronized(results) {
            drainQueue(RoomFailure.STALE_ROOM)
        }
        selections.clear()
        greeted.clear()
        input.clear()
        activeSession = null
        activeTransport = null
        draining = false
    }
    private fun drainQueue(failure: RoomFailure) {
        repeat(queue.size) {
            val request = queue.poll() ?: return@repeat
            results.computeIfPresent(request.str("requestId")) { _, old -> old.first to RoomWire.reject(failure) }
        }
    }
    fun attachConnectionAdmission(runtime: ConnectionAdmissionRuntime, advanceRuntime: Boolean = true) {
        require(runtime.room == ref)
        reserves.attach(runtime)
        connectionAdmission = runtime
        advanceConnectionAdmission = advanceRuntime
    }
    private fun reserveReply(result: RoomResult<ReservationGrant>?): JsonObject = when (result) {
        is RoomResult.Value -> RoomWire.ok(RoomWire.obj("id" to result.value.id.value,
            "transfer" to result.value.transfer.value, "token" to result.value.token.value).apply {
            add("target", RoomWire.ref(ref)); add("endpoint", RoomWire.endpoint(endpoint))
        })
        is RoomResult.Rejected -> RoomWire.reject(result.reason)
        else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
    }
    private val archiveStore = DurableControlStore(archivePath ?: requireNotNull(ServerDirectory.resolve()).resolve("data/admission.sqlite"))
    private val archive = AdmissionArchive(archiveStore)
    val management = RemoteRoomManagement(ref, spec.id.value)
    private val commands = RemoteRoomCommands(DurableRemoteCommandJournal(archiveStore, "worker-command-intents"))
    /** Called only at the application's console-input boundary, including while the room is closed. */
    fun drainCommands(dispatch: (RemoteRoomCommand, RemoteRoomCommands.Receipt) -> Unit) = commands.drain(4, dispatch)
    fun publishManagement(scope: tserver.runtime.command.CommandScope?, hostState: String, diagnostics: JsonObject?) =
        management.publish(scope, hostState, diagnostics)
    private data class Sample(val value: JsonObject, val sequence: Long, val at: Long)
    private val snapshot = AtomicReference<Sample?>(null)
    private var sampleSequence = 0L
    private val freshness = Duration.ofSeconds(5)
    private val queue = ArrayBlockingQueue<JsonObject>(64)
    private val input = ArrayBlockingQueue<Pair<PlayerId, String>>(64)
    private val selections = mutableMapOf<ConnectionRef, String>()
    private val greeted = mutableSetOf<ConnectionRef>()
    fun entryInput(player: PlayerId, text: String) { input.offer(player to text) }
    private val results = ConcurrentHashMap<String, Pair<String, JsonObject>>()
    @Volatile private var draining = false
    private val server = RoomControlServer(InetSocketAddress("127.0.0.1", port), token,
        preserveResponseNulls = { it.str("op") in setOf("snapshot", "room-diagnostics", "command-context", "command", "command-result") }, handler = ::handle)
    val specId: String get() = spec.id.value
    val entry get() = spec.role == RoomRole.ENTRY
    fun start() = server.start()
    internal val controlAddress: InetSocketAddress get() = server.address
    private fun handle(o: JsonObject): JsonObject {
        if (RoomWire.ref(o.getAsJsonObject("target")) != ref) return RoomWire.reject(RoomFailure.STALE_ROOM)
        if (o.str("op") in setOf("command", "command-result", "command-context", "room-diagnostics") && o.str("_principal") != "admin")
            return RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        if (o.str("op") !in setOf("command", "command-result", "operation") && o.str("requestId").startsWith("cmd."))
            return RoomWire.reject(RoomFailure.KEY_CONFLICT)
        return when (o.str("op")) {
            "command" -> commands.submit(o, management::validate)
            "command-result" -> commands.result(o.str("operationId"), ref)
            "command-context" -> management.context()
            "room-diagnostics" -> RoomWire.ok(management.diagnostics())
            "snapshot" -> snapshot.get()?.let { sample ->
                RoomWire.ok(sample.value.deepCopy().apply {
                    management.wire()?.let { add("management", it) }
                    addProperty("sampleSequence", sample.sequence)
                    addProperty("sampleRemainingNanos", (freshness.toNanos() - (System.nanoTime() - sample.at)).coerceAtLeast(0))
                })
            } ?: RoomWire.ok(RoomWire.obj("ready" to false).apply { management.wire()?.let { add("management", it) } })
            "auth-ticket", "auth-probe" -> {
                val authority = authentication ?: return RoomWire.reject(RoomFailure.UNSUPPORTED)
                val account = try {
                    AuthenticatedPlayerAccount(o.str("accountId"), o.str("provider"), o.str("subject"))
                } catch (_: RuntimeException) { return RoomWire.reject(RoomFailure.NOT_AUTHORIZED) }
                val identity = try {
                    ConnectionIdentity(o.str("name"), o.get("fingerprint")?.takeUnless { it.isJsonNull }?.asString)
                } catch (_: RuntimeException) { return RoomWire.reject(RoomFailure.NOT_AUTHORIZED) }
                if (account.accountId.isBlank() || account.accountId.length > 128 ||
                    account.provider.isBlank() || account.provider.length > 128 ||
                    account.subject.isBlank() || account.subject.length > 256 ||
                    identity.name.isBlank() || identity.name.length > 80 || (identity.clientFingerprint?.length ?: 0) > 256)
                    return RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
                synchronized(authority) {
                    val probe = o.str("op") == "auth-probe"
                    val value = if (probe) {
                        authority.routeKind(account, identity)
                            ?: if (authority.hasParticipation(account.accountId)) "BOUND" else null
                    } else authority.issue(account, identity)
                    if (value == null) RoomWire.reject(if (authority.isReady()) RoomFailure.NOT_AUTHORIZED else RoomFailure.NOT_READY)
                    else RoomWire.ok(RoomWire.obj((if (probe) "kind" else "ticket") to value))
                }
            }
            "reserve" -> {
                if (entry) return RoomWire.reject(RoomFailure.INVALID_STATE)
                val r = ReservationRequest(TransferId(o.str("transfer")), RoomWire.connection(o.getAsJsonObject("source")), ref,
                    CompatibilityKey(o.str("protocol"), o.str("content")), RequestBudget(Duration.ofMillis(o.get("budgetMs").asLong)))
                val id = o.str("requestId")
                synchronized(results) {
                    if (id.startsWith("cmd.") || results.containsKey(id)) return RoomWire.reject(RoomFailure.KEY_CONFLICT)
                    reserveReply(reserves.submit(id, r))
                }
            }
            "lookup" -> when (val result = ledger.lookup(ref, TransferId(o.str("transfer"))).poll()) {
                is RoomResult.Value -> if (archive.confirmed(result.value)) RoomWire.ok(AdmissionArchive.encode(result.value)) else RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
                is RoomResult.Rejected -> RoomWire.reject(result.reason)
                else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
            }
            "cancel" -> when (val result = reserves.cancel(TransferId(o.str("transfer")))) {
                is RoomResult.Value -> RoomWire.ok()
                is RoomResult.Rejected -> RoomWire.reject(result.reason)
                else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
            }
            "drain" -> { draining = true; ledger.publish(false, 0); RoomWire.ok() }
            "redirect", "message", "stop" -> {
                val id = o.str("requestId")
                val fingerprint = RoomWire.gson.toJson(o)
                synchronized(results) {
                    if (id.startsWith("cmd.") || reserves.contains(id)) return RoomWire.reject(RoomFailure.KEY_CONFLICT)
                    results[id]?.let { return if (it.first == fingerprint) it.second else RoomWire.reject(RoomFailure.KEY_CONFLICT) }
                    if (results.size >= 4096) return RoomWire.reject(RoomFailure.LIMIT_REACHED)
                    val pending = RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
                    results[id] = fingerprint to pending
                    if (!queue.offer(o)) { results.remove(id); return RoomWire.reject(RoomFailure.LIMIT_REACHED) }
                    pending
                }
            }
            "operation" -> {
                val id = o.str("operationId")
                if (id.startsWith("cmd.")) commands.result(id, ref)
                else if (reserves.contains(id)) reserveReply(reserves.status(id))
                else results[id]?.second ?: RoomWire.reject(RoomFailure.NOT_FOUND)
            }
            else -> RoomWire.reject(RoomFailure.UNSUPPORTED)
        }
    }
    fun guardStart(start: () -> OperationResult): OperationResult {
        val result = if (entry) OperationResult.Rejected(RejectReason.INVALID_STATE,
            OperationRejectionDetail(OperationFailureCode.WRONG_PHASE, "admission", mapOf(EXECUTION_NOT_STARTED to "true", "role" to "ENTRY")))
            else startAdmissionGuard.start(start)
        lastStartResult = result
        println("[StartAttempt] room=${ref.instance.value} result=${tserver.runtime.operationDiagnostic(result)}")
        return result
    }
    private var wasMatch = false
    private var sawMatch = false
    private var samplingFailed = false

    fun sampleFailure(error: Exception) {
        authentication?.invalidate()
        ledger.invalidatePublication()
        connectionAdmission?.invalidateFacts()
        snapshot.set(null)
        if (!samplingFailed) System.err.println("[ERROR] room=${ref.instance.value} code=SNAPSHOT_FAILED type=${error.javaClass.simpleName}")
        samplingFailed = true
    }

    fun step(session: GameSession?, admissionOpen: Boolean = true, stop: () -> Unit) {
        val parentPid = System.getenv("TSERVER_PARENT_PID")?.toLongOrNull()
        if (parentPid != null) {
            val parent = ProcessHandle.of(parentPid).orElse(null)
            if (parent?.isAlive != true || parent.info().startInstant().orElse(null)?.toString() != System.getenv("TSERVER_PARENT_STARTED")) {
                authentication?.invalidate(); ledger.publish(false, 0); stop(); return
            }
        }
        ledger.maintain()
        archive.capture(ledger.snapshots())
        if (session == null) {
            authentication?.invalidate()
            ledger.invalidatePublication(); connectionAdmission?.invalidateFacts(); snapshot.set(null)
            repeat(8) {
                val request = queue.poll() ?: return@repeat
                val result = if (request.str("op") == "stop") { stop(); RoomWire.ok() } else RoomWire.reject(RoomFailure.NOT_READY)
                results.computeIfPresent(request.str("requestId")) { _, old -> old.first to result }
            }
            return
        }
        val sampleStarted = System.nanoTime()
        val occupancyRevision = ledger.existingOccupancyRevision()
        val confirmedCapacity = requireNotNull(registrationCapacity?.invoke()) { "Registration capacity unavailable" }
        require(confirmedCapacity >= configuredCapacity) {
            "Engine capacity $confirmedCapacity is below configured capacity $configuredCapacity"
        }
        actualCapacity = confirmedCapacity
        ledger.updateCapacity(minOf(configuredCapacity, confirmedCapacity))
        val report = session.report()
        val startFailed = report.startAttempt?.rebuildRequired == true
        val lobby = !startFailed && report.phase == EnginePhase.LOBBY
        if (sawMatch && lobby) { ledger.endStart(); sawMatch = false }
        if (!startFailed && report.phase == EnginePhase.IN_MATCH) sawMatch = true
        // Release the start barrier only for explicitly enabled in-match admission routes.
        if (!startFailed && report.phase == EnginePhase.IN_MATCH && (joinInMatch || reconnectInMatch)) ledger.endStart()
        wasMatch = !startFailed && report.phase == EnginePhase.IN_MATCH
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
        val gameSnapshot = session.snapshot()
        val connections = requireNotNull(current.snapshot()) { "Connection snapshot unavailable" }
        require(gameSnapshot.sessionId == report.sessionId && gameSnapshot.generation == report.generation) { "Stale game snapshot" }
        // Authentication is proof, not admission policy. A ready room may deny both route kinds.
        val factsReady = !startFailed && (lobby || wasMatch && !entry) && !draining && admissionOpen && session.admissionPolicyAllows()
        val admitting = factsReady && (lobby || joinInMatch || reconnectInMatch)
        authentication?.publish(gameSnapshot, lobby, factsReady,
            joinInMatch = joinInMatch, reconnectInMatch = reconnectInMatch, publishedAtNanos = sampleStarted)
        // Recompute after policy evaluation and authority publication; neither extends the sample deadline.
        val remaining = freshness.toNanos() - (System.nanoTime() - sampleStarted)
        if (remaining > 0) ledger.publish(admitting, gameSnapshot.players.count { it.ai == true }, Duration.ofNanos(remaining), occupancyRevision)
        else ledger.invalidatePublication()
        if (advanceConnectionAdmission) connectionAdmission?.step()
        reserves.step()
        repeat(8) {
            val request = queue.poll() ?: return@repeat
            val result = try {
                when (request.str("op")) {
                    "stop" -> { draining = true; authentication?.invalidate(); ledger.publish(false, 0); stop(); RoomWire.ok() }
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
        val phase = if (entry || startFailed) null else if (lobby) GamePhase.LOBBY else if (wasMatch) GamePhase.IN_MATCH else null
        val descriptor = RoomDescriptor(ref, spec, if (startFailed) RoomLifecycle.FAILED else if (draining) RoomLifecycle.DRAINING else RoomLifecycle.READY, phase,
            if (admitting) AdmissionMode.OPEN else AdmissionMode.CLOSED, ledger.capacitySnapshot(), endpoint,
            current.capabilities + RoomCapability.BATTLEROOM + if (entry) emptySet() else setOf(RoomCapability.AUTHORITATIVE_GAME), pools)
        val value = RoomWire.descriptor(descriptor).apply {
            // ready denotes a complete publication, not a joinable or healthy gameplay state.
            addProperty("ready", startFailed || lobby || wasMatch)
            addProperty("rebuildRequired", startFailed)
            add("startAttempt", report.startAttempt?.let(::workerStartAttemptJson) ?: JsonNull.INSTANCE)
            addProperty("configuredCapacity", configuredCapacity)
            addProperty("engineCapacity", actualCapacity)
            addProperty("starting", ledger.startInProgress())
            lastStartResult?.let { addProperty("lastStart", tserver.runtime.operationDiagnostic(it)) }
            add("connections", JsonArray().apply { connections.forEach { state ->
                add(RoomWire.connection(state.ref).apply { selections[state.ref]?.let { addProperty("selection", it) } })
            } })
        }
        snapshot.set(Sample(value, ++sampleSequence, sampleStarted))
        if (samplingFailed) println("[RECOVERED] room=${ref.instance.value} code=SNAPSHOT_RESUMED")
        samplingFailed = false
    }
    private var activeSession: GameSession? = null
    private var activeTransport: SessionConnectionTransport? = null
    override fun close() {
        val cleanup = DeploymentCleanup()
        cleanup.release { reserves.close() }
        cleanup.release { archive.capture(ledger.snapshots()) }
        cleanup.release { ledger.close() }
        cleanup.release { server.close() }
        cleanup.release { archiveStore.close() }
        cleanup.finish()
    }
    companion object {
        fun fromEnvironment(connectionAdmissionRequired: Boolean = false): WorkerControl? {
            val json = System.getenv("TSERVER_ROOM_WORKER") ?: return null
            val o = JsonParser.parseString(json).asJsonObject
            require(!connectionAdmissionRequired || o.get("backend")?.asString != "PROTOCOL") {
                "Connection admission is UNSUPPORTED by PROTOCOL backend"
            }
            val ref = RoomWire.ref(o)
            val key = CompatibilityKey(o.str("protocol"), o.str("content"))
            val spec = if (o.str("role") == "GAME") GameRoomSpec(RoomSpecId(o.str("spec")), key)
                else EntryRoomSpec(RoomSpecId(o.str("spec")), key, EntryMode.valueOf(o.str("mode")))
            return WorkerControl(ref, spec, RoomWire.endpoint(o.getAsJsonObject("endpoint")),
                o.getAsJsonArray("pools").map { PoolId(it.asString) }.toSet(), o.get("capacity").asInt,
                System.getenv("TSERVER_WORKER_TOKEN"), o.get("controlPort").asInt,
                o.get("joinInMatch")?.asBoolean ?: false, connectionAdmissionRequired,
                authenticationRequired = o.get("authenticationRequired")?.asBoolean ?: false,
                reconnectInMatch = o.get("reconnectInMatch")?.asBoolean ?: false)
        }
    }
}

/** Stable detached start facts for supervisor state inspection; never serializes an engine or Throwable. */
internal fun workerStartAttemptJson(attempt: MatchStartAttempt): JsonObject = RoomWire.obj(
    "attemptId" to attempt.attemptId, "generation" to attempt.generation.value,
    "state" to attempt.state.name, "mapId" to attempt.mapId, "failureCode" to attempt.failureCode?.name,
    "failureReason" to attempt.failureReason, "rebuildRequired" to attempt.rebuildRequired,
)
