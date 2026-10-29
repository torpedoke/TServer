package tserver.room

import java.util.Collections

@JvmInline value class ServerInstanceId(val value: String) {
    init { require(value.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}"))) }
}

/** 一个已认证 Server 的完整房间报告；重启换 instance，旧通道不得覆盖新通道的报告。 */
class ServerPresence(
    val server: ServerRef,
    val instance: ServerInstanceId,
    val sequence: Long,
    rooms: List<RoomDescriptor>,
) {
    val rooms: List<RoomDescriptor> = Collections.unmodifiableList(ArrayList(rooms))
    init {
        require(sequence >= 0 && rooms.all { it.ref.server == server })
        require(rooms.map { it.ref }.distinct().size == rooms.size)
        require(rooms.map { it.spec.id }.distinct().size == rooms.size)
    }
}

/**
 * 已认证控制连接的宿主 SPI；接收方核对归属、实例与单调序号，并使用本地接收时间计算租期。
 * 不能仅凭调用者自填 ServerPresence.server 就信任报告。远程传输和重连握手后续实现。
 */
interface ClusterAgent {
    val server: ServerRef
    fun report(presence: ServerPresence): RoomCall<Unit>
    fun leave(instance: ServerInstanceId): RoomCall<Unit>
}
