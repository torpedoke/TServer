package tserver.runtime

import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.ChatFrame
import tserver.game.ChatSendFailure
import tserver.game.ChatSendResult
import tserver.game.GamePorts
import tserver.game.HostLifecycle
import tserver.game.LobbyAssignment
import tserver.game.LobbyRequest
import tserver.game.LobbyWritePrecondition
import tserver.game.LockstepCommand
import tserver.game.LockstepSubmitter
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchSnapshot
import tserver.game.MessageConnectionRef
import tserver.game.MessageRoomSnapshot
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.RejectReason
import tserver.game.RoomControl
import tserver.game.SessionId
import tserver.game.Submission
import tserver.game.PlayerView
import tserver.game.RoomControllerAssignment
import tserver.game.ControllerStartRequest
import tserver.game.UnitActionRequest
import tserver.game.UnitActionSubmission
import tserver.game.UnitGameplay
import tserver.game.UnitQuery
import tserver.game.UnitQueryResult

internal class FakeGame : HostLifecycle, MatchObservation, LockstepSubmitter, RoomControl, UnitGameplay {
    var phase: EnginePhase = EnginePhase.ABSENT
    var generation: MatchGeneration = MatchGeneration(1)
    var epoch = tserver.game.SimulationEpoch(0)
    var lastReturnDelay: Int? = null
    var rejectOpen: Boolean = false
    var startResult: OperationResult? = null
    var startCalls: Int = 0
    val guardedStartExpectations: MutableList<LobbyWritePrecondition> = mutableListOf()
    var submitCalls: Int = 0
    var players: List<PlayerView> = emptyList()
    var controller: PlayerId? = null
    var catalog: tserver.game.LobbyCatalog? = null
    override fun lobbyCatalog(): tserver.game.LobbyCatalog? = catalog
    var rejectController: Boolean = false
    val pendingStartRequests: MutableList<ControllerStartRequest> = mutableListOf()
    val pendingLobbyRequests: MutableList<LobbyRequest> = mutableListOf()
    val pendingConnectionEvents: MutableList<tserver.game.ConnectionEvent> = mutableListOf()
    val lobbyActions: MutableList<LobbyRequest> = mutableListOf()
    val submitted: MutableList<LockstepCommand> = mutableListOf()
    val unitQueries: MutableList<UnitQuery> = mutableListOf()
    val unitCountQueries: MutableList<tserver.game.UnitCountQuery> = mutableListOf()
    var unitCount: (tserver.game.UnitCountQuery) -> tserver.game.UnitCountResult = {
        tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
    }
    var playerResourceRead: (tserver.game.PlayerResourceQuery) -> tserver.game.PlayerResourceResult = {
        tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.UNSUPPORTED)
    }
    var unitResourceRead: (tserver.game.UnitResourceQuery) -> tserver.game.UnitResourceResult = {
        tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.UNSUPPORTED)
    }
    override fun readPlayerResources(query: tserver.game.PlayerResourceQuery) = playerResourceRead(query)
    override fun readUnitResources(query: tserver.game.UnitResourceQuery) = unitResourceRead(query)
    val unitActions: MutableList<UnitActionRequest> = mutableListOf()
    var actionRulesRead: () -> tserver.game.UnitActionRulesResult = {
        tserver.game.UnitActionRulesResult.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
    }
    override fun readActionRules(): tserver.game.UnitActionRulesResult = actionRulesRead()
    var unitRead: (UnitQuery) -> UnitQueryResult = { unavailableUnits() }
    var unitWrite: (UnitActionRequest) -> UnitActionSubmission = { unavailableUnitAction() }
    var unitSpawn: (tserver.game.UnitSpawnRequest) -> tserver.game.UnitSpawnSubmission = {
        tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
    }
    val chats: MutableList<String> = mutableListOf()
    val privateChats: MutableList<Pair<PlayerId, String>> = mutableListOf()
    val messageFrames: MutableList<Pair<MessageConnectionRef, ChatFrame>> = mutableListOf()
    var messageInstanceId: String = "fake-instance"
    var messageRecipientsOverride: List<MessageConnectionRef>? = null
    var rejectMessageTargets: Boolean = false
    /** 为 true 时返厅请求保持 PENDING，直到测试显式调用 completeDeferredReturn()。 */
    var deferReturn: Boolean = false
    var rejectReturn: Boolean = false
    var deferDestroy: Boolean = false
    var rejectDestroy: Boolean = false
    var returnCalls: Int = 0
    override fun messageSnapshot(): MessageRoomSnapshot? {
        if (phase != EnginePhase.LOBBY && phase != EnginePhase.IN_MATCH) return null
        val sessionId = SessionId("fake")
        return MessageRoomSnapshot(
            sessionId, messageInstanceId, generation, phase,
            messageRecipientsOverride ?: players.filter { it.connected && it.remoteHuman }.map { player ->
                MessageConnectionRef(sessionId, messageInstanceId, player.id)
            },
        )
    }
    override fun sendMessage(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult {
        val snapshot = messageSnapshot() ?: return ChatSendResult.Rejected(ChatSendFailure.NOT_READY)
        if (rejectMessageTargets || target !in snapshot.recipients) return ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET)
        messageFrames += target to frame
        return ChatSendResult.Submitted
    }
    override fun sendPrivateChat(player: PlayerId, generation: MatchGeneration, text: String): OperationResult {
        if (generation != this.generation || players.none { it.id == player && it.connected }) {
            return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        privateChats += player to text
        return OperationResult.Accepted
    }

    fun ports(): GamePorts = GamePorts(this, this, this, this, this)

    fun availableUnits(): UnitQueryResult.Available {
        val report = report()
        return UnitQueryResult.Available(tserver.game.UnitSnapshot(
            tserver.game.GameplayContext(report.sessionId, report.generation, report.epoch),
            report.tick ?: 0,
            emptyList(),
        ))
    }

    private fun unavailableUnits(): UnitQueryResult.Rejected =
        UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)

    private fun unavailableUnitAction(): UnitActionSubmission.Rejected =
        UnitActionSubmission.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)

    override fun readUnits(query: UnitQuery): UnitQueryResult {
        unitQueries += query
        return unitRead(query)
    }

    override fun submitUnitAction(request: UnitActionRequest): UnitActionSubmission {
        unitActions += request
        return unitWrite(request)
    }

    override fun spawnUnit(request: tserver.game.UnitSpawnRequest): tserver.game.UnitSpawnSubmission = unitSpawn(request)

    override fun report(): EngineReport = EngineReport(
        phase = phase,
        sessionId = SessionId("fake"),
        generation = generation,
        tick = if (phase == EnginePhase.IN_MATCH) 4L else null,
        epoch = epoch,
    )

    override fun load(): OperationResult = OperationResult.Accepted

    override fun openLobby(): OperationResult {
        if (phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        if (rejectOpen || phase != EnginePhase.ABSENT) {
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        phase = EnginePhase.LOBBY
        return OperationResult.Accepted
    }

    override fun startMatch(): OperationResult = startMatchInternal()

    override fun startMatch(expected: LobbyWritePrecondition): OperationResult {
        guardedStartExpectations += expected
        return startMatchInternal()
    }

    private fun startMatchInternal(): OperationResult {
        startCalls += 1
        startResult?.let { return it }
        if (phase != EnginePhase.LOBBY) {
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        phase = EnginePhase.IN_MATCH
        return OperationResult.Accepted
    }

    override fun returnToLobby(delaySeconds: Int): OperationResult {
        returnCalls += 1
        if (phase != EnginePhase.IN_MATCH) {
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        if (rejectReturn) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        lastReturnDelay = delaySeconds
        if (deferReturn) return OperationResult.Accepted
        return completeReturn()
    }

    /** 模拟官方延迟后完成返厅：推进代次并确认新 LOBBY。 */
    fun completeDeferredReturn(): OperationResult {
        if (phase != EnginePhase.IN_MATCH) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        return completeReturn()
    }

    private fun completeReturn(): OperationResult {
        generation = MatchGeneration(generation.value + 1)
        phase = EnginePhase.LOBBY
        return OperationResult.Accepted
    }

    override fun destroy(): OperationResult {
        if (rejectDestroy) return OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        if (deferDestroy) return OperationResult.Accepted
        return completeDestroy()
    }

    /** 模拟官方延迟后完成关房确认。 */
    fun completeDeferredDestroy(): OperationResult = completeDestroy()

    private fun completeDestroy(): OperationResult {
        phase = EnginePhase.DESTROYED
        return OperationResult.Accepted
    }

    override fun snapshot(): MatchSnapshot {
        val report = report()
        return MatchSnapshot(report.sessionId, report.generation, report.tick, players, controller = controller)
    }

    override fun countUnits(query: tserver.game.UnitCountQuery): tserver.game.UnitCountResult {
        unitCountQueries += query
        return unitCount(query)
    }

    override fun submit(command: LockstepCommand): Submission {
        submitCalls += 1
        submitted += command
        return Submission.Queued(command.generation, targetTick = 12)
    }

    override fun sendChat(text: String): OperationResult {
        chats += text
        return OperationResult.Accepted
    }

    override fun assignController(assignment: RoomControllerAssignment): OperationResult {
        if (rejectController) return OperationResult.Rejected(RejectReason.UNSUPPORTED)
        if (assignment.generation != generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        controller = assignment.player
        return OperationResult.Accepted
    }

    override fun startMatchAsController(request: ControllerStartRequest): OperationResult = startAsControllerInternal(request, null)

    override fun startMatchAsController(request: ControllerStartRequest, expected: LobbyWritePrecondition): OperationResult =
        startAsControllerInternal(request, expected)

    private fun startAsControllerInternal(request: ControllerStartRequest, expected: LobbyWritePrecondition?): OperationResult {
        if (request.generation != generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        if (controller != request.actor || players.none { it.id == request.actor && it.connected && it.remoteHuman }) {
            return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        return expected?.let { startMatch(it) } ?: startMatch()
    }

    override fun drainStartRequests(): List<ControllerStartRequest> = pendingStartRequests.toList().also {
        pendingStartRequests.clear()
    }

    override fun drainLobbyRequests(): List<LobbyRequest> =
        pendingLobbyRequests.toList().also { pendingLobbyRequests.clear() }

    override fun drainConnectionEvents(): List<tserver.game.ConnectionEvent> =
        pendingConnectionEvents.toList().also { pendingConnectionEvents.clear() }

    override fun applyLobbyAction(request: LobbyRequest): OperationResult {
        lobbyActions += request
        return OperationResult.Accepted
    }

    override fun disconnect(player: PlayerId, generation: MatchGeneration): OperationResult =
        OperationResult.Accepted

    override fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult = OperationResult.Accepted
}
