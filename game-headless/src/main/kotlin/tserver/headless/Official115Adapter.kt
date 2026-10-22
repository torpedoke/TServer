package tserver.headless

import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.HostLifecycle
import tserver.game.LobbyAssignment
import tserver.game.LockstepCommand
import tserver.game.LockstepSubmitter
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.RejectReason
import tserver.game.RoomControl
import tserver.game.SessionId
import tserver.game.Submission

class Official115Adapter : HostLifecycle, MatchObservation, LockstepSubmitter, RoomControl {
    private var destroyed = false

    fun ports(): GamePorts = GamePorts(this, this, this, this)

    override fun report(): EngineReport = EngineReport(
        phase = if (destroyed) EnginePhase.DESTROYED else EnginePhase.ABSENT,
        sessionId = SESSION,
        generation = MatchGeneration(0),
        tick = null,
    )

    override fun load(): OperationResult = unavailable()

    override fun openLobby(): OperationResult = unavailable()

    override fun startMatch(): OperationResult = unavailable()

    override fun returnToLobby(): OperationResult = unavailable()

    override fun destroy(): OperationResult {
        destroyed = true
        return OperationResult.Accepted
    }

    override fun snapshot(): MatchSnapshot {
        val report = report()
        return MatchSnapshot(
            sessionId = report.sessionId,
            generation = report.generation,
            tick = report.tick,
            players = emptyList(),
        )
    }

    override fun submit(command: LockstepCommand): Submission = Submission.Rejected(reason())

    override fun sendChat(text: String): OperationResult = unavailable()

    override fun disconnect(player: PlayerId, generation: MatchGeneration): OperationResult = unavailable()

    override fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult = unavailable()

    private fun unavailable(): OperationResult = OperationResult.Rejected(reason())

    private fun reason(): RejectReason = if (destroyed) RejectReason.DESTROYED else RejectReason.UNSUPPORTED

    private companion object {
        val SESSION = SessionId("official-115")
    }
}
