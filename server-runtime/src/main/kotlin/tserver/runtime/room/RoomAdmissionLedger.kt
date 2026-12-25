package tserver.runtime.room

import tserver.room.*
import java.util.UUID

/**
 * 一个目标实例的原子准入账本。所有新连接（含直连）都必须走本账本；已存在的 AI/本地占用
 * 由 existingOccupancy 供给，不能把同一连接同时计入 existingOccupancy 和本账本。
 * claim/admit/left 只由目标适配器在真实握手、注册和关闭事实发生时调用，不暴露给源方 RPC。
 */
class RoomAdmissionLedger(
    val room: RoomRef,
    private val compatibility: CompatibilityKey,
    private val endpoint: RedirectEndpoint,
    private var capacity: Int,
    existingOccupancy: Int = 0,
    accepting: Boolean = false,
    private val mode: AdmissionMode = AdmissionMode.HANDOFF_ONLY,
    private val maxRecords: Int = 4096,
    private val nanoTime: () -> Long = System::nanoTime,
    val requiredContentRevision: String? = null,
) : AdmissionClient {
    private class Record(
        val request: ReservationRequest,
        val grant: ReservationGrant,
        val created: Long,
        val lifetimeNanos: Long,
        var state: ReservationState = ReservationState.RESERVED,
        var connection: ConnectionRef? = null,
    ) {
        fun snapshot() = ReservationSnapshot(grant.id, request.transfer, request.target, state, connection)
    }
    data class SyncLeaseSnapshot(val scope: String, val remainingMillis: Long, val state: ReservationState,
        val capacity: RoomCapacity, val syncPending: Int)
    internal enum class StartBlocker(val contextValue: String) {
        SYNC_RESERVED("sync_reserved"),
        SYNC_REGISTERING("sync_registering"),
        CONNECTION_CLOSING("connection_closing"),
        HANDSHAKE("handshake"),
        MAINTENANCE("maintenance"),
    }

    internal data class PendingAdmissions(
        val syncReserved: Int,
        val syncRegistering: Int,
        val connectionClosing: Int,
        val handshakes: Int,
        val handoffReserved: Int,
        val syncClosing: Int,
    ) {
        val total: Int get() = syncReserved + syncRegistering + connectionClosing + handshakes + handoffReserved
        val syncTotal: Int get() = syncReserved + syncRegistering + syncClosing
    }

    internal sealed interface StartAttempt {
        class Begun : StartAttempt
        data class Blocked(
            val reason: RoomFailure,
            val blocker: StartBlocker?,
            val pending: PendingAdmissions,
            val capacity: RoomCapacity,
        ) : StartAttempt
    }

    private class SyncRecord(val scope: String, val token: String, val created: Long,
        var touched: Long, var state: ReservationState = ReservationState.RESERVED, var connection: ConnectionRef? = null,
        val protocolVersion: Int = 2, val contentRevision: String? = null, var contentReady: Boolean = false)
    private var existingOccupancy = existingOccupancy
    private var existingRevision = 0L
    private var accepting = accepting
    private var publishedAt: Long? = null
    private var validForNanos: Long = 0
    private var activeStart: StartAttempt.Begun? = null
    private val starting: Boolean get() = activeStart != null
    private val records = linkedMapOf<TransferId, Record>()
    private val tokens = mutableMapOf<HandoffToken, Record>()
    private val admitted = mutableSetOf<ConnectionRef>()
    private val authenticatedReconnects = mutableSetOf<ConnectionRef>()
    private val resumeClaims = mutableSetOf<ConnectionRef>()
    private val directClaims = mutableMapOf<ConnectionRef, Long>()
    // Revoked registration is not a physical close; retain its seat until left is confirmed.
    private val retiringConnections = mutableSetOf<ConnectionRef>()
    private var syncScope: String? = null
    private val syncRecords = linkedMapOf<String, SyncRecord>()
    private var closed = false

    init { require(capacity >= 0 && existingOccupancy >= 0 && maxRecords > 0 && endpoint.query == null) }

    /** Backend-confirmed limit. Shrinking capacity never evicts an admitted connection. */
    @Synchronized
    fun updateCapacity(capacity: Int) {
        require(capacity >= 0)
        this.capacity = capacity
    }

    /** 由房间编排线程采样后发布；锁内不读取引擎或执行插件回调。 */
    @Synchronized
    fun publish(accepting: Boolean, existingOccupancy: Int, validFor: java.time.Duration? = null,
        expectedExistingRevision: Long? = null) {
        require(existingOccupancy >= 0)
        require(validFor == null || (!validFor.isNegative && !validFor.isZero && validFor <= java.time.Duration.ofMinutes(5)))
        if (expectedExistingRevision != null && expectedExistingRevision != existingRevision) return
        this.accepting = accepting && !starting
        this.existingOccupancy = existingOccupancy
        publishedAt = validFor?.let { nanoTime() }
        validForNanos = validFor?.toNanos() ?: 0
    }
    @Synchronized fun existingOccupancyRevision(): Long = existingRevision
    /** A configured worker limit cannot promise more slots than the loaded official engine owns. */
    @Synchronized fun limitToPhysical(physicalLimit: Int) {
        require(physicalLimit >= 0)
        capacity = minOf(capacity, physicalLimit)
    }
    /** Invoke on the game thread, never while waiting for that thread from a network callback. */
    @Synchronized fun addExistingSlot(action: () -> Boolean): Boolean {
        expire()
        if (closed || !accepting || !gateFresh() || starting || capacitySnapshot().available == 0) return false
        if (!action()) return false
        existingOccupancy++
        existingRevision++
        return true
    }

    /** Fact sampling failed now. Retain occupancy but invalidate even the in-flight start exception. */
    @Synchronized
    fun invalidatePublication() {
        accepting = false
        publishedAt = nanoTime()
        validForNanos = 0
    }

    private var maintenance = false

    @Synchronized internal fun quietForMaintenance(): Boolean = !closed && !starting && accepting &&
        (publishedAt?.let { nanoTime() - it < validForNanos } == true) && admitted.isEmpty() &&
        directClaims.isEmpty() && retiringConnections.isEmpty() &&
        records.values.none { it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED } &&
        syncRecords.values.none { it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED || it.connection != null }

    @Synchronized internal fun pauseForMaintenance(): Boolean = quietForMaintenance() && pauseForReplacement()

    /** Keep admitted players while preventing new handshakes, reservations and starts. */
    @Synchronized
    internal fun pauseForReplacement(): Boolean {
        expire()
        if (closed || maintenance || sampleCapacity().pending != 0) return false
        maintenance = true
        return true
    }

    @Synchronized internal fun endMaintenance() { maintenance = false }

    private fun gateFresh(): Boolean = !maintenance && (publishedAt?.let { nanoTime() - it < validForNanos } ?: true)

    /** Legacy draining primitive; production start callers must use tryBeginStart via StartAdmissionGuard. */
    @Synchronized
    fun beginStart(): RoomResult<Unit> {
        expire()
        if (closed) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (maintenance) return RoomResult.Rejected(RoomFailure.NOT_READY)
        // A synchronizing client owns real capacity and must finish/cancel/expire before starting.
        // Unlike the short handoff reservations below it cannot be silently cancelled by start.
        if (syncPendingCountInternal() > 0) return RoomResult.Rejected(RoomFailure.NOT_READY)
        enterStart()
        return if (sampleCapacity().pending == 0) RoomResult.Value(Unit)
        else RoomResult.Rejected(RoomFailure.NOT_READY)
    }

    private fun enterStart(): StartAttempt.Begun {
        accepting = false
        // 未认领的预留不能在开局门控之后开始新握手，也不应阻塞已在途握手收敛。
        records.values.filter { it.state == ReservationState.RESERVED }.forEach {
            it.state = ReservationState.CANCELLED
            tokens.remove(it.grant.token)
        }
        return activeStart ?: StartAttempt.Begun().also { activeStart = it }
    }

    fun tryBeginStart(): RoomResult<Unit> = when (val attempt = tryBeginStartWithDetail()) {
        is StartAttempt.Begun -> RoomResult.Value(Unit)
        is StartAttempt.Blocked -> RoomResult.Rejected(attempt.reason)
    }

    /** A rejected, unsubmitted attempt must not leave a hidden start barrier.
     * An existing submitted start is never rolled back by a second caller.
     */
    @Synchronized
    internal fun tryBeginStartWithDetail(): StartAttempt {
        expire()
        val pending = samplePending()
        fun blocked(reason: RoomFailure, blocker: StartBlocker? = null) =
            StartAttempt.Blocked(reason, blocker, pending, sampleCapacity(pending.total))
        if (closed) return blocked(RoomFailure.STALE_ROOM)
        if (starting) return blocked(RoomFailure.INVALID_STATE)

        // A rejected attempt preserves unrelated grants. Only entering the barrier cancels
        // unclaimed handoffs. Prefer live sync leases when several kinds are blocking start.
        val blocker = when {
            maintenance -> StartBlocker.MAINTENANCE
            pending.syncReserved > 0 -> StartBlocker.SYNC_RESERVED
            pending.syncRegistering > 0 -> StartBlocker.SYNC_REGISTERING
            pending.connectionClosing > 0 -> StartBlocker.CONNECTION_CLOSING
            pending.handshakes > 0 -> StartBlocker.HANDSHAKE
            else -> null
        }
        return if (blocker != null) blocked(RoomFailure.NOT_READY, blocker) else enterStart()
    }

    @Synchronized fun startInProgress(): Boolean = starting

    /**
     * The previous room has been confirmed released. Keep terminal reservation history for
     * reconciliation, but make every old grant non-redeemable and start the new room closed
     * until fresh facts are published.
     */
    @Synchronized
    fun resetAfterConfirmedRoomRelease() {
        check(!closed) { "Cannot reset a closed admission ledger" }
        records.values.filter { it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED }.forEach {
            it.state = ReservationState.CANCELLED
        }
        tokens.clear()
        authenticatedReconnects.clear()
        resumeClaims.clear()
        directClaims.clear()
        retiringConnections.clear()
        admitted.clear()
        syncRecords.values.forEach { record ->
            record.connection = null
            record.state = when (record.state) {
                ReservationState.RESERVED, ReservationState.CLAIMED -> ReservationState.CANCELLED
                ReservationState.ADMITTED -> ReservationState.FAILED
                else -> record.state
            }
        }
        syncScope = null
        existingOccupancy = 0
        existingRevision++
        activeStart = null
        accepting = false
        publishedAt = nanoTime()
        validForNanos = 0
    }

    /** 开局取消或回到战役室后由宿主显式解除门控，再发布最新准入事实。 */
    @Synchronized
    fun endStart() {
        activeStart = null
    }

    @Synchronized
    internal fun onRejectedStart(attempt: StartAttempt.Begun, executionNotStarted: Boolean) {
        if (activeStart !== attempt) return
        if (executionNotStarted) endStart() else invalidatePublication()
    }

    /** Same capacity lock as ordinary/handoff admission. Scope is the immutable Direct manifest instance. */
    @Synchronized fun publishSyncScope(scope: String?) {
        if (syncScope == scope) return
        expire()
        syncScope = scope
        syncRecords.values.filter { it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED }
            .forEach { it.state = ReservationState.CANCELLED }
    }

    @Synchronized fun reserveSync(scope: String, token: String, protocolVersion: Int = 2, contentRevision: String? = null): RoomResult<SyncLeaseSnapshot> {
        expire()
        if (requiredContentRevision != null && (protocolVersion != 4 || contentRevision != requiredContentRevision))
            return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (!validSyncToken(token)) return RoomResult.Rejected(RoomFailure.INVALID_ARGUMENT)
        if (closed || scope != syncScope) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        syncRecords[token]?.let { old ->
            if (old.scope != scope || old.protocolVersion != protocolVersion || old.contentRevision != contentRevision) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
            return syncResult(old)
        }
        if (!accepting || !gateFresh() || starting || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (records.size + syncRecords.size >= maxRecords) return RoomResult.Rejected(RoomFailure.LIMIT_REACHED)
        if (capacitySnapshot().available == 0) return RoomResult.Rejected(RoomFailure.FULL)
        val now = nanoTime()
        val record = SyncRecord(scope, token, now, now, protocolVersion = protocolVersion, contentRevision = contentRevision)
        syncRecords[token] = record
        return syncResult(record)
    }

    @Synchronized fun renewSync(scope: String, token: String): RoomResult<SyncLeaseSnapshot> {
        expire()
        val record = syncRecords[token]?.takeIf { it.scope == scope } ?: return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        if (closed || scope != syncScope && record.state != ReservationState.ADMITTED) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (record.state in setOf(ReservationState.RESERVED, ReservationState.CLAIMED)) {
            if (!accepting || !gateFresh() || starting) return RoomResult.Rejected(RoomFailure.NOT_READY)
            record.touched = nanoTime()
        }
        return syncResult(record)
    }

    /** Cancellation cannot revoke an already admitted player or free an in-flight engine slot early. */
    @Synchronized fun releaseSync(scope: String, token: String): RoomResult<Unit> {
        expire()
        val record = syncRecords[token]?.takeIf { it.scope == scope } ?: return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        if (record.state == ReservationState.RESERVED || record.state == ReservationState.CLAIMED) record.state = ReservationState.CANCELLED
        return RoomResult.Value(Unit)
    }

    @Synchronized fun markContentReady(scope: String, token: String, revision: String): RoomResult<SyncLeaseSnapshot> {
        expire()
        val record = syncRecords[token] ?: return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        if (record.scope != scope || scope != syncScope || record.protocolVersion != 4 ||
            record.contentRevision != revision || requiredContentRevision != revision ||
            record.state != ReservationState.RESERVED) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        record.contentReady = true
        return syncResult(record)
    }

    @Synchronized fun claimSync(token: String, connection: ConnectionRef, protocolVersion: Int = 2): RoomResult<Unit> {
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        val record = syncRecords[token] ?: return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        if (requiredContentRevision != null && (protocolVersion != 4 || record.protocolVersion != 4 ||
                record.contentRevision != requiredContentRevision || !record.contentReady)) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (record.scope != syncScope) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (record.connection == connection && (record.state == ReservationState.CLAIMED ||
                record.state == ReservationState.ADMITTED && connection in admitted)) return RoomResult.Value(Unit)
        if (record.state == ReservationState.EXPIRED) return RoomResult.Rejected(RoomFailure.EXPIRED)
        if (record.state != ReservationState.RESERVED || isKnown(connection)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (!accepting || !gateFresh() || starting || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (overCapacity()) return RoomResult.Rejected(RoomFailure.FULL)
        record.connection = connection
        record.state = ReservationState.CLAIMED
        return RoomResult.Value(Unit)
    }

    @Synchronized fun syncPendingCount(): Int { expire(); return syncPendingCountInternal() }
    private fun syncPendingCountInternal(): Int = syncRecords.values.count {
        it.state == ReservationState.RESERVED || it.connection != null && it.connection !in admitted
    }
    private fun syncResult(record: SyncRecord): RoomResult<SyncLeaseSnapshot> = when (record.state) {
        ReservationState.RESERVED, ReservationState.CLAIMED, ReservationState.ADMITTED -> RoomResult.Value(
            SyncLeaseSnapshot(record.scope, if (record.state == ReservationState.ADMITTED) SYNC_TTL_MILLIS else minOf(SYNC_TTL_NANOS - (nanoTime() - record.touched),
                SYNC_MAX_NANOS - (nanoTime() - record.created)).coerceAtLeast(0) / 1_000_000,
                record.state, sampleCapacity(), syncPendingCountInternal()))
        ReservationState.EXPIRED -> RoomResult.Rejected(RoomFailure.EXPIRED)
        else -> RoomResult.Rejected(RoomFailure.INVALID_STATE)
    }

    @Synchronized override fun reserve(request: ReservationRequest): RoomCall<ReservationGrant> =
        reserveWithRemaining(request, request.budget.duration)

    /** Preserve the original request fingerprint, but consume queue/policy waiting from its TTL. */
    @Synchronized fun reserveWithRemaining(request: ReservationRequest, remaining: java.time.Duration): RoomCall<ReservationGrant> {
        require(!remaining.isNegative && remaining <= request.budget.duration)
        expire()
        if (closed || request.target != room) return rejected(RoomFailure.STALE_ROOM)
        records[request.transfer]?.let { old ->
            if (old.request != request) return rejected(RoomFailure.KEY_CONFLICT)
            return when (old.state) {
                ReservationState.RESERVED, ReservationState.CLAIMED, ReservationState.ADMITTED -> value(old.grant)
                ReservationState.EXPIRED -> rejected(RoomFailure.EXPIRED)
                else -> rejected(RoomFailure.INVALID_STATE)
            }
        }
        if (remaining.isZero) return rejected(RoomFailure.EXPIRED)
        if (!accepting || !gateFresh() || mode == AdmissionMode.CLOSED) return rejected(RoomFailure.NOT_READY)
        if (request.compatibility != compatibility) return rejected(RoomFailure.INCOMPATIBLE)
        if (records.size + syncRecords.size >= maxRecords) return rejected(RoomFailure.LIMIT_REACHED)
        if (capacitySnapshot().available == 0) return rejected(RoomFailure.FULL)
        val grant = ReservationGrant(
            ReservationId(UUID.randomUUID().toString()), request.transfer, room, endpoint,
            HandoffToken(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")),
        )
        val record = Record(request, grant, nanoTime(), remaining.toNanos())
        records[request.transfer] = record
        tokens[grant.token] = record
        return value(grant)
    }

    @Synchronized override fun lookup(target: RoomRef, transfer: TransferId): RoomCall<ReservationSnapshot> {
        expire()
        if (closed || target != room) return rejected(RoomFailure.STALE_ROOM)
        return records[transfer]?.let { value(it.snapshot()) } ?: rejected(RoomFailure.NOT_FOUND)
    }

    @Synchronized override fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit> {
        expire()
        if (closed || target != room) return rejected(RoomFailure.STALE_ROOM)
        val record = records[transfer] ?: return rejected(RoomFailure.NOT_FOUND)
        if (record.state == ReservationState.RESERVED) {
            record.state = ReservationState.CANCELLED
            tokens.remove(record.grant.token)
        } else if (record.state !in setOf(ReservationState.CANCELLED, ReservationState.EXPIRED, ReservationState.FAILED)) {
            return rejected(RoomFailure.INVALID_STATE)
        }
        return value(Unit)
    }

    /** 接纳握手前调用；同 token 的其他连接不能抢占已认领位置。 */
    @Synchronized fun claim(token: HandoffToken, connection: ConnectionRef): RoomResult<ReservationSnapshot> {
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        val record = tokens[token] ?: return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        if (record.connection == connection && (record.state == ReservationState.CLAIMED ||
                record.state == ReservationState.ADMITTED && connection in admitted)) {
            return RoomResult.Value(record.snapshot())
        }
        if (record.state != ReservationState.RESERVED || isKnown(connection)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (!accepting || !gateFresh() || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (overCapacity()) return RoomResult.Rejected(RoomFailure.FULL)
        record.connection = connection
        record.state = ReservationState.CLAIMED
        return RoomResult.Value(record.snapshot())
    }

    /** 公开房直连同样先占位，不能挤占已为 handoff 保留的容量。 */
    @Synchronized fun claimDirect(connection: ConnectionRef): RoomResult<Unit> {
        if (requiredContentRevision != null) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (connection in admitted || connection in directClaims) return RoomResult.Value(Unit)
        if (isKnown(connection)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (mode != AdmissionMode.OPEN) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (!accepting || !gateFresh()) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (capacitySnapshot().available == 0) return RoomResult.Rejected(RoomFailure.FULL)
        directClaims[connection] = nanoTime()
        return RoomResult.Value(Unit)
    }

    /** Local evidence only; never extends the sync lease or accepts a disconnected owner. */
    @Synchronized internal fun admittedSyncConnection(scope: String, token: String): ConnectionRef? {
        expire()
        val record = syncRecords[token] ?: return null
        return record.connection?.takeIf { !closed && record.scope == scope &&
            record.state == ReservationState.ADMITTED && it in admitted }
    }
    @Synchronized internal fun resumeSnapshot(scope: String, connection: ConnectionId, remainingMillis: Long): SyncLeaseSnapshot? {
        expire()
        val ref = ConnectionRef(room, connection)
        val state = when (ref) {
            in admitted -> ReservationState.ADMITTED
            in resumeClaims -> ReservationState.CLAIMED
            else -> return null
        }
        return SyncLeaseSnapshot(scope, remainingMillis, state, sampleCapacity(), syncPendingCountInternal())
    }

    /** A proven original participant consumes the same physical capacity as other handshakes. */
    @Synchronized internal fun claimResume(connection: ConnectionRef): RoomResult<Unit> {
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (!gateFresh() || !starting || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (connection in resumeClaims) return RoomResult.Value(Unit)
        if (isKnown(connection)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (sampleCapacity().available == 0) return RoomResult.Rejected(RoomFailure.FULL)
        directClaims[connection] = nanoTime()
        resumeClaims += connection
        return RoomResult.Value(Unit)
    }

    /** Host authority has proved a disconnected participant in this exact live match. Not a new seat. */
    @Synchronized internal fun claimAuthenticatedReconnect(connection: ConnectionRef): RoomResult<Unit> {
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (!accepting || !gateFresh() || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (isKnown(connection)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        directClaims[connection] = nanoTime()
        authenticatedReconnects += connection
        return RoomResult.Value(Unit)
    }

    /** 必须在真实注册完成后调用，CLAIMED 之前不能宣告成功。 */
    @Synchronized fun admit(connection: ConnectionRef): RoomResult<Unit> {
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (connection in admitted) return RoomResult.Value(Unit)
        if (connection in retiringConnections) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (!gateFresh() || (!accepting && !starting) || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (connection !in authenticatedReconnects && overCapacity()) return RoomResult.Rejected(RoomFailure.FULL)
        val record = records.values.firstOrNull { it.connection == connection && it.state == ReservationState.CLAIMED }
        val sync = syncRecords.values.firstOrNull { it.connection == connection && it.state == ReservationState.CLAIMED }
        if (requiredContentRevision != null && connection !in resumeClaims &&
            (sync == null || sync.protocolVersion != 4 || sync.contentRevision != requiredContentRevision || !sync.contentReady))
            return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (record == null && sync == null && connection !in directClaims) return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        authenticatedReconnects.remove(connection)
        resumeClaims.remove(connection)
        directClaims.remove(connection)
        record?.state = ReservationState.ADMITTED
        sync?.let { it.state = ReservationState.ADMITTED; it.touched = nanoTime() }
        admitted += connection
        return RoomResult.Value(Unit)
    }

    /** Revoke an entered registration without claiming that its native connection has closed. */
    @Synchronized fun revokeRegistration(connection: ConnectionRef) {
        if (closed || connection.room != room || connection in admitted) return
        expire()
        if (!isKnown(connection)) return
        retiringConnections += connection
        authenticatedReconnects.remove(connection)
        resumeClaims.remove(connection)
        directClaims.remove(connection)
        records.values.filter { it.connection == connection && it.state == ReservationState.CLAIMED }.forEach {
            it.state = ReservationState.FAILED
            tokens.remove(it.grant.token)
        }
        syncRecords.values.filter { it.connection == connection && it.state == ReservationState.CLAIMED }.forEach {
            it.state = ReservationState.CANCELLED
        }
    }

    /** 目标方真实断开/退役确认；仅撤销注册资格时必须使用 revokeRegistration。 */
    @Synchronized fun left(connection: ConnectionRef) {
        admitted.remove(connection)
        retiringConnections.remove(connection)
        authenticatedReconnects.remove(connection)
        resumeClaims.remove(connection)
        directClaims.remove(connection)
        syncRecords.values.filter { it.connection == connection }.forEach {
            it.connection = null
            if (it.state == ReservationState.CLAIMED || it.state == ReservationState.ADMITTED) it.state = ReservationState.FAILED
        }
        records.values.filter { it.connection == connection && it.state == ReservationState.CLAIMED }.forEach {
            it.state = ReservationState.FAILED
            tokens.remove(it.grant.token)
        }
    }

    @Synchronized fun capacitySnapshot(): RoomCapacity {
        expire()
        return sampleCapacity()
    }

    /** Directory readers must use capacity published for the same Direct room scope. */
    @Synchronized fun publishedSyncCapacity(scope: String): RoomCapacity? {
        if (closed || syncScope != scope || publishedAt == null || !gateFresh()) return null
        expire()
        return sampleCapacity()
    }

    @Synchronized fun snapshots(): List<ReservationSnapshot> { expire(); return records.values.map { it.snapshot() } }

    private fun sampleCapacity(pending: Int = samplePending().total): RoomCapacity {
        val existing = existingOccupancy
        check(existing >= 0) { "Negative existing occupancy" }
        val occupied = (existing.toLong() + admitted.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return RoomCapacity(capacity, occupied, pending)
    }

    private fun samplePending(): PendingAdmissions {
        // isKnown prevents duplicate active ownership. Only retiring sync connections can
        // also appear in retiringConnections, so count that overlap once.
        var handoffReserved = 0
        var handshakes = directClaims.size
        for (record in records.values) {
            when (record.state) {
                ReservationState.RESERVED -> handoffReserved++
                ReservationState.CLAIMED -> handshakes++
                else -> Unit
            }
        }
        var syncReserved = 0
        var syncRegistering = 0
        var syncClosing = 0
        var connectionClosing = retiringConnections.size
        for (record in syncRecords.values) {
            if (record.state == ReservationState.RESERVED) syncReserved++
            val connection = record.connection ?: continue
            if (connection in admitted) continue
            if (record.state == ReservationState.CLAIMED) {
                syncRegistering++
            } else {
                syncClosing++
                // Revocation also tracks this seat in retiringConnections until native close.
                if (connection !in retiringConnections) connectionClosing++
            }
        }
        return PendingAdmissions(syncReserved, syncRegistering, connectionClosing, handshakes, handoffReserved, syncClosing)
    }

    /** 仅淘汰终态记录；宿主须在幂等保留窗口结束后显式调用，不能丢弃仍占容量的记录。 */
    @Synchronized fun forget(transfer: TransferId): RoomResult<Unit> {
        val record = records[transfer] ?: return RoomResult.Value(Unit)
        if (record.state in setOf(ReservationState.RESERVED, ReservationState.CLAIMED)) {
            return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        }
        records.remove(transfer)
        tokens.remove(record.grant.token)
        return RoomResult.Value(Unit)
    }

    @Synchronized fun close() {
        closed = true
        activeStart = null
        records.clear()
        tokens.clear()
        authenticatedReconnects.clear()
        resumeClaims.clear()
        directClaims.clear()
        retiringConnections.clear()
        admitted.clear()
        syncRecords.clear()
        syncScope = null
    }

    /** Retain request identity for at least the maximum request budget; never evict live handshakes. */
    @Synchronized fun maintain(retention: java.time.Duration = java.time.Duration.ofMinutes(10)) {
        require(retention >= java.time.Duration.ofMinutes(5))
        expire()
        val now = nanoTime()
        records.entries.removeIf { (_, record) ->
            val remove = record.state !in setOf(ReservationState.RESERVED, ReservationState.CLAIMED) && now - record.created >= retention.toNanos()
            if (remove) {
                tokens.remove(record.grant.token)
            }
            remove
        }
        syncRecords.entries.removeIf { (_, record) ->
            record.connection == null && record.state !in setOf(ReservationState.RESERVED, ReservationState.CLAIMED) &&
                now - record.created >= retention.toNanos()
        }
    }

    private fun isKnown(connection: ConnectionRef): Boolean = connection in admitted || connection in directClaims ||
        connection in retiringConnections ||
        records.values.any { it.connection == connection && it.state == ReservationState.CLAIMED } ||
        syncRecords.values.any { it.connection == connection }

    private fun overCapacity(): Boolean = sampleCapacity().let { it.occupied.toLong() + it.pending > it.limit }

    private fun expire() {
        val now = nanoTime()
        records.values.filter { (it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED) &&
            now - it.created >= it.lifetimeNanos }.forEach {
            // Expiry revokes admission, not the native connection; retain its seat until left.
            if (it.state == ReservationState.CLAIMED) it.connection?.let(retiringConnections::add)
            it.state = ReservationState.EXPIRED
            tokens.remove(it.grant.token)
        }
        directClaims.entries.removeIf { (connection, claimedAt) ->
            val expired = now - claimedAt >= java.time.Duration.ofSeconds(30).toNanos()
            if (expired) {
                retiringConnections += connection
                authenticatedReconnects.remove(connection)
                resumeClaims.remove(connection)
            }
            expired
        }
        syncRecords.values.filter { (it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED) &&
            (now - it.touched >= SYNC_TTL_NANOS || now - it.created >= SYNC_MAX_NANOS) }.forEach { it.state = ReservationState.EXPIRED }
    }

    private fun <T> value(value: T): RoomCall<T> = RoomCall.completed(RoomResult.Value(value))
    private fun <T> rejected(reason: RoomFailure): RoomCall<T> = RoomCall.completed(RoomResult.Rejected(reason))
    companion object {
        const val SYNC_QUERY_PREFIX = "txjsmd2_"
        const val CONTENT_QUERY_PREFIX = "txjsmd4_"
        const val SYNC_TTL_MILLIS = 90_000L
        const val SYNC_RENEW_MILLIS = 30_000L
        private const val SYNC_TTL_NANOS = SYNC_TTL_MILLIS * 1_000_000
        private const val SYNC_MAX_NANOS = 60L * 60 * 1_000_000_000
        private fun validSyncToken(token: String) = token.matches(Regex("[0-9a-f]{64}"))
    }
}
