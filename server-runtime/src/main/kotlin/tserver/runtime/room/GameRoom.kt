package tserver.runtime.room

import tserver.room.*
import tserver.runtime.application.ApplicationHostedRoom
import tserver.runtime.application.HostedGameRoom

/**
 * 为现有官方游戏会话组合实例身份和路由描述；复用 HostedGameRoom 的插件/关房路径，
 * 不创建第二个引擎。未接入真实容量/公网地址时默认 CLOSED，不伪装成可分配目标。
 */
class GameRoom(
    override val ref: RoomRef,
    override val spec: GameRoomSpec,
    private val hosted: HostedGameRoom,
    private val capacity: () -> RoomCapacity = { RoomCapacity(0, 0, 0) },
    private val endpoint: RedirectEndpoint? = null,
    private val admission: AdmissionMode = AdmissionMode.CLOSED,
    pools: Set<PoolId> = emptySet(),
    override val connections: ConnectionTransport = SessionConnectionTransport(ref, hosted.session),
) : ManagedRoom, ApplicationHostedRoom by hosted {
    private val pools = pools.toSet()
    val session get() = hosted.session
    val commands get() = hosted.commands
    override fun step() = hosted.step()
    override fun consumeRoomTransition() = hosted.consumeRoomTransition()

    override fun describe(lifecycle: RoomLifecycle): RoomDescriptor {
        val phase = when (hosted.roomSnapshot()?.state) {
            tserver.api.application.RoomState.LOBBY -> GamePhase.LOBBY
            tserver.api.application.RoomState.IN_MATCH -> GamePhase.IN_MATCH
            else -> null
        }
        return RoomDescriptor(ref, spec, lifecycle, phase, admission, capacity(), endpoint,
            setOf(RoomCapability.AUTHORITATIVE_GAME, RoomCapability.BATTLEROOM) + connections.capabilities, pools)
    }
}
