package tserver.headless.official115

import tserver.game.LobbyPosition
import tserver.game.LobbyTeam
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.OperationFailureCode
import tserver.game.OperationRejectionDetail
import tserver.game.EXECUTION_NOT_STARTED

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
        position: LobbyPosition?, team: LobbyTeam?, allowSwap: Boolean = true,
        selfService: Boolean = false, broadcastChanges: Boolean = true): OperationResult {
        val result = synchronized(lock.get(net)) {
            if (!server.getBoolean(net) || started.getBoolean(net) || starting.invoke(net) == true) {
                return@synchronized preflight(RejectReason.INVALID_STATE, OperationFailureCode.WRONG_PHASE)
            }
            val player = target.player
            if (player == null || !playerType.isInstance(player) || !target.connected || target.slot < 0 ||
                slot.getInt(player) != target.slot || playerAt.invoke(null, target.slot) !== player ||
                (!target.ai && (!online(net, target.connection) || owner.get(target.connection) !== player))) {
                return@synchronized preflight(RejectReason.INVALID_ARGUMENT, OperationFailureCode.STALE_FACTS)
            }
            val privileged = !selfService && (actor == null || actor === controller)
            if (selfService && (actor == null || !online(net, actor) || owner.get(actor) !== player)) {
                return@synchronized preflight(RejectReason.NOT_AUTHORIZED, OperationFailureCode.POLICY_DENIED)
            }
            if (actor != null && (!online(net, actor) || (!privileged && owner.get(actor) !== player))) {
                return@synchronized preflight(RejectReason.NOT_AUTHORIZED, OperationFailureCode.POLICY_DENIED)
            }
            val settings = room.get(net) ?: return@synchronized preflight(RejectReason.INVALID_STATE, OperationFailureCode.FACTS_UNAVAILABLE)
            if (!privileged && teamsLocked.getBoolean(settings)) return@synchronized preflight(RejectReason.NOT_AUTHORIZED, OperationFailureCode.POLICY_DENIED)
            if (position == null && team == null) return@synchronized preflight(RejectReason.INVALID_ARGUMENT, OperationFailureCode.STALE_FACTS)
            if (team is LobbyTeam.Fixed && team.index !in 0..99) return@synchronized preflight(RejectReason.INVALID_ARGUMENT, OperationFailureCode.STALE_FACTS)
            val currentSpectator = spectator.invoke(player) == true
            // Native self_move without an explicit group preserves -3 in the stock path.
            // Typed Move means entering a playing slot; do not silently turn a spectator into a player.
            if (selfService && currentSpectator && position is LobbyPosition.Slot && team == null &&
                !fixedTeams.getBoolean(settings)) return@synchronized preflight(RejectReason.INVALID_STATE,
                    OperationFailureCode.POLICY_DENIED, "spectator_self_move_requires_team")
            if (position == null && (currentSpectator || fixedTeams.getBoolean(settings))) {
                return@synchronized preflight(RejectReason.INVALID_STATE, OperationFailureCode.POLICY_DENIED, "team_change_not_allowed")
            }
            val destination = when (position) {
                null -> target.slot
                is LobbyPosition.Slot -> position.index.takeIf { it in 0 until capacity.getInt(null) }
                    ?: return@synchronized preflight(RejectReason.INVALID_ARGUMENT, OperationFailureCode.STALE_FACTS)
                LobbyPosition.Spectator -> {
                    if (!allowSpectators.getBoolean(settings) || team is LobbyTeam.Fixed) return@synchronized preflight(RejectReason.INVALID_ARGUMENT, OperationFailureCode.POLICY_DENIED, "spectators_not_allowed")
                    if (currentSpectator) target.slot else {
                        if ((freeSpectator.invoke(null) as Int) < 0) return@synchronized preflight(RejectReason.INVALID_STATE, OperationFailureCode.NO_FREE_SLOTS, "spectator_capacity")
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
                    return@synchronized preflight(RejectReason.NOT_AUTHORIZED, OperationFailureCode.POLICY_DENIED)
                }
            }
            val oldTeam = teamField.getInt(player)
            if (position != null && destination != target.slot) move.invoke(net, player, destination)
            val actualSlot = slot.getInt(player)
            if (position is LobbyPosition.Slot && actualSlot != destination ||
                position == LobbyPosition.Spectator && spectator.invoke(player) != true) {
                return@synchronized unconfirmed("move")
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
            if (teamField.getInt(player) != desiredTeam) unconfirmed("set-team") else OperationResult.Accepted
        }
        // 仍在游戏线程，出 bC 锁后再发送，避免持成员锁进入连接发送路径。
        // Q 序列化当前官方名册，不保存或回放一份旧的名单。
        if (result == OperationResult.Accepted && broadcastChanges) broadcast.invoke(net)
        return result
    }

    /** Explicit ordinary-slot swap; neither spectator staging nor a sequence of partial moves. */
    fun swap(net: Any, first: Official115Connection, second: Official115Connection,
        actor: Any?, controller: Any?, broadcastChanges: Boolean = true): OperationResult {
        val result = synchronized(lock.get(net)) {
            if (!server.getBoolean(net) || started.getBoolean(net) || starting.invoke(net) == true)
                return@synchronized preflight(RejectReason.INVALID_STATE, OperationFailureCode.WRONG_PHASE)
            if (actor != null && (actor !== controller || !online(net, actor)))
                return@synchronized preflight(RejectReason.NOT_AUTHORIZED, OperationFailureCode.POLICY_DENIED)
            val settings = room.get(net) ?: return@synchronized preflight(RejectReason.INVALID_STATE, OperationFailureCode.FACTS_UNAVAILABLE)
            // Public plans deliberately do not promise fixed-alliance swaps yet.
            if (fixedTeams.getBoolean(settings)) return@synchronized preflight(RejectReason.UNSUPPORTED, OperationFailureCode.POLICY_DENIED, "fixed_teams")
            val a = first.player
            val b = second.player
            fun valid(record: Official115Connection, player: Any?): Boolean =
                player != null && playerType.isInstance(player) && record.connected &&
                    record.slot in 0 until capacity.getInt(null) && slot.getInt(player) == record.slot &&
                    playerAt.invoke(null, record.slot) === player && spectator.invoke(player) != true &&
                    (record.ai || online(net, record.connection) && owner.get(record.connection) === player)
            if (a === b || first.slot == second.slot || !valid(first, a) || !valid(second, b))
                return@synchronized preflight(RejectReason.INVALID_ARGUMENT, OperationFailureCode.STALE_FACTS)
            val firstTeam = teamField.getInt(a)
            val secondTeam = teamField.getInt(b)
            if (firstTeam !in 0..99 || secondTeam !in 0..99) return@synchronized preflight(RejectReason.INVALID_STATE, OperationFailureCode.FACTS_UNAVAILABLE)
            // ad.a() swaps the occupant and copies the moving player's old team to the displaced player.
            // Preserve each participant's team explicitly while still inside this single member lock.
            move.invoke(net, a, second.slot)
            if (slot.getInt(a) != second.slot || slot.getInt(b) != first.slot ||
                playerAt.invoke(null, second.slot) !== a || playerAt.invoke(null, first.slot) !== b) {
                return@synchronized unconfirmed()
            }
            teamField.setInt(a, firstTeam)
            teamField.setInt(b, secondTeam)
            update.invoke(net)
            if (teamField.getInt(a) != firstTeam || teamField.getInt(b) != secondTeam ||
                slot.getInt(a) != second.slot || slot.getInt(b) != first.slot) unconfirmed() else OperationResult.Accepted
        }
        if (result == OperationResult.Accepted && broadcastChanges) broadcast.invoke(net)
        return result
    }

    private fun unconfirmed(operation: String = "swap") = OperationResult.Rejected(RejectReason.INVALID_STATE,
        tserver.game.OperationRejectionDetail(tserver.game.OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED,
            "lobby-members", mapOf("operation" to operation)))

    private fun online(net: Any, connection: Any): Boolean = connectionType.isInstance(connection) &&
        connected.getBoolean(connection) && !disconnecting.getBoolean(connection) &&
        (peers.get(net) as Iterable<*>).any { it === connection } && owner.get(connection) != null

    /** ONLY before invoking any move/set/update primitive. */
    private fun preflight(reason: RejectReason, code: OperationFailureCode, detail: String = code.name.lowercase()) =
        OperationResult.Rejected(reason, OperationRejectionDetail(code, "lobby-members",
            mapOf(EXECUTION_NOT_STARTED to "true", "reason" to detail)))
}
