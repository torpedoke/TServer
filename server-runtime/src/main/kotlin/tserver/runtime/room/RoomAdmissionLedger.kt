package tserver.runtime.room

import tserver.room.*
import java.util.UUID

/**
 * 一个目标实例的单写者准入账本。所有新连接（含直连）都必须走本账本；已存在的 AI/本地占用
 * 由 existingOccupancy 供给，不能把同一连接同时计入 existingOccupancy 和本账本。
 * claim/admit/left 只由目标适配器在真实握手、注册和关闭事实发生时调用，不暴露给源方 RPC。
 */
class RoomAdmissionLedger(
    val room: RoomRef,
    private val compatibility: CompatibilityKey,
    private val endpoint: RedirectEndpoint,
    private val capacity: Int,
    private val existingOccupancy: () -> Int = { 0 },
    private val accepting: () -> Boolean,
    private val mode: AdmissionMode = AdmissionMode.HANDOFF_ONLY,
    private val maxRecords: Int = 4096,
    private val nanoTime: () -> Long = System::nanoTime,
) : AdmissionClient {
    private class Record(
        val request: ReservationRequest,
        val grant: ReservationGrant,
        val created: Long,
        var state: ReservationState = ReservationState.RESERVED,
        var connection: ConnectionRef? = null,
    ) {
        fun snapshot() = ReservationSnapshot(grant.id, request.transfer, request.target, state, connection)
    }
    private val thread = RoomThread()
    private val records = linkedMapOf<TransferId, Record>()
    private val tokens = mutableMapOf<HandoffToken, Record>()
    private val admitted = mutableSetOf<ConnectionRef>()
    private val directClaims = mutableMapOf<ConnectionRef, Long>()
    private var closed = false

    init { require(capacity >= 0 && maxRecords > 0 && endpoint.query == null) }

    override fun reserve(request: ReservationRequest): RoomCall<ReservationGrant> {
        thread.check()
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
        if (!accepting() || mode == AdmissionMode.CLOSED) return rejected(RoomFailure.NOT_READY)
        if (request.compatibility != compatibility) return rejected(RoomFailure.INCOMPATIBLE)
        if (records.size >= maxRecords) return rejected(RoomFailure.LIMIT_REACHED)
        if (capacitySnapshot().available == 0) return rejected(RoomFailure.FULL)
        val grant = ReservationGrant(
            ReservationId(UUID.randomUUID().toString()), request.transfer, room, endpoint,
            HandoffToken(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")),
        )
        val record = Record(request, grant, nanoTime())
        records[request.transfer] = record
        tokens[grant.token] = record
        return value(grant)
    }

    override fun lookup(target: RoomRef, transfer: TransferId): RoomCall<ReservationSnapshot> {
        thread.check()
        expire()
        if (closed || target != room) return rejected(RoomFailure.STALE_ROOM)
        return records[transfer]?.let { value(it.snapshot()) } ?: rejected(RoomFailure.NOT_FOUND)
    }

    override fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit> {
        thread.check()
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
    fun claim(token: HandoffToken, connection: ConnectionRef): RoomResult<ReservationSnapshot> {
        thread.check()
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        val record = tokens[token] ?: return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        if (record.connection == connection && (record.state == ReservationState.CLAIMED ||
                record.state == ReservationState.ADMITTED && connection in admitted)) {
            return RoomResult.Value(record.snapshot())
        }
        if (record.state != ReservationState.RESERVED || isKnown(connection)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (!accepting() || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (overCapacity()) return RoomResult.Rejected(RoomFailure.FULL)
        record.connection = connection
        record.state = ReservationState.CLAIMED
        return RoomResult.Value(record.snapshot())
    }

    /** 公开房直连同样先占位，不能挤占已为 handoff 保留的容量。 */
    fun claimDirect(connection: ConnectionRef): RoomResult<Unit> {
        thread.check()
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (connection in admitted || connection in directClaims) return RoomResult.Value(Unit)
        if (isKnown(connection)) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (mode != AdmissionMode.OPEN) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (!accepting()) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (capacitySnapshot().available == 0) return RoomResult.Rejected(RoomFailure.FULL)
        directClaims[connection] = nanoTime()
        return RoomResult.Value(Unit)
    }

    /** 必须在真实注册完成后调用，CLAIMED 之前不能宣告成功。 */
    fun admit(connection: ConnectionRef): RoomResult<Unit> {
        thread.check()
        expire()
        if (closed || connection.room != room) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (connection in admitted) return RoomResult.Value(Unit)
        if (!accepting() || mode == AdmissionMode.CLOSED) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (overCapacity()) return RoomResult.Rejected(RoomFailure.FULL)
        val record = records.values.firstOrNull { it.connection == connection && it.state == ReservationState.CLAIMED }
        if (record == null && connection !in directClaims) return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        directClaims.remove(connection)
        record?.state = ReservationState.ADMITTED
        admitted += connection
        return RoomResult.Value(Unit)
    }

    /** 目标方握手失败/真实断开，不是源方断开事件。 */
    fun left(connection: ConnectionRef) {
        thread.check()
        admitted.remove(connection)
        directClaims.remove(connection)
        records.values.filter { it.connection == connection && it.state == ReservationState.CLAIMED }.forEach {
            it.state = ReservationState.FAILED
            tokens.remove(it.grant.token)
        }
    }

    fun capacitySnapshot(): RoomCapacity {
        thread.check()
        expire()
        return sampleCapacity()
    }

    private fun sampleCapacity(): RoomCapacity {
        val existing = existingOccupancy()
        check(existing >= 0) { "Negative existing occupancy" }
        val occupied = (existing.toLong() + admitted.size).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return RoomCapacity(capacity, occupied, directClaims.size + records.values.count {
            it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED
        })
    }

    /** 仅淘汰终态记录；宿主须在幂等保留窗口结束后显式调用，不能丢弃仍占容量的记录。 */
    fun forget(transfer: TransferId): RoomResult<Unit> {
        thread.check()
        val record = records[transfer] ?: return RoomResult.Value(Unit)
        if (record.state in setOf(ReservationState.RESERVED, ReservationState.CLAIMED)) {
            return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        }
        records.remove(transfer)
        tokens.remove(record.grant.token)
        return RoomResult.Value(Unit)
    }

    fun close() {
        thread.check()
        closed = true
        records.clear()
        tokens.clear()
        directClaims.clear()
        admitted.clear()
    }

    private fun isKnown(connection: ConnectionRef): Boolean = connection in admitted || connection in directClaims ||
        records.values.any { it.connection == connection && it.state == ReservationState.CLAIMED }

    private fun overCapacity(): Boolean = sampleCapacity().let { it.occupied.toLong() + it.pending > it.limit }

    private fun expire() {
        val now = nanoTime()
        records.values.filter { (it.state == ReservationState.RESERVED || it.state == ReservationState.CLAIMED) &&
            now - it.created >= it.request.budget.duration.toNanos() }.forEach {
            it.state = ReservationState.EXPIRED
            tokens.remove(it.grant.token)
        }
        directClaims.entries.removeIf { now - it.value >= java.time.Duration.ofSeconds(30).toNanos() }
    }

    private fun <T> value(value: T): RoomCall<T> = RoomCall.completed(RoomResult.Value(value))
    private fun <T> rejected(reason: RoomFailure): RoomCall<T> = RoomCall.completed(RoomResult.Rejected(reason))
}
