package tserver.headless.official115

import tserver.game.LobbyPosition
import tserver.game.LobbyTeam
import tserver.game.OperationResult
import tserver.game.RejectReason

/** 只在官方游戏线程调用。反射与特殊编号留在 headless，移动复用官方槽位表操作。 */
internal class Official115LobbyMembers(networkType: Class<*>, private val playerType: Class<*>,
    private val connectionType: Class<*>) {
    private val lock = networkType.getDeclaredField("bC").apply { check(trySetAccessible()) }
    private val server = networkType.getField("C")
    private val started = networkType.getField("aW")
    private val starting = networkType.getMethod("o")
    private val room = networkType.getField("ay")
    private val teamsLocked = room.type.getField("m")
    private val fixedTeams = room.type.getField("n")
    private val allowSpectators = room.type.getField("o")
    private val peers = networkType.getField("aM")
    private val slot = playerType.getField("k")
    private val teamField = playerType.getField("r")
    private val playerAt = playerType.getMethod("k", Int::class.javaPrimitiveType)
    private val capacity = playerType.getField("c")
    private val freeSpectator = playerType.getMethod("H")
    private val spectator = playerType.getMethod("b")
    private val swappable = playerType.getField("w")
    private val move = networkType.getMethod("a", playerType, Int::class.javaPrimitiveType)
    private val update = networkType.getMethod("M")
    private val broadcast = networkType.getMethod("Q")
    private val owner = connectionType.getField("z")
    private val connected = connectionType.getField("p")
    private val disconnecting = connectionType.getDeclaredField("a").apply { check(trySetAccessible()) }

    fun apply(net: Any, target: Official115Connection, actor: Any?, controller: Any?,
        position: LobbyPosition?, team: LobbyTeam?, allowSwap: Boolean = true): OperationResult {
        val result = synchronized(lock.get(net)) {
            if (!server.getBoolean(net) || started.getBoolean(net) || starting.invoke(net) == true) {
                return@synchronized rejected(RejectReason.INVALID_STATE)
            }
            val player = target.player
            if (player == null || !playerType.isInstance(player) || !target.connected || target.slot < 0 ||
                slot.getInt(player) != target.slot || playerAt.invoke(null, target.slot) !== player ||
                (!target.ai && (!online(net, target.connection) || owner.get(target.connection) !== player))) {
                return@synchronized rejected(RejectReason.INVALID_ARGUMENT)
            }
            val privileged = actor == null || actor === controller
            if (actor != null && (!online(net, actor) || (!privileged && owner.get(actor) !== player))) {
                return@synchronized rejected(RejectReason.NOT_AUTHORIZED)
            }
            val settings = room.get(net) ?: return@synchronized rejected(RejectReason.INVALID_STATE)
            if (!privileged && teamsLocked.getBoolean(settings)) return@synchronized rejected(RejectReason.NOT_AUTHORIZED)
            if (position == null && team == null) return@synchronized rejected(RejectReason.INVALID_ARGUMENT)
            if (team is LobbyTeam.Fixed && team.index !in 0..99) return@synchronized rejected(RejectReason.INVALID_ARGUMENT)
            val currentSpectator = spectator.invoke(player) == true
            if (position == null && (currentSpectator || fixedTeams.getBoolean(settings))) {
                return@synchronized rejected(RejectReason.INVALID_STATE)
            }
            val destination = when (position) {
                null -> target.slot
                is LobbyPosition.Slot -> position.index.takeIf { it in 0 until capacity.getInt(null) }
                    ?: return@synchronized rejected(RejectReason.INVALID_ARGUMENT)
                LobbyPosition.Spectator -> {
                    if (!allowSpectators.getBoolean(settings) || team is LobbyTeam.Fixed) return@synchronized rejected(RejectReason.INVALID_ARGUMENT)
                    if (currentSpectator) target.slot else {
                        if ((freeSpectator.invoke(null) as Int) < 0) return@synchronized rejected(RejectReason.INVALID_STATE)
                        -3
                    }
                }
            }
            if (!allowSwap && position is LobbyPosition.Slot) {
                val occupant = playerAt.invoke(null, destination)
                if (occupant != null && occupant !== player) return@synchronized OperationResult.Rejected(
                    RejectReason.INVALID_STATE, tserver.game.OperationRejectionDetail(
                        tserver.game.OperationFailureCode.STALE_FACTS, "lobby-coordination",
                        mapOf(tserver.game.EXECUTION_NOT_STARTED to "true", "reason" to "destination_occupied")))
            }
            if (!privileged && position is LobbyPosition.Slot) {
                val occupant = playerAt.invoke(null, destination)
                if (occupant != null && occupant !== player && !swappable.getBoolean(occupant) && spectator.invoke(occupant) != true) {
                    return@synchronized rejected(RejectReason.NOT_AUTHORIZED)
                }
            }
            val oldTeam = teamField.getInt(player)
            if (position != null && destination != target.slot) move.invoke(net, player, destination)
            val actualSlot = slot.getInt(player)
            if (position is LobbyPosition.Slot && actualSlot != destination ||
                position == LobbyPosition.Spectator && spectator.invoke(player) != true) {
                return@synchronized rejected(RejectReason.INVALID_STATE)
            }
            val desiredTeam = when {
                position == LobbyPosition.Spectator -> -3
                position != null && fixedTeams.getBoolean(settings) -> actualSlot % 2
                team == LobbyTeam.Auto -> actualSlot % 2
                team is LobbyTeam.Fixed -> team.index
                currentSpectator && position is LobbyPosition.Slot -> actualSlot % 2
                else -> oldTeam
            }
            teamField.setInt(player, desiredTeam)
            update.invoke(net)
            if (teamField.getInt(player) != desiredTeam) rejected(RejectReason.INVALID_STATE) else OperationResult.Accepted
        }
        // 仍在游戏线程，出 bC 锁后再发送，避免持成员锁进入连接发送路径。
        // Q 序列化当前官方名册，不保存或回放一份旧的名单。
        if (result == OperationResult.Accepted) broadcast.invoke(net)
        return result
    }

    private fun online(net: Any, connection: Any): Boolean = connectionType.isInstance(connection) &&
        connected.getBoolean(connection) && !disconnecting.getBoolean(connection) &&
        (peers.get(net) as Iterable<*>).any { it === connection } && owner.get(connection) != null

    private fun rejected(reason: RejectReason) = OperationResult.Rejected(reason)
}
