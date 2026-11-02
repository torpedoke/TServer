package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.api.policy.*
import tserver.api.presentation.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.MatchOutcomePolicy
import tserver.runtime.message.MessageGrants
import tserver.runtime.notification.RoomPresentationRuntime
import tserver.runtime.policy.RoomPolicyRuntime

class HostedPresentationSchedulingTest {
    private fun player(game: FakeGame, id: String = "p", winner: Boolean = false) = PlayerView(
        PlayerId(id), game.generation, 0, true, true, 1, ai = false, spectator = false,
        team = LobbyTeam.Fixed(0), name = id, participantId = MatchParticipantId(id),
        matchState = if (winner) PlayerMatchState(true, false, false, sampledTick = 4) else null)

    @Test fun capturedControllerCommandUsesAuthorityGrantedInTheSameBoundary() {
        val game = FakeGame()
        val text = mutableListOf<PlayerTextCommand>()
        val receipts = mutableListOf<RoomRequestResult>()
        val ports = game.ports().copy(room = object : RoomControl by game {
            override fun drainTextCommands(): List<PlayerTextCommand> = text.toList().also { text.clear() }
            override fun completeTextCommand(request: PlayerTextCommand, result: RoomRequestResult): RoomRequestReceipt? {
                receipts += result
                return null
            }
        })
        val room = HostedGameRoom(GameSession(ports), null, null)
        try {
            assertEquals(OperationResult.Accepted, room.open())
            var executed = 0
            room.commands.pluginCommands("boundary") { true }.register(PluginCommand("controlled", "controller probe",
                CommandAccess.ROOM_CONTROLLER, setOf(RoomPhase.LOBBY)), PluginCommandHandler {
                executed++
                CommandResponse(ReplyStatus.SUCCESS, "controller accepted")
            })
            game.players = listOf(player(game, "A"), player(game, "B").copy(slot = 1, joinSequence = 2))
            room.step()
            assertEquals(PlayerId("A"), game.controller)
            game.players = game.players.map { if (it.id == PlayerId("A")) it.copy(connected = false) else it }
            text += PlayerTextCommand(PlayerId("B"), game.report().sessionId, game.generation, "controlled")

            room.step()

            assertEquals(PlayerId("B"), game.controller)
            assertEquals(1, executed, "Captured B command must authorize after this boundary grants B control")
            assertEquals(listOf(RoomRequestResult.Accepted), receipts)
            room.step()
            assertEquals(1, executed)
        } finally { room.close() }
    }

    @Test fun factAndPolicyCommandsWaitWhileCapturedTextJoinsTheFrozenCommandCut() {
        val game = FakeGame()
        val text = mutableListOf<PlayerTextCommand>()
        val ports = game.ports().copy(room = object : RoomControl by game {
            override fun drainTextCommands(): List<PlayerTextCommand> = text.toList().also { text.clear() }
        })
        val ref = RoomRef(ServerRef(ClusterId("c"), ServerId("s")), RoomInstanceId("command-cut"))
        val policies = RoomPolicyRuntime(ref, PolicySelection(controller = PolicyId("boundary", "choose")))
        lateinit var room: HostedGameRoom
        var injectPolicy = false
        fun input(name: String) = PlayerTextCommand(PlayerId("B"), game.report().sessionId, game.generation, name)
        policies.forOwner("boundary") { true }.registerController("choose") {
            if (injectPolicy) {
                injectPolicy = false
                assertEquals(tserver.runtime.command.CommandStatus.ACCEPTED, room.commands.submitPlayer(input("from-policy")).status)
            }
            ControllerDecision.UseDefault
        }
        room = HostedGameRoom(GameSession(ports, policyRuntime = policies), null, null, roomRef = ref, policyRuntime = policies)
        try {
            assertEquals(OperationResult.Accepted, room.open())
            val executed = mutableListOf<String>()
            for (name in listOf("before", "captured", "from-fact", "from-policy")) {
                val access = if (name == "captured") CommandAccess.ROOM_CONTROLLER else CommandAccess.EVERYONE
                room.commands.pluginCommands("boundary") { true }.register(PluginCommand(name, "boundary probe", access,
                    setOf(RoomPhase.LOBBY)), PluginCommandHandler {
                    executed += name
                    CommandResponse(ReplyStatus.SUCCESS, name)
                })
            }
            game.players = listOf(player(game, "A"))
            room.step()
            assertEquals(PlayerId("A"), game.controller)
            room.pluginSessionServices!!.notifications!!.pluginServices("boundary", MessageGrants()) { true }.events.subscribe {
                if (it is RoomEvent.PlayerJoined) {
                    assertEquals(tserver.runtime.command.CommandStatus.ACCEPTED, room.commands.submitPlayer(input("from-fact")).status)
                }
            }
            game.players = listOf(player(game, "B"))
            assertEquals(tserver.runtime.command.CommandStatus.ACCEPTED, room.commands.submitPlayer(input("before")).status)
            text += input("captured")
            injectPolicy = true

            room.step()

            assertEquals(PlayerId("B"), game.controller)
            assertEquals(listOf("before", "captured"), executed,
                "A count-based drain would consume the callback commands queued ahead of captured text")
            room.step()
            assertEquals(listOf("before", "captured", "from-fact", "from-policy"), executed)
        } finally { room.close(); policies.close() }
    }

    @Test fun selectedWelcomeProviderNeedsNoLoopChangeAndOutputsOnlyOneBlock() {
        val game = FakeGame()
        val room = HostedGameRoom(GameSession(game.ports()), null, null)
        assertEquals(OperationResult.Accepted, room.open())
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("custom", "welcome")))
        var selected = 0
        var unselected = 0
        val api = runtime.forOwner("custom", setOf(PresentationSlot.WELCOME)) { true }
        api.register(PresentationSlot.WELCOME, "other") { unselected++; PresentationOutput("wrong") }
        api.register(PresentationSlot.WELCOME, "welcome") { selected++; PresentationOutput("custom welcome") }
        room.pluginSessionServices!!.installPresentation(runtime)
        game.players = listOf(player(game))
        room.step()
        room.step()
        assertEquals(1, selected)
        assertEquals(0, unselected)
        assertEquals(listOf("custom welcome"), game.messageFrames.map { it.second.text })
        room.close()
    }

    @Test fun chatCommandRepliesAndUiRequestsNeverBecomePresentationCallbacks() {
        val game = FakeGame()
        val text = mutableListOf<PlayerTextCommand>()
        val ports = game.ports().copy(room = object : RoomControl by game {
            override fun drainTextCommands(): List<PlayerTextCommand> = text.toList().also { text.clear() }
        })
        val room = HostedGameRoom(GameSession(ports), null, null)
        assertEquals(OperationResult.Accepted, room.open())
        val runtime = RoomPresentationRuntime(PresentationSelection(welcome = PresentationId("custom", "welcome")))
        var notices = 0
        runtime.forOwner("custom", setOf(PresentationSlot.WELCOME)) { true }.register(PresentationSlot.WELCOME, "welcome") {
            notices++; PresentationOutput("welcome only")
        }
        val services = room.pluginSessionServices!!
        services.installPresentation(runtime)
        room.commands.pluginCommands("custom") { true }.register(PluginCommand("ping", "probe", CommandAccess.EVERYONE,
            setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH)), PluginCommandHandler { CommandResponse(ReplyStatus.SUCCESS, "command reply") })
        val messages = services.notifications!!.pluginServices("chat", MessageGrants(broadcast = true)) { true }.messages
        game.players = listOf(player(game))
        game.controller = PlayerId("p")
        room.step()
        assertEquals(1, notices)
        assertTrue(messages.toRoom(RoomMessage("ordinary chat", null)) is PluginMessageSubmission.Accepted)
        text += PlayerTextCommand(PlayerId("p"), game.report().sessionId, game.generation, "ping")
        game.pendingStartRequests += ControllerStartRequest(PlayerId("p"), game.generation)
        room.step()
        assertEquals(1, notices)
        assertEquals(1, game.startCalls)
        assertTrue(game.messageFrames.any { it.second.text.contains("ordinary chat") })
        assertTrue(game.messageFrames.any { it.second.text.contains("command reply") })
        room.close()
    }

    @Test fun throwingReturnPresenterCannotBlockCommittedReturnAndDefaultPublishesOnce() {
        val game = FakeGame()
        val room = HostedGameRoom(GameSession(game.ports(), outcomePolicy = MatchOutcomePolicy.STANDARD_ELIMINATION), null, null,
            autoReturnPolicy = RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION, 0))
        assertEquals(OperationResult.Accepted, room.open())
        val runtime = RoomPresentationRuntime(PresentationSelection(returnToLobby = PresentationId("custom", "end")))
        var calledAfterCommit = false
        runtime.forOwner("custom", setOf(PresentationSlot.RETURN_TO_LOBBY)) { true }.register(PresentationSlot.RETURN_TO_LOBBY, "end") {
            calledAfterCommit = game.returnCalls == 1 && game.phase == EnginePhase.LOBBY
            error("presentation failed")
        }
        room.pluginSessionServices!!.installPresentation(runtime)
        game.phase = EnginePhase.IN_MATCH
        game.players = listOf(player(game, winner = true))
        room.step()
        assertEquals(1, game.returnCalls)
        assertTrue(calledAfterCommit)
        assertEquals(EnginePhase.LOBBY, game.phase)
        assertEquals(1, game.messageFrames.count { it.second.text.contains("已返回战役室") })
        room.step()
        assertEquals(1, game.returnCalls)
        assertEquals(1, game.messageFrames.count { it.second.text.contains("已返回战役室") })
        room.close()
    }

    @Test fun publishedJoinCallbackUpdatesSelectedGateBeforeCapturedUiRequestIsJudged() {
        val game = FakeGame()
        val ref = RoomRef(ServerRef(ClusterId("c"), ServerId("s")), RoomInstanceId("r"))
        val policies = RoomPolicyRuntime(ref, PolicySelection(startGates = setOf(PolicyId("custom", "ready"))))
        var observedJoin = false
        policies.forOwner("custom") { true }.registerStartGate("ready") {
            if (observedJoin) GateDecision.Deny(GateReason.POLICY) else GateDecision.Allow
        }
        val room = HostedGameRoom(GameSession(game.ports(), policyRuntime = policies), null, null,
            roomRef = ref, policyRuntime = policies)
        assertEquals(OperationResult.Accepted, room.open())
        room.pluginSessionServices!!.notifications!!.pluginServices("custom", MessageGrants()) { true }.events.subscribe {
            if (it is RoomEvent.PlayerJoined) observedJoin = true
        }
        game.players = listOf(player(game))
        game.controller = PlayerId("p")
        game.pendingStartRequests += ControllerStartRequest(PlayerId("p"), game.generation)
        room.step()
        assertTrue(observedJoin)
        assertEquals(0, game.startCalls, "UI must see the state updated by the same-boundary fact callback")
        assertTrue(game.pendingStartRequests.isEmpty())
        room.close()
    }

    @Test fun uiRequestEnqueuedInsideFactCallbackWaitsUntilNextInputBoundary() {
        val game = FakeGame()
        val room = HostedGameRoom(GameSession(game.ports()), null, null)
        assertEquals(OperationResult.Accepted, room.open())
        room.pluginSessionServices!!.notifications!!.pluginServices("custom", MessageGrants()) { true }.events.subscribe {
            if (it is RoomEvent.PlayerJoined) game.pendingStartRequests += ControllerStartRequest(PlayerId("p"), game.generation)
        }
        game.players = listOf(player(game))
        game.controller = PlayerId("p")
        room.step()
        assertEquals(0, game.startCalls)
        assertEquals(1, game.pendingStartRequests.size)
        room.step()
        assertEquals(1, game.startCalls)
        room.close()
    }
}
