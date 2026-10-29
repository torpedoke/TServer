package tserver.runtime.room

import tserver.room.*
import java.util.UUID

/** 部署能力的组装根；不继承 GameServer/EntryServer，也不在这里创建官方引擎。 */
class ServerRuntime(
    val rooms: ServerRooms,
    val directory: RoomDirectory,
    val transfers: TransferCoordinator? = null,
    val cluster: ClusterAgent? = null,
    val discovery: DiscoveryPublisher? = null,
) {
    val ref: ServerRef get() = rooms.server
    val instance = ServerInstanceId(UUID.randomUUID().toString())
    private val thread = RoomThread()
    private var sequence = 0L
    init { require(cluster == null || cluster.server == ref) { "Cluster agent belongs to another server" } }

    fun step() {
        thread.check()
        rooms.poll()
        rooms.step()
        transfers?.step()
    }

    /** 调度器按心跳间隔调用并跟踪返回调用；未安装集群能力时明确拒绝。 */
    fun report(): RoomCall<Unit> {
        thread.check()
        val agent = cluster ?: return RoomCall.unsupported()
        check(sequence != Long.MAX_VALUE) { "Server report sequence exhausted" }
        return agent.report(ServerPresence(ref, instance, sequence++, rooms.snapshots()))
    }
}
