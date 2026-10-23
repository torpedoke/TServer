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

// 游戏会话, 参数的ports是无头适配器Adapter的能力接口, 不是端口这里.
// 管理战役室和房间生命周期
class GameSession(private val ports: GamePorts) {
    fun phase(): EnginePhase = report().phase

    fun report(): EngineReport = ports.lifecycle.report()

    fun snapshot(): MatchSnapshot = ports.observation.snapshot()

    fun load(): OperationResult = ports.lifecycle.load()

    fun openLobby(): OperationResult {
        if (report().phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.lifecycle.openLobby()
    }

    // 从战役室开始对局
    fun startMatch(): OperationResult {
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
        if (report().phase != EnginePhase.IN_MATCH) {
            return rejectedForPhase()
        }
        return ports.lifecycle.returnToLobby()
    }

    fun destroy(): OperationResult = ports.lifecycle.destroy()

    fun submit(command: LockstepCommand): Submission {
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
