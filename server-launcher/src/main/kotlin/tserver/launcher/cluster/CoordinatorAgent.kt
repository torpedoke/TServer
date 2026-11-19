package tserver.launcher.cluster

import com.google.gson.*
import tserver.room.*
import tserver.runtime.room.RoomStateStore
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*

/** One configured authority, one boot generation, one active lease. No fallback to a second coordinator. */
internal class CoordinatorAgent(override val server: ServerRef, private val link: CoordinatorLink,
    store: DurableControlStore, val callbackToken: String = UUID.randomUUID().toString() + UUID.randomUUID().toString(),
    private val nanoTime: () -> Long = System::nanoTime,
) : ClusterAgent, TargetSelector, AdmissionClient, AutoCloseable {
    private val rpc = RoomControlClient(link.url,link.token)
    val instance = ServerInstanceId(UUID.randomUUID().toString())
    val generation = store.nextGeneration("server:${server.cluster.value}:${server.server.value}")
    @Volatile private var epoch: String? = null
    @Volatile private var lease: String? = null
    @Volatile private var validUntil = 0L
    private var sequence = 0L
    private var nextReport = 0L
    private var pending: CompletableFuture<JsonObject>? = null
    private var sentAt = 0L
    private var registering = false
    private var freshnessChallenge: String? = null
    private val roomStates = linkedMapOf<RoomRef, RoomStateStore>()
    private var currentRooms = emptySet<RoomRef>()
    val states: List<RoomRuntimeState> get() = roomStates.values.map { it.snapshot() }
    val rooms: List<RoomDescriptor> get() = if (!live()) emptyList() else currentRooms.mapNotNull { ref ->
        roomStates[ref]?.snapshot()?.takeIf { it.quality == RoomSampleQuality.FRESH }?.descriptor
    }
    @Volatile var problem: String? = "REGISTERING"; private set
    private fun live() = lease != null && nanoTime() < validUntil
    fun acceptsCallback(o: JsonObject): Boolean = live() && o.get("epoch")?.asString == epoch && o.get("lease")?.asString == lease
    private fun context(body: JsonObject): JsonObject = body.deepCopy().apply { addProperty("epoch",epoch); addProperty("lease",lease) }
    fun step(localRooms: List<TimedRoomReport>) {
        val now = nanoTime()
        if (!live()) {
            currentRooms = emptySet(); roomStates.values.forEach { it.process(RoomProcessState.UNKNOWN) }
            problem = "LEASE_UNAVAILABLE"
        }
        val completed = pending
        if (completed?.isDone == true) {
            try {
                val response = completed.join()
                if (response.str("status") != "VALUE") {
                    problem = response.str("status"); lease = null; currentRooms = emptySet()
                } else {
                    val value = response.getAsJsonObject("value")
                    require(value.str("coordinator") == link.id)
                    val ttl = value.get("leaseMs").asLong.also { require(it in 3000..60000) }
                    if (registering) {
                        epoch = value.str("epoch"); lease = value.str("lease")
                        val lastSequence = value.get("reportSequence").asLong
                        require(lastSequence in -1 until Long.MAX_VALUE)
                        sequence = lastSequence + 1; nextReport = 0
                    }
                    else {
                        require(value.str("epoch") == epoch)
                        val reports = value.getAsJsonArray("rooms").map { RoomWire.timed(it.asJsonObject) }
                        val elapsed = (nanoTime() - sentAt).coerceAtLeast(0)
                        reports.forEach { report ->
                            val d = report.descriptor
                            val state = roomStates.getOrPut(d.ref) { RoomStateStore(d.ref, d.spec.id, d.spec.role, nanoTime) }
                            state.process(RoomProcessState.ALIVE)
                            state.sample(report.sequence, d, Duration.ofNanos((report.remainingNanos - elapsed).coerceAtLeast(0)))
                        }
                        currentRooms = reports.map { it.descriptor.ref }.toSet()
                        roomStates.filterKeys { it !in currentRooms }.values.forEach { it.process(RoomProcessState.UNKNOWN) }
                        while (roomStates.size > 2048) roomStates.remove(roomStates.keys.first())
                    }
                    freshnessChallenge = value.str("freshnessChallenge")
                    validUntil = sentAt + TimeUnit.MILLISECONDS.toNanos(ttl)
                    problem = if (live()) null else "LEASE_UNAVAILABLE"
                }
            } catch (_: Exception) { problem = "CONTROL_UNAVAILABLE"; lease = null; currentRooms = emptySet() }
            pending = null
            // 下一轮才采集报告，确保其剩余预算晚于协调器签发的挑战。
            return
        }
        if (pending != null || now < nextReport) return
        registering = !live()
        sentAt = now; nextReport = now + TimeUnit.SECONDS.toNanos(1)
        pending = if (registering) rpc.call("register",RoomWire.obj("coordinator" to link.id,"cluster" to server.cluster.value,
            "server" to server.server.value,"instance" to instance.value,"generation" to generation,"callbackToken" to callbackToken))
        else rpc.call("report",context(RoomWire.obj("instance" to instance.value,"generation" to generation,"sequence" to sequence++, "freshnessChallenge" to freshnessChallenge).apply {
            add("rooms",JsonArray().apply { localRooms.forEach { add(RoomWire.timed(it)) } })
        }))
    }
    override fun report(presence: ServerPresence): RoomCall<Unit> {
        // 通用 ServerPresence 不携带采样期限，不能作为可分配的远程事实。
        return RoomCall.completed(RoomResult.Rejected(RoomFailure.UNSUPPORTED))
    }
    override fun leave(instance: ServerInstanceId): RoomCall<Unit> {
        if (instance != this.instance) return RoomCall.completed(RoomResult.Rejected(RoomFailure.STALE_ROOM))
        return invoke("leave",JsonObject()) { Unit }
    }
    override fun select(request: RouteRequest): RoomCall<SelectedTarget> {
        val requested = request.target
        if (requested is JoinTarget.External) return RoomCall.completed(RoomResult.Value(SelectedTarget.External(requested.endpoint)))
        val body = RoomWire.obj("protocol" to request.compatibility.protocol,"content" to request.compatibility.content)
        when (val target = request.target) {
            is JoinTarget.Pool -> { body.addProperty("cluster",target.ref.cluster.value); body.addProperty("pool",target.ref.pool.value) }
            is JoinTarget.Room -> { body.addProperty("cluster",target.ref.server.cluster.value); body.add("room",RoomWire.ref(target.ref)) }
            else -> error("Handled external route")
        }
        return invoke("select",body) { SelectedTarget.Managed(RoomWire.ref(it)) }
    }
    override fun reserve(request: ReservationRequest): RoomCall<ReservationGrant> = invoke("reserve",RoomWire.obj(
        "transfer" to request.transfer.value,"protocol" to request.compatibility.protocol,"content" to request.compatibility.content,
        "budgetMs" to request.budget.duration.toMillis().coerceAtLeast(1)).apply {
        add("source",RoomWire.connection(request.source)); add("target",RoomWire.ref(request.target))
    },request.transfer.value) { o -> ReservationGrant(ReservationId(o.str("id")),TransferId(o.str("transfer")),RoomWire.ref(o.getAsJsonObject("target")),
        RoomWire.endpoint(o.getAsJsonObject("endpoint")),HandoffToken(o.str("token"))) }
    override fun lookup(target: RoomRef, transfer: TransferId): RoomCall<ReservationSnapshot> = invoke("lookup",RoomWire.obj("transfer" to transfer.value).apply {
        add("target",RoomWire.ref(target))
    }) { o -> ReservationSnapshot(ReservationId(o.str("id")),TransferId(o.str("transfer")),RoomWire.ref(o.getAsJsonObject("target")),
        ReservationState.valueOf(o.str("state")),o.getAsJsonObject("connection")?.let(RoomWire::connection)) }
    override fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit> = invoke("cancel",RoomWire.obj("transfer" to transfer.value).apply {
        add("target",RoomWire.ref(target))
    },"cancel-${transfer.value}") { Unit }
    private fun <T> invoke(op: String, body: JsonObject, id: String = UUID.randomUUID().toString(), decode: (JsonObject) -> T): RoomCall<T> {
        if (!live()) return RoomCall.completed(RoomResult.Rejected(RoomFailure.UNAVAILABLE))
        val future = rpc.awaitCall(op,context(body),id)
        return RoomCall {
            if (!future.isDone) null else try {
                val reply = future.join(); val status = reply.str("status")
                when (status) {
                    "VALUE" -> RoomResult.Value(decode(reply.get("value").takeUnless { it.isJsonNull }?.asJsonObject ?: JsonObject()))
                    "OUTCOME_UNKNOWN" -> RoomResult.Unknown
                    else -> RoomResult.Rejected(RoomFailure.valueOf(status))
                }
            } catch (_: Exception) { RoomResult.Unknown }
        }
    }
    override fun close() { if (live()) try { rpc.call("leave",context(JsonObject())).get(1,TimeUnit.SECONDS) } catch (_: Exception) {}; rpc.close() }
}
