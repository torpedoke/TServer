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
    private var existingOccupancy = existingOccupancy
    private var accepting = accepting
    private var publishedAt: Long? = null
    private var validForNanos: Long = 0
    private var starting = false
    private val records = linkedMapOf<TransferId, Record>()
    private val tokens = mutableMapOf<HandoffToken, Record>()
    private val admitted = mutableSetOf<ConnectionRef>()
    private val directClaims = mutableMapOf<ConnectionRef, Long>()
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
    fun publish(accepting: Boolean, existingOccupancy: Int, validFor: java.time.Duration? = null) {
        require(existingOccupancy >= 0)
        require(validFor == null || (!validFor.isNegative && !validFor.isZero && validFor <= java.time.Duration.ofMinutes(5)))
        this.accepting = accepting && !starting
        this.existingOccupancy = existingOccupancy
        publishedAt = validFor?.let { nanoTime() }
        validForNanos = validFor?.toNanos() ?: 0
    }

    /** Fact sampling failed now. Retain occupancy but invalidate even the in-flight start exception. */
    @Synchronized
    fun invalidatePublication() {
        accepting = false
        publishedAt = nanoTime()
        validForNanos = 0
    }

    private fun gateFresh(): Boolean = publishedAt?.let { nanoTime() - it < validForNanos } ?: true

    /** 原子关闭新准入；有握手在途时拒绝开局，调用方可稍后重试。 */
    @Synchronized
    fun beginStart(): RoomResult<Unit> {
        expire()
        if (closed) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        accepting = false
        starting = true
        // 未认领的预留不能在开局门控之后开始新握手，也不应阻塞已在途握手收敛。
        records.values.filter { it.state == ReservationState.RESERVED }.forEach {
            it.state = ReservationState.CANCELLED
            tokens.remove(it.grant.token)
        }
        return if (sampleCapacity().pending == 0) RoomResult.Value(Unit)
        else RoomResult.Rejected(RoomFailure.NOT_READY)
    }

    /** A rejected, unsubmitted attempt must not leave a hidden start barrier.
     * An existing submitted start is never rolled back by a second caller.
     */
    @Synchronized
    fun tryBeginStart(): RoomResult<Unit> {
        if (starting) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        expire()
        if (closed) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        // Check live handshakes before cancelling reservations. A rejected attempt must leave
        // both admission publication and unrelated reservation grants intact.
        if (directClaims.isNotEmpty() || records.values.any { it.state == ReservationState.CLAIMED }) {
            return RoomResult.Rejected(RoomFailure.NOT_READY)
        }
        return beginStart()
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
        directClaims.clear()
        admitted.clear()
        existingOccupancy = 0
        starting = false
        accepting = false
        publishedAt = nanoTime()
        validForNanos = 0
    }

    /** 开局取消或回到战役室后由宿主显式解除门控，再发布最新准入事实。 */
    @Synchronized
    fun endStart() {
        starting = false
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
        if (records.size >= maxRecords) return rejected(RoomFailure.LIMIT_REACHED)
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

    /** 必须在真实注册完成后调用，CLAIMED 之前不能宣告成功。 */
    @Synchronized fun admit(connection: ConnectionRef): RoomResult<Unit> {
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (connection in admitted) return RoomResult.Value(Unit)
        if (!gateFresh() || (!accepting && !starting) || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (overCapacity()) return RoomResult.Rejected(RoomFailure.FULL)
        val record = records.values.firstOrNull { it.connection == connection && it.state == ReservationState.CLAIMED }
        if (record == null && connection !in directClaims) return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        directClaims.remove(connection)
        record?.state = ReservationState.ADMITTED
        admitted += connection
        return RoomResult.Value(Unit)
    }

    /** 目标方握手失败/真实断开，不是源方断开事件。 */
    @Synchronized fun left(connection: ConnectionRef) {
        admitted.remove(connection)
        directClaims.remove(connection)
        records.values.filter { it.connection == connection && it.state == ReservationState.CLAIMED }.forEach {
            it.state = ReservationState.FAILED
            tokens.remove(it.grant.token)
        }
    }

    @Synchronized fun capacitySnapshot(): RoomCapacity {
        expire()
        return sampleCapacity()
    }

    @Synchronized fun snapshots(): List<ReservationSnapshot> { expire(); return records.values.map { it.snapshot() } }

    private fun sampleCapacity(): RoomCapacity {
        val existing = existingOccupancy
        check(existing >= 0) { "Negative existing occupancy" }
        val occupied = (existing.toLong() + admitted.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return RoomCapacity(capacity, occupied, directClaims.size + records.values.count {
            it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED
        })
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
        records.clear()
        tokens.clear()
        directClaims.clear()
        admitted.clear()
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
    }

    private fun isKnown(connection: ConnectionRef): Boolean = connection in admitted || connection in directClaims ||
        records.values.any { it.connection == connection && it.state == ReservationState.CLAIMED }

    private fun overCapacity(): Boolean = sampleCapacity().let { it.occupied.toLong() + it.pending > it.limit }

    private fun expire() {
        val now = nanoTime()
        records.values.filter { (it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED) &&
            now - it.created >= it.lifetimeNanos }.forEach {
            it.state = ReservationState.EXPIRED
            tokens.remove(it.grant.token)
        }
        directClaims.entries.removeIf { now - it.value >= java.time.Duration.ofSeconds(30).toNanos() }
    }

    private fun <T> value(value: T): RoomCall<T> = RoomCall.completed(RoomResult.Value(value))
    private fun <T> rejected(reason: RoomFailure): RoomCall<T> = RoomCall.completed(RoomResult.Rejected(reason))
}
