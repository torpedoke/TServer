package tserver.runtime.room

/** 房间/应用状态机单写者；网络回调只能回投所属编排线程。 */
internal class RoomThread {
    private val owner = Thread.currentThread()
    fun check() { check(Thread.currentThread() === owner) { "Room operation requires its owner thread" } }
}
