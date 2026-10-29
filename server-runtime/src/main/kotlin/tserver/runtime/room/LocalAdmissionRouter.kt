package tserver.runtime.room

import tserver.room.*

/** 编排线程上的目标路由；目标注册撤销后，旧实例引用立即失效。 */
class LocalAdmissionRouter(private val maxRooms: Int = 1024) : AdmissionClient {
    private val thread = RoomThread()
    private class Registration(val admission: AdmissionClient)
    private val targets = mutableMapOf<RoomRef, Registration>()

    init { require(maxRooms > 0) }

    fun register(room: RoomRef, admission: AdmissionClient): RoomResult<AutoCloseable> {
        thread.check()
        if (room in targets) return RoomResult.Rejected(RoomFailure.KEY_CONFLICT)
        if (targets.size >= maxRooms) return RoomResult.Rejected(RoomFailure.LIMIT_REACHED)
        val registration = Registration(admission)
        targets[room] = registration
        return RoomResult.Value(AutoCloseable {
            thread.check()
            if (targets[room] === registration) targets.remove(room)
        })
    }

    override fun reserve(request: ReservationRequest): RoomCall<ReservationGrant> {
        thread.check()
        return targets[request.target]?.admission?.reserve(request) ?: missing()
    }

    override fun lookup(target: RoomRef, transfer: TransferId): RoomCall<ReservationSnapshot> {
        thread.check()
        return targets[target]?.admission?.lookup(target, transfer) ?: missing()
    }

    override fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit> {
        thread.check()
        return targets[target]?.admission?.cancel(target, transfer) ?: missing()
    }

    private fun <T> missing(): RoomCall<T> = RoomCall.completed(RoomResult.Rejected(RoomFailure.STALE_ROOM))
}
