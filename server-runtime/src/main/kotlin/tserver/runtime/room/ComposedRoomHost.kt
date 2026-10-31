package tserver.runtime.room

import tserver.game.OperationResult
import tserver.room.*
import tserver.runtime.application.HostState
import tserver.runtime.application.RoomHost
import java.util.UUID

/** 统一实例身份和清理确认；具体组件工厂只能来自已验证的装配计划。 */
class ComposedRoomHost(
    private val server: ServerRef,
    private val plan: RoomAssemblyPlan,
    /** 外层托管（worker、ServerRooms）已分配实例身份时传入；每次调用必须返回新的实例。 */
    private val newRef: () -> RoomRef = { RoomRef(server, RoomInstanceId(UUID.randomUUID().toString())) },
) {
    private val thread = RoomThread()
    private val host = RoomHost {
        val ref = newRef()
        require(ref.server == server) { "Room instance belongs to another server" }
        ComposedRoom(ref, plan)
    }
    // RoomHost 串行使用；阻止组件回调重入其尚未完成的状态迁移。
    private var busy = false

    val state: HostState get() { thread.check(); return host.state }
    val room: ComposedRoom? get() { thread.check(); return host.room }

    fun open(): RoomResult<RoomRef> {
        thread.check()
        if (busy || host.room?.isBusy == true) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        busy = true
        try {
            return when (host.open()) {
                OperationResult.Accepted -> RoomResult.Value(requireNotNull(host.room).ref)
                is OperationResult.Rejected -> RoomResult.Rejected(RoomFailure.NOT_READY)
            }
        } finally { busy = false }
    }

    fun step(): RoomResult<Unit> {
        thread.check()
        if (busy || host.room?.isBusy == true) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        val target = host.room ?: return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (host.state != HostState.OPEN) return RoomResult.Rejected(RoomFailure.NOT_READY)
        busy = true
        try {
            return when (target.step()) {
                OperationResult.Accepted -> RoomResult.Value(Unit)
                is OperationResult.Rejected -> RoomResult.Rejected(RoomFailure.NOT_READY)
            }
        } finally { busy = false }
    }

    fun close(ref: RoomRef): RoomResult<Unit> {
        thread.check()
        if (busy || host.room?.isBusy == true) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        if (host.room?.ref != ref) return RoomResult.Rejected(RoomFailure.STALE_ROOM)
        busy = true
        try {
            return when (host.close()) {
                OperationResult.Accepted -> RoomResult.Value(Unit)
                is OperationResult.Rejected -> RoomResult.Rejected(RoomFailure.NOT_READY)
            }
        } finally { busy = false }
    }

    /** 推进组件报告为 CLOSING 的清理；无在途清理时返回 null。 */
    fun pollClose(): RoomResult<Unit>? {
        thread.check()
        if (busy || host.room?.isBusy == true) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        busy = true
        try {
            return when (host.pollClose() ?: return null) {
                OperationResult.Accepted -> RoomResult.Value(Unit)
                is OperationResult.Rejected -> RoomResult.Rejected(RoomFailure.NOT_READY)
            }
        } finally { busy = false }
    }

    /** 成功只在所有组件同步 close 已返回且 RoomHost 确认后报告。 */
    fun shutdown(): RoomResult<Unit> {
        thread.check()
        if (busy || host.room?.isBusy == true) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        busy = true
        try {
            val result = if (host.state == HostState.CLOSING) requireNotNull(host.pollClose()) else host.shutdown()
            return when (result) {
                OperationResult.Accepted -> RoomResult.Value(Unit)
                is OperationResult.Rejected -> RoomResult.Rejected(RoomFailure.NOT_READY)
            }
        } finally { busy = false }
    }
}
