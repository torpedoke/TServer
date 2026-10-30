package tserver.runtime.room

import tserver.game.OperationResult
import tserver.room.*
import tserver.runtime.application.HostState
import tserver.runtime.application.RoomHost
import java.util.UUID

/**
 * 一个 Server 的本地多房间托管。工厂可在后续替换成受控 worker 代理，远程对象不冒充 GameSession。
 * 单房生命周期继续委托 RoomHost；清理未确认时既不丢弃旧实例，也不创建新实例。
 */
class ServerRooms(val server: ServerRef, private val maxRooms: Int = 64) {
    private data class Slot(val spec: RoomSpec, val host: RoomHost<ManagedRoom>)
    private val thread = RoomThread()
    private val slots = linkedMapOf<RoomSpecId, Slot>()
    private val draining = mutableSetOf<RoomRef>()
    private var stopping = false
    init { require(maxRooms > 0) }

    /** 工厂为可信组装入口，不接收网络传来的闭包。注册不开放监听。 */
    fun register(spec: RoomSpec, create: (RoomRef) -> ManagedRoom): RoomResult<Unit> {
        thread.check()
        if (stopping) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (spec.id in slots) return RoomResult.Rejected(RoomFailure.KEY_CONFLICT)
        if (slots.size >= maxRooms) return RoomResult.Rejected(RoomFailure.LIMIT_REACHED)
        val host = RoomHost<ManagedRoom> {
            val ref = RoomRef(server, RoomInstanceId(UUID.randomUUID().toString()))
            val created = create(ref)
            // 身份错误也必须保留实例供关闭；检查放在 open()，不要在创建后丢失引用。
            CheckedRoom(created, ref, spec)
        }
        slots[spec.id] = Slot(spec, host)
        return RoomResult.Value(Unit)
    }

    fun open(spec: RoomSpecId): RoomResult<RoomRef> {
        thread.check()
        if (stopping) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        val host = slots[spec]?.host ?: return RoomResult.Rejected(RoomFailure.NOT_FOUND)
        return when (host.open()) {
            OperationResult.Accepted -> RoomResult.Value(requireNotNull(host.room).ref)
            is OperationResult.Rejected -> RoomResult.Rejected(RoomFailure.INVALID_STATE)
        }
    }

    fun close(ref: RoomRef): RoomResult<Unit> {
        thread.check()
        val host = findHost(ref) ?: return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        return when (host.close()) {
            OperationResult.Accepted -> { draining.remove(ref); RoomResult.Value(Unit) }
            is OperationResult.Rejected -> RoomResult.Rejected(RoomFailure.NOT_READY)
        }
    }

    fun drain(ref: RoomRef): RoomResult<Unit> {
        thread.check()
        val host = findHost(ref) ?: return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        if (host.state != HostState.OPEN) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        draining += ref
        return RoomResult.Value(Unit)
    }

    /** 推进已提交的异步关闭和重建。 */
    fun poll() {
        thread.check()
        slots.values.forEach { it.host.pollClose() }
        draining.removeIf { findHost(it) == null }
    }

    fun step() {
        thread.check()
        slots.values.forEach { slot ->
            if (slot.host.state == HostState.OPEN) {
                try {
                    val room = slot.host.room ?: return@forEach
                    room.step()
                    when (room.consumeRoomTransition()) {
                        tserver.runtime.application.PendingRoomTransition.CLOSE -> slot.host.close()
                        tserver.runtime.application.PendingRoomTransition.RESTART ->
                            if (stopping) slot.host.close() else slot.host.restart()
                        null -> Unit
                    }
                    if (slot.host.room?.ref != room.ref) draining.remove(room.ref)
                }
                catch (error: Exception) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    java.util.logging.Logger.getLogger(ServerRooms::class.java.name)
                        .warning("Room step failed; closing instance ${slot.host.room?.ref}")
                    slot.host.close()
                }
            }
        }
    }

    fun snapshots(): List<RoomDescriptor> {
        thread.check()
        return slots.values.mapNotNull { slot ->
            val state = when (slot.host.state) {
                HostState.OPEN -> if (slot.host.room?.ref in draining) RoomLifecycle.DRAINING else RoomLifecycle.READY
                HostState.CLOSING -> RoomLifecycle.CLOSING
                HostState.CLEANUP_FAILED -> RoomLifecycle.CLEANUP_FAILED
                else -> return@mapNotNull null
            }
            slot.host.room?.describe(state)
        }
    }

    fun hostState(spec: RoomSpecId): HostState? { thread.check(); return slots[spec]?.host?.state }

    fun connections(ref: RoomRef): ConnectionTransport? {
        thread.check()
        val host = findHost(ref) ?: return null
        return if (host.state == HostState.OPEN) host.room?.connections else null
    }

    /** 目标准入账本的 accepting 回调还须叠加真实游戏阶段，防止排空后仍创建新预留。 */
    fun acceptsReservations(ref: RoomRef): Boolean {
        thread.check()
        return findHost(ref)?.state == HostState.OPEN && ref !in draining
    }

    /** 只有确认所有宿主已关闭才返回成功；失败引用留给下一次 shutdown 重试。 */
    fun shutdown(): RoomResult<Unit> {
        thread.check()
        stopping = true
        val results = slots.values.map { it.host.shutdown() }
        return if (results.all { it == OperationResult.Accepted }) RoomResult.Value(Unit)
        else RoomResult.Rejected(RoomFailure.NOT_READY)
    }

    private fun findHost(ref: RoomRef): RoomHost<ManagedRoom>? =
        slots.values.firstOrNull { it.host.room?.ref == ref }?.host

    private class CheckedRoom(
        private val delegate: ManagedRoom,
        override val ref: RoomRef,
        override val spec: RoomSpec,
    ) : ManagedRoom by delegate {
        override fun open(): OperationResult = if (delegate.ref != ref || delegate.spec != spec) {
            OperationResult.Rejected(tserver.game.RejectReason.INVALID_CONFIGURATION)
        } else delegate.open()

        override fun describe(lifecycle: RoomLifecycle): RoomDescriptor {
            // 清理失败时，即使原始工厂装错身份，也只按宿主分配的身份报告残留实例。
            val actual = delegate.describe(lifecycle)
            return RoomDescriptor(ref, spec, lifecycle, if (spec.role == RoomRole.GAME) actual.gamePhase else null, actual.admission,
                actual.capacity, actual.endpoint, actual.capabilities, actual.pools)
        }
    }
}
