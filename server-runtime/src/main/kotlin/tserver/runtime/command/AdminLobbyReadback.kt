package tserver.runtime.command

import tserver.game.*
import tserver.runtime.GameSession

internal sealed interface AdminReadbackPreparation {
    data class Ready(val instanceId: String) : AdminReadbackPreparation
    data class Rejected(val result: AdminWriteResult.Stopped) : AdminReadbackPreparation
}

/** A backend acknowledging a write is not evidence that the intended effect was observed. */
internal fun prepareAdminReadback(session: GameSession, invocation: CommandInvocation, action: LobbyAction,
                                  before: MatchSnapshot): AdminReadbackPreparation {
    fun rejected(code: String, reason: String) = AdminReadbackPreparation.Rejected(AdminWriteResult.Stopped(
        CommandMessage(CommandStatus.FAILED, code + "：" + reason + "；未执行"), false))
    val scope = invocation.scope
    if (scope == null || before.sessionId != scope.sessionId || before.generation != scope.generation || !validAdminRoster(before)) {
        return rejected("FACTS_UNAVAILABLE", "用于回读的会话/名册未确认")
    }
    val report: EngineReport
    val message: MessageRoomSnapshot?
    val support: Set<LobbyOperationKind>
    try {
        report = session.report()
        message = session.messageSnapshot()
        support = session.lobbyOperationSupport()
    } catch (_: Exception) { return rejected("FACTS_UNAVAILABLE", "无法读取当前引擎能力或实例") }
    if (report.phase != EnginePhase.LOBBY || report.sessionId != before.sessionId || report.generation != before.generation ||
        message == null || message.phase != EnginePhase.LOBBY || message.sessionId != before.sessionId || message.generation != before.generation ||
        message.instanceId.isBlank()) return rejected("FACTS_UNAVAILABLE", "实例/阶段变化，无法绑定执行后回读")
    val required = when (action) {
        is LobbyAction.SetTeam -> setOf(LobbyOperationKind.SET_TEAM)
        is LobbyAction.MovePlayer -> setOf(LobbyOperationKind.MOVE_PLAYER)
        is LobbyAction.SwapPlayers -> setOf(LobbyOperationKind.SWAP_PLAYERS)
        LobbyAction.AddAi -> setOf(LobbyOperationKind.ADD_AI)
        is LobbyAction.RemoveAi -> setOf(LobbyOperationKind.REMOVE_AI)
        is LobbyAction.UpdateSettings -> buildSet {
            add(LobbyOperationKind.UPDATE_SETTINGS)
            if (action.patch.teamsLocked != null) add(LobbyOperationKind.SET_TEAMS_LOCKED)
            if (action.patch.fixedTeams != null) add(LobbyOperationKind.SET_FIXED_TEAMS)
            if (action.patch.allowSpectators != null) add(LobbyOperationKind.SET_ALLOW_SPECTATORS)
        }
        is LobbyAction.RemovePlayer -> return rejected("UNSUPPORTED", "此命令不允许通用玩家删除")
    }
    if (!support.containsAll(required)) return rejected("UNSUPPORTED", "后端未声明能力 " + (required - support).joinToString { it.name })
    val patch = (action as? LobbyAction.UpdateSettings)?.patch
    if (patch != null && !adminSettingsKnown(before, patch)) return rejected("FACTS_UNAVAILABLE", "所请求规则尚无有效实测值，无法验证修改")
    if (action == LobbyAction.AddAi && before.lobbyRules?.capacity?.let { it in 1..ADMIN_MAX_MEMBERS } != true) {
        return rejected("FACTS_UNAVAILABLE", "添加AI需要已确认的实际容量")
    }
    return AdminReadbackPreparation.Ready(message.instanceId)
}

/** One immediate, bounded readback, never a retry or per-tick confirmation loop. */
internal fun confirmAdminWrite(session: GameSession, invocation: CommandInvocation, action: LobbyAction,
                              before: MatchSnapshot, instanceId: String): AdminWriteResult {
    val report = session.report()
    val after = session.snapshot()
    val message = session.messageSnapshot()
    val final = session.report()
    val scope = invocation.scope
    if (scope == null || report.sessionId != scope.sessionId || report.generation != scope.generation ||
        report.phase != EnginePhase.LOBBY || final.sessionId != report.sessionId || final.generation != report.generation ||
        final.phase != report.phase || final.startAttempt != report.startAttempt || report.startAttempt != before.startAttempt ||
        after.sessionId != before.sessionId || after.generation != before.generation || !validAdminRoster(after) ||
        message == null || message.sessionId != scope.sessionId || message.generation != scope.generation ||
        message.phase != EnginePhase.LOBBY || message.instanceId != instanceId) {
        return unconfirmedAdminWrite("作用域/阶段在写后变化，不能确认本次效果")
    }
    fun beforeMember(id: PlayerId) = before.players.singleOrNull { it.id == id && it.connected }
    fun sameIncarnation(id: PlayerId): PlayerView? {
        val old = beforeMember(id) ?: return null
        return after.players.singleOrNull { it.id == id && it.generation == old.generation && it.connected &&
            it.joinSequence == old.joinSequence && it.ai == old.ai && it.remoteHuman == old.remoteHuman }
    }
    val matches = when (action) {
        is LobbyAction.UpdateSettings -> adminSettingsMatch(after, action.patch)
        is LobbyAction.SetTeam -> sameIncarnation(action.player)?.let { player ->
            player.slot == action.expectedSlot && when (val team = action.team) {
                is LobbyTeam.Fixed -> player.team == team
                LobbyTeam.Auto -> player.team == LobbyTeam.Auto || player.team == LobbyTeam.Fixed(player.slot % 2)
            }
        } == true
        is LobbyAction.MovePlayer -> sameIncarnation(action.player)?.let { player ->
            when (val position = action.position) {
                is LobbyPosition.Slot -> player.slot == position.index && player.spectator == false
                LobbyPosition.Spectator -> player.spectator == true
            }
        } == true
        is LobbyAction.SwapPlayers -> sameIncarnation(action.first.player)?.slot == action.second.slot &&
            sameIncarnation(action.second.player)?.slot == action.first.slot
        is LobbyAction.RemoveAi -> after.players.none { it.id == action.target.player && it.joinSequence == action.target.joinSequence }
        LobbyAction.AddAi -> {
            val added = after.players.filter { next -> before.players.none { it.id == next.id && it.joinSequence == next.joinSequence } }
            val ai = added.singleOrNull()
            val capacity = before.lobbyRules?.capacity
            ai != null && capacity != null && ai.ai == true && !ai.remoteHuman && ai.connected && ai.spectator == false &&
                ai.slot in 0 until capacity && before.players.none { it.id == ai.id || it.connected && it.slot == ai.slot }
        }
        is LobbyAction.RemovePlayer -> false
    }
    return if (matches) AdminWriteResult.Confirmed else unconfirmedAdminWrite("引擎返回Accepted，但权威快照中的目标效果缺失/不匹配")
}

private fun unconfirmedAdminWrite(reason: String) = AdminWriteResult.Stopped(
    CommandMessage(CommandStatus.FAILED, "UNKNOWN：ENGINE_OPERATION_UNCONFIRMED；" + reason + "；本项结果未确认，勿盲重试"), true)

private fun adminSettingsKnown(snapshot: MatchSnapshot, patch: LobbySettingsPatch): Boolean {
    val ordinary = patch.map != null || patch.aiDifficulty != null || patch.startingUnits != null || patch.fog != null ||
        patch.startingCredits != null || patch.incomeMultiplier != null || patch.noNukes != null || patch.sharedControl != null
    val settings = snapshot.lobbySettings
    val rules = snapshot.lobbyRules
    return (!ordinary || settings != null) &&
        (patch.teamsLocked == null || snapshot.teamsLocked != null) &&
        (patch.fixedTeams == null || rules?.fixedTeams != null) &&
        (patch.allowSpectators == null || rules?.allowSpectators != null) &&
        (patch.revealedMap == null || rules?.revealedMap != null) &&
        (patch.roomLocked == null || rules?.roomLocked != null) &&
        (patch.unitCap == null || rules?.unitCap?.let { it in 1..1_000_000 } == true)
}

private fun adminSettingsMatch(snapshot: MatchSnapshot, patch: LobbySettingsPatch): Boolean {
    if (!adminSettingsKnown(snapshot, patch)) return false
    val settings = snapshot.lobbySettings
    val rules = snapshot.lobbyRules
    fun credits(value: StartingCredits?) = if (value == StartingCredits.Default) StartingCredits.Preset(0) else value
    return (patch.map == null || patch.map == settings?.map) &&
        (patch.aiDifficulty == null || patch.aiDifficulty == settings?.aiDifficulty) &&
        (patch.startingUnits == null || patch.startingUnits == settings?.startingUnits) &&
        (patch.fog == null || patch.fog == settings?.fog) &&
        (patch.startingCredits == null || credits(patch.startingCredits) == credits(settings?.startingCredits)) &&
        (patch.incomeMultiplier == null || patch.incomeMultiplier == settings?.incomeMultiplier) &&
        (patch.noNukes == null || patch.noNukes == settings?.noNukes) &&
        (patch.sharedControl == null || patch.sharedControl == settings?.sharedControl) &&
        (patch.teamsLocked == null || patch.teamsLocked == snapshot.teamsLocked) &&
        (patch.fixedTeams == null || patch.fixedTeams == rules?.fixedTeams) &&
        (patch.allowSpectators == null || patch.allowSpectators == rules?.allowSpectators) &&
        (patch.revealedMap == null || patch.revealedMap == rules?.revealedMap) &&
        (patch.roomLocked == null || patch.roomLocked == rules?.roomLocked) &&
        (patch.unitCap == null || patch.unitCap == rules?.unitCap)
}
