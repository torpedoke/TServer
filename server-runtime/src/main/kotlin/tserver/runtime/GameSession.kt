package tserver.runtime

import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.LobbyAssignment
import tserver.game.LockstepCommand
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.RejectReason
import tserver.game.Submission
import tserver.game.MatchGeneration
import tserver.game.RoomActor
import tserver.game.RoomControllerAssignment
import tserver.game.ControllerStartRequest
import tserver.game.LobbyAction
import tserver.game.LobbyCatalog
import tserver.game.LobbyPosition
import tserver.game.LobbyRequest
import tserver.game.LobbySettingsPatch
import tserver.game.LobbyTeam
import tserver.game.StartingCredits

data class RoomRequestOutcome(val request: ControllerStartRequest, val result: OperationResult)

data class LobbyRequestOutcome(val request: LobbyRequest, val result: OperationResult)

data class RoomProcessingResult(
    val controllerUpdate: OperationResult?,
    val startRequests: List<RoomRequestOutcome>,
    val lobbyActions: List<LobbyRequestOutcome> = emptyList(),
)

// 游戏会话, 参数的ports是无头适配器Adapter的能力接口, 不是端口这里.
// 管理战役室和房间生命周期
class GameSession(
    private val ports: GamePorts,
    private val hostPolicy: RoomHostPolicy = FirstPlayerHostPolicy,
) {
    private val lifecycle = SessionLifecycle(ports.lifecycle)

    fun lifecycleStatus(): SessionEndOperation? = lifecycle.status()

    /** 由宿主会话循环调用；不会自行推断胜负或触发结束策略。 */
    fun pollLifecycle(): SessionEndOperation? = lifecycle.poll()

    fun requestEnd(request: SessionEndRequest): OperationResult = lifecycle.request(request)

    fun phase(): EnginePhase = report().phase

    fun report(): EngineReport = ports.lifecycle.report()

    fun snapshot(): MatchSnapshot = ports.observation.snapshot()

    fun lobbyCatalog(): LobbyCatalog? = ports.observation.lobbyCatalog()

    fun messageSnapshot(): tserver.game.MessageRoomSnapshot? = ports.room.messageSnapshot()

    fun sendMessage(target: tserver.game.MessageConnectionRef, frame: tserver.game.ChatFrame): tserver.game.ChatSendResult =
        ports.room.sendMessage(target, frame)

    fun drainTextCommands(): List<tserver.game.PlayerTextCommand> = ports.room.drainTextCommands()

    fun sendPrivateChat(player: PlayerId, generation: MatchGeneration, text: String): OperationResult {
        if (report().generation != generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        return ports.room.sendPrivateChat(player, generation, text)
    }

    fun load(): OperationResult = if (lifecycle.blocksMutations()) {
        OperationResult.Rejected(RejectReason.INVALID_STATE)
    } else ports.lifecycle.load()

    /** 服务端 API 入口，不替代原版默认命令链。来源身份由入口认证层建立。 */
    fun applyLobbyAction(request: LobbyRequest): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (report.phase != EnginePhase.LOBBY) return OperationResult.Rejected(phaseReason(report.phase))
        if (request.generation != report.generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        val snapshot = snapshot()
        if (snapshot.sessionId != report.sessionId || snapshot.generation != request.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        val actor = request.actor
        if (actor is RoomActor.Player) {
            if (snapshot.players.none {
                    it.id == actor.id && it.generation == request.generation && it.connected && it.remoteHuman
                }) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            val changesOwnAssignment = when (val action = request.action) {
                is LobbyAction.MovePlayer -> action.player == actor.id
                is LobbyAction.SetTeam -> action.player == actor.id
                else -> false
            }
            if (snapshot.controller != actor.id && !changesOwnAssignment) {
                return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            }
        }
        if (!validLobbyArguments(request.action)) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        val target = when (val action = request.action) {
            is LobbyAction.RemovePlayer -> action.player
            is LobbyAction.MovePlayer -> action.player
            is LobbyAction.SetTeam -> action.player
            else -> null
        }
        if (target != null && snapshot.players.none {
                it.id == target && it.generation == request.generation && it.connected
            }) {
            return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        }
        val expectedSlot = when (val action = request.action) {
            is LobbyAction.MovePlayer -> action.expectedSlot
            is LobbyAction.SetTeam -> action.expectedSlot
            else -> null
        }
        if (expectedSlot != null && snapshot.players.none { it.id == target && it.slot == expectedSlot }) {
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        // 锁定规则、目录成员资格、槽位容量和官方参数映射在适配器执行时再次检查。
        return ports.room.applyLobbyAction(request)
    }

    private fun validLobbyArguments(action: LobbyAction): Boolean = when (action) {
        is LobbyAction.UpdateSettings -> with(action.patch) {
            val selectedMap = map
            val units = startingUnits
            val credits = startingCredits
            val income = incomeMultiplier
            this != LobbySettingsPatch() &&
                (selectedMap == null || selectedMap.id.value.isNotBlank()) &&
                (units == null || units.value.isNotBlank()) &&
                (credits !is StartingCredits.Preset || credits.index in 0..8) &&
                (income == null || income.isFinite() && income > 0f)
        }
        is LobbyAction.MovePlayer -> (action.expectedSlot?.let { it >= 0 } ?: true) &&
            (action.team?.let(::validLobbyTeam) ?: true) && when (val position = action.position) {
            is LobbyPosition.Slot -> position.index >= 0
            LobbyPosition.Spectator -> true
        }
        is LobbyAction.SetTeam -> (action.expectedSlot?.let { it >= 0 } ?: true) && validLobbyTeam(action.team)
        LobbyAction.AddAi, is LobbyAction.RemovePlayer -> true
    }

    private fun validLobbyTeam(team: LobbyTeam): Boolean = when (team) {
        is LobbyTeam.Fixed -> team.index in 0..99
        LobbyTeam.Auto -> true
    }

    /** 由唯一会话循环驱动；网络回调只入队，不能同步调用本方法。 */
    fun processPendingRoomRequests(): RoomProcessingResult {
        pollLifecycle()
        val update = if (phase() == EnginePhase.LOBBY) refreshRoomController() else null
        val outcomes = ports.room.drainStartRequests().map { request ->
            RoomRequestOutcome(request, requestStartMatch(request.actor, request.generation))
        }
        val lobbyOutcomes = ports.room.drainLobbyRequests().map { request ->
            LobbyRequestOutcome(request, applyLobbyAction(request))
        }
        return RoomProcessingResult(update, outcomes, lobbyOutcomes)
    }

    /** 由会话编排器在战役室名册变化后串行调用；不缓存另一套授权事实。 */
    fun refreshRoomController(): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (phase() != EnginePhase.LOBBY) return rejectedForPhase()
        val snapshot = snapshot()
        val selected = hostPolicy.select(snapshot)
        if (selected == snapshot.controller) return OperationResult.Accepted
        return ports.room.assignController(RoomControllerAssignment(selected, snapshot.generation))
    }

    /** 仅供已认证连接产生的开局请求；调用者不能从聊天参数自行声明 actor。 */
    fun requestStartMatch(actor: PlayerId, generation: MatchGeneration): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (phase() != EnginePhase.LOBBY) return rejectedForPhase()
        val snapshot = snapshot()
        if (generation != snapshot.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        if (snapshot.controller != actor || snapshot.players.none {
                it.id == actor && it.generation == generation && it.connected && it.remoteHuman
            }) {
            return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        return ports.room.startMatchAsController(ControllerStartRequest(actor, generation))
    }


    fun openLobby(): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (report().phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.lifecycle.openLobby()
    }

    // 从战役室开始对局
    fun startMatch(): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        // 启动检查, 现在是否在战役室, 允许开局吗?
        if (report().phase != EnginePhase.LOBBY) {
            // 不在战役室就拒绝
            return rejectedForPhase()
        }
        // 在战役室那就启动
        return ports.lifecycle.startMatch()
    }

    // 返回大厅
    fun returnToLobby(): OperationResult {
        val report = report()
        return requestEnd(SessionEndRequest(report.sessionId, report.generation,
            SessionEndTarget.RETURN_TO_LOBBY, SessionEndReason.ADMINISTRATIVE))
    }

    fun destroy(): OperationResult {
        val report = report()
        return requestEnd(SessionEndRequest(report.sessionId, report.generation,
            SessionEndTarget.CLOSE, SessionEndReason.ADMINISTRATIVE))
    }

    fun submit(command: LockstepCommand): Submission {
        if (lifecycle.blocksMutations()) return Submission.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (report.phase != EnginePhase.IN_MATCH) {
            return Submission.Rejected(phaseReason(report.phase))
        }
        if (command.generation != report.generation) {
            return Submission.Rejected(RejectReason.STALE_GENERATION)
        }
        return ports.lockstep.submit(command)
    }

    fun sendChat(text: String): OperationResult {
        if (report().phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.room.sendChat(text)
    }

    fun disconnect(player: PlayerId): OperationResult {
        val report = report()
        if (report.phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.room.disconnect(player, report.generation)
    }

    fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (report.phase != EnginePhase.LOBBY) {
            return rejectedForPhase()
        }
        if (assignment.generation != report.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        return ports.room.assignLobbyTeam(assignment)
    }

    private fun rejectedForPhase(): OperationResult = OperationResult.Rejected(phaseReason(report().phase))

    private fun phaseReason(phase: EnginePhase): RejectReason = when (phase) {
        EnginePhase.DESTROYED -> RejectReason.DESTROYED
        else -> RejectReason.INVALID_STATE
    }
}
