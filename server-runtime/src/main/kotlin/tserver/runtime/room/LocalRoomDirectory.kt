package tserver.runtime.room

import tserver.room.*
import java.time.Duration
import java.util.Collections

/** 本地/单协调器目录。写入端是已认证的宿主 SPI；读端只返回不可变描述。 */
class LocalRoomDirectory(
    private val maxRooms: Int = 1024,
    private val nanoTime: () -> Long = System::nanoTime,
) : RoomDirectory {
    private data class Slot(val server: ServerRef, val spec: RoomSpecId)
    private class Record(
        var descriptor: RoomDescriptor,
        val lease: Any,
        var sequence: Long,
        var refreshed: Long,
        val ttl: Long,
    )
    private val records = mutableMapOf<Slot, Record>()
    init { require(maxRooms > 0) }

    /** 新租约替换同一配置的旧实例；旧租约的迟到刷新/关闭不能作用于新实例。 */
    @Synchronized
    fun register(descriptor: RoomDescriptor, ttl: Duration): RoomResult<Lease> {
        require(!ttl.isNegative && !ttl.isZero && ttl <= Duration.ofMinutes(5))
        removeExpired()
        val slot = Slot(descriptor.ref.server, descriptor.spec.id)
        if (records.any { (key, record) -> key != slot && record.descriptor.ref == descriptor.ref }) {
            return RoomResult.Rejected(RoomFailure.KEY_CONFLICT)
        }
        if (slot !in records && records.size >= maxRooms) return RoomResult.Rejected(RoomFailure.LIMIT_REACHED)
        val token = Any()
        records[slot] = Record(descriptor, token, -1, nanoTime(), ttl.toNanos())
        return RoomResult.Value(Lease(descriptor.ref, descriptor.spec.id, token))
    }

    inner class Lease internal constructor(
        private val ref: RoomRef,
        private val spec: RoomSpecId,
        private val token: Any,
    ) : AutoCloseable {
        fun refresh(descriptor: RoomDescriptor, sequence: Long): RoomResult<Unit> =
            refreshLease(ref, spec, token, descriptor, sequence)
        override fun close() = closeLease(ref, spec, token)
    }

    @Synchronized
    private fun refreshLease(
        ref: RoomRef, spec: RoomSpecId, token: Any, descriptor: RoomDescriptor, sequence: Long,
    ): RoomResult<Unit> {
        removeExpired()
        val record = records[Slot(ref.server, spec)] ?: return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (record.lease !== token || descriptor.ref != ref || descriptor.spec.id != spec) {
            return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        }
        if (sequence <= record.sequence) return RoomResult.Rejected(RoomFailure.KEY_CONFLICT)
        record.descriptor = descriptor
        record.sequence = sequence
        record.refreshed = nanoTime()
        return RoomResult.Value(Unit)
    }

    @Synchronized
    private fun closeLease(ref: RoomRef, spec: RoomSpecId, token: Any) {
        val slot = Slot(ref.server, spec)
        if (records[slot]?.lease === token) records.remove(slot)
    }

    @Synchronized
    override fun find(ref: RoomRef): RoomDescriptor? {
        removeExpired()
        return records.values.firstOrNull { it.descriptor.ref == ref }?.descriptor
    }

    @Synchronized
    override fun rooms(): List<RoomDescriptor> {
        removeExpired()
        return Collections.unmodifiableList(records.values.map { it.descriptor })
    }

    private fun removeExpired() {
        val now = nanoTime()
        records.entries.removeIf { now - it.value.refreshed >= it.value.ttl }
    }
}

/** 默认先填满已有大厅；精确房间目标也复查存活、兼容性与可接纳状态。 */
class DirectoryTargetSelector(private val directory: RoomDirectory) : TargetSelector {
    override fun select(request: RouteRequest): RoomCall<SelectedTarget> = RoomCall.completed(selectCached(request))

    private fun selectCached(request: RouteRequest): RoomResult<SelectedTarget> {
        val requestedTarget = request.target
        if (requestedTarget is JoinTarget.External) return RoomResult.Value(SelectedTarget.External(requestedTarget.endpoint))
        val candidates = when (val target = request.target) {
            is JoinTarget.Room -> listOfNotNull(directory.find(target.ref))
            is JoinTarget.Pool -> directory.rooms().filter {
                it.ref.server.cluster == target.ref.cluster && target.ref.pool in it.pools
            }
            is JoinTarget.External -> error("Handled above")
        }
        if (candidates.isEmpty()) return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        val compatible = candidates.filter { it.spec.compatibility == request.compatibility }
        if (compatible.isEmpty()) return RoomResult.Rejected(RoomFailure.INCOMPATIBLE)
        val selected = compatible.filter { it.acceptsNewPlayers }.sortedWith(
            compareByDescending<RoomDescriptor> { it.capacity.occupied.toLong() + it.capacity.pending }
                .thenBy { it.ref.server.server.value }.thenBy { it.ref.instance.value },
        ).firstOrNull() ?: return RoomResult.Rejected(RoomFailure.NOT_READY)
        return RoomResult.Value(SelectedTarget.Managed(selected.ref))
    }
}
