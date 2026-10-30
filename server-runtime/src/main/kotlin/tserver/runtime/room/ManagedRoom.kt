package tserver.runtime.room

import tserver.room.*
import tserver.runtime.application.HostedRoom

/** 本地运行实例，不是远程代理。生命周期由外层 RoomHost 串行驱动。 */
interface ManagedRoom : HostedRoom {
    val ref: RoomRef
    val spec: RoomSpec
    val connections: ConnectionTransport
    /** 从缓存事实构造描述，不等待网络或数据库。生命周期由宿主提供，不由房间自己宣告释放。 */
    fun describe(lifecycle: RoomLifecycle): RoomDescriptor
    fun step()
    fun consumeRoomTransition(): tserver.runtime.application.PendingRoomTransition? = null
}
