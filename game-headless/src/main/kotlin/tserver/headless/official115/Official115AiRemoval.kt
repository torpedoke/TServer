package tserver.headless.official115

import tserver.game.OperationResult
import tserver.game.RejectReason

/** 只在游戏线程执行；复用官方 f(Player)，不直接清槽位或伪造 AI 连接。 */
internal class Official115AiRemoval(networkType: Class<*>, playerType: Class<*>,
    private val connectionType: Class<*>, private val aiType: Class<*>) {
    private val lock = networkType.getDeclaredField("bC").apply { check(trySetAccessible()) }
    private val server = networkType.getField("C")
    private val started = networkType.getField("aW")
    private val starting = networkType.getMethod("o")
    private val peers = networkType.getField("aM")
    private val connected = connectionType.getField("p")
    private val disconnecting = connectionType.getDeclaredField("a").apply { check(trySetAccessible()) }
    private val owner = connectionType.getField("z")
    private val slot = playerType.getField("k")
    private val playerAt = playerType.getMethod("k", Int::class.javaPrimitiveType)
    private val remove = networkType.getMethod("f", playerType)
    private val broadcast = networkType.getMethod("Q")

    fun apply(net: Any, target: Official115Connection, actor: Any?, controller: Any?): OperationResult {
        val result = synchronized(lock.get(net)) {
            if (!server.getBoolean(net) || started.getBoolean(net) || starting.invoke(net) == true) {
                return@synchronized OperationResult.Rejected(RejectReason.INVALID_STATE)
            }
            if (actor != null && (actor !== controller || !online(net, actor))) {
                return@synchronized OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            }
            val player = target.player
            if (!target.connected || !target.ai || target.remoteHuman || player == null ||
                !aiType.isInstance(player) || target.slot < 0 || slot.getInt(player) != target.slot ||
                playerAt.invoke(null, target.slot) !== player) {
                return@synchronized OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
            }
            // 锁住校验、f() 和回读，防止网络注册线程在中途复用槽位。
            // f() 的 AI 分支不发送踢人包；当前 headless 的名单回调不等待其他线程。
            remove.invoke(net, player)
            if (playerAt.invoke(null, target.slot) != null) OperationResult.Rejected(RejectReason.INVALID_STATE)
            else OperationResult.Accepted
        }
        // Q() 立即广播当前 TEAM_LIST；移除 AI 没有修改 SERVER_INFO 中的房间规则。
        if (result == OperationResult.Accepted) broadcast.invoke(net)
        return result
    }

    private fun online(net: Any, connection: Any): Boolean = connectionType.isInstance(connection) &&
        connected.getBoolean(connection) && !disconnecting.getBoolean(connection) &&
        (peers.get(net) as Iterable<*>).any { it === connection } && owner.get(connection) != null
}
