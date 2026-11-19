package tserver.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.game.LobbyAction
import tserver.game.LobbyAssignment
import tserver.game.LobbyRequest
import tserver.game.LobbyPosition
import tserver.game.LobbyTeam
import tserver.game.LobbyWritePrecondition
import tserver.game.HostLifecycle
import tserver.game.RoomControl
import tserver.game.ControllerStartRequest
import tserver.game.RoomActor
import tserver.game.LockstepCommand
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.RejectReason
import tserver.game.Submission

class GameSessionTest {
    @Test
    fun `guarded spawn refuses ambiguous frozen slots and blank logical match before backend`() {
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val participant = tserver.game.MatchParticipantId("participant")
        val validOrigin = tserver.game.MatchTimeOrigin("match", java.time.Instant.EPOCH, 0)
        var origin = validOrigin
        val player = PlayerView(PlayerId("p"), game.generation, 0, true, true, 1,
            ai = false, spectator = false, participantId = participant)
        var starters = listOf(player)
        var entered = 0
        val host = object : tserver.game.HostLifecycle by game {
            override fun report() = game.report().copy(matchTimeOrigin = origin)
        }
        val observation = object : tserver.game.MatchObservation {
            override fun snapshot() = game.snapshot().copy(players = listOf(player), participants = listOf(player),
                startParticipants = starters, startFacts = tserver.game.MatchStartFacts(origin, game.generation, 0))
        }
        val gameplay = object : tserver.game.UnitGameplay {
            override fun supportsTrackedSpawns() = true
            override fun spawnGuardedUnit(request: tserver.game.GuardedUnitSpawnRequest): tserver.game.UnitSpawnSubmission {
                entered++
                return tserver.game.UnitSpawnSubmission.Queued(request.expectedContext, 5)
            }
        }
        val session = GameSession(game.ports().copy(lifecycle = host, observation = observation, gameplay = gameplay))
        val request = tserver.game.GuardedUnitSpawnRequest(
            tserver.game.GameplayContext(game.report().sessionId, game.generation, game.epoch), participant, 0, "tank", 1.0, 2.0)
        assertEquals(tserver.game.UnitSpawnSubmission.Queued(request.expectedContext, 5), session.spawnGuardedUnit(request))
        starters = listOf(player, player.copy(id = PlayerId("other"), participantId = tserver.game.MatchParticipantId("other")))
        assertEquals(tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY), session.spawnGuardedUnit(request))
        starters = listOf(player)
        origin = validOrigin.copy(matchId = " ")
        assertEquals(tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY), session.spawnGuardedUnit(request))
        assertEquals(1, entered)
    }

    @Test
    fun `optional catalogue warmup does not escape a report failure or erase previously sampled catalogue`() {
        val game = FakeGame()
        val selection = tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH, tserver.game.LobbyMapId("map"))
        game.catalog = tserver.game.LobbyCatalog(game.generation, listOf(tserver.game.LobbyMapOption(selection, "Map")), emptyList())
        var failReport = false
        var reads = 0
        val host = object : tserver.game.HostLifecycle by game {
            override fun report(): tserver.game.EngineReport {
                if (failReport) error("optional observation unavailable")
                return game.report()
            }
        }
        val observation = object : tserver.game.MatchObservation by game {
            override fun lobbyCatalog(): tserver.game.LobbyCatalog? { reads++; return game.catalog }
        }
        val session = GameSession(game.ports().copy(lifecycle = host, observation = observation))
        assertEquals(OperationResult.Accepted, session.openLobby())
        assertEquals(1, reads)
        failReport = true
        assertEquals(null, session.pollLifecycle())
        failReport = false
        assertEquals(selection, session.cachedLobbyCatalog()!!.maps.single().selection)
        session.captureRoomInput(pollEndLifecycle = false)
        assertEquals(1, reads)
    }

    @Test
    fun allStartPathsRespectTheSameGuard() {
        val actor = PlayerId("host")
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = actor
            players = listOf(PlayerView(actor, generation, 0, true, true, 1))
        }
        var ready = false
        var guarded = 0
        val session = GameSession(fake.ports(), startGuard = { start ->
            guarded++
            if (ready) start() else OperationResult.Rejected(RejectReason.INVALID_STATE)
        })
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), session.startMatch())
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), session.requestStartMatch(actor, fake.generation))
        assertEquals(0, fake.startCalls)
        assertEquals(2, guarded)
        ready = true
        assertEquals(OperationResult.Accepted, session.requestStartMatch(actor, fake.generation))
        assertEquals(1, fake.startCalls)
    }

    @Test
    fun `selected start gate binds sampled lobby facts through server and controller entries`() {
        val actor = PlayerId("host")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = actor
            players = listOf(PlayerView(actor, generation, 0, true, true, 0, ai = false, spectator = false,
                team = LobbyTeam.Fixed(0)))
        }
        val roomRef = tserver.room.RoomRef(tserver.room.ServerRef(tserver.room.ClusterId("test"),
            tserver.room.ServerId("test")), tserver.room.RoomInstanceId("test"))
        val policies = tserver.runtime.policy.RoomPolicyRuntime(roomRef,
            tserver.api.policy.PolicySelection(startGates = setOf(tserver.api.policy.PolicyId("gate", "ready"))))
        policies.forOwner("gate") { true }.registerStartGate("ready") { tserver.api.policy.GateDecision.Allow }
        val observed = mutableListOf<LobbyWritePrecondition>()
        val bound = object : HostLifecycle by game, RoomControl by game {
            override fun startMatch(expected: LobbyWritePrecondition): OperationResult {
                observed += expected
                return game.startMatch(expected)
            }

            override fun startMatchAsController(request: ControllerStartRequest, expected: LobbyWritePrecondition): OperationResult {
                observed += expected
                return game.startMatchAsController(request, expected)
            }
        }
        val session = GameSession(game.ports().copy(lifecycle = bound, room = bound), policyRuntime = policies)

        assertEquals(OperationResult.Accepted, session.startMatch())
        game.phase = EnginePhase.LOBBY
        assertEquals(OperationResult.Accepted, session.requestStartMatch(actor, game.generation))

        assertEquals(2, observed.size)
        observed.forEach { expected ->
            assertEquals(game.report().sessionId, expected.sessionId)
            assertEquals(game.generation, expected.generation)
            assertEquals(actor, expected.controller)
            assertEquals(listOf(actor), expected.members.map { it.player })
            assertEquals(listOf(0), expected.members.map { it.slot })
            assertEquals(listOf(LobbyTeam.Fixed(0)), expected.members.map { it.team })
        }
    }

    @Test
    fun `pre submission stale epoch is rejected without enqueuing`() {
        val fake = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val session = GameSession(fake.ports())
        val old = command(fake.generation)
        fake.epoch = tserver.game.SimulationEpoch(1)
        assertEquals(Submission.Rejected(RejectReason.STALE_GENERATION), session.submit(old))
        assertEquals(0, fake.submitCalls)
        assertTrue(session.submit(old.copy(epoch = fake.epoch)) is Submission.Queued)
    }

    @Test
    fun `member operations allow self management but reject other targets stale positions and offline members`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = host
            players = listOf(player(host, 0, 1), player(guest, 1, 2))
        }
        val session = GameSession(fake.ports())
        fun request(actor: PlayerId, action: LobbyAction) = LobbyRequest(RoomActor.Player(actor), fake.generation, action)
        assertEquals(OperationResult.Accepted, session.applyLobbyAction(request(guest,
            LobbyAction.SetTeam(guest, LobbyTeam.Fixed(2), expectedSlot = 1))))
        assertEquals(OperationResult.Accepted, session.applyLobbyAction(request(host,
            LobbyAction.MovePlayer(guest, LobbyPosition.Slot(2), LobbyTeam.Auto, 1))))
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), session.applyLobbyAction(request(guest,
            LobbyAction.SetTeam(host, LobbyTeam.Auto))))
        val stale = session.applyLobbyAction(request(host, LobbyAction.SetTeam(guest, LobbyTeam.Auto, expectedSlot = 0))) as OperationResult.Rejected
        assertEquals(tserver.game.OperationFailureCode.STALE_FACTS, stale.detail?.code)
        assertEquals("true", stale.detail?.context?.get(tserver.game.EXECUTION_NOT_STARTED))
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), session.applyLobbyAction(request(host,
            LobbyAction.MovePlayer(guest, LobbyPosition.Slot(2), LobbyTeam.Fixed(100)))))
        fake.players = fake.players.map { if (it.id == guest) it.copy(connected = false) else it }
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), session.applyLobbyAction(request(host,
            LobbyAction.SetTeam(guest, LobbyTeam.Auto))))
        assertEquals(2, fake.lobbyActions.size)
    }

    @Test
    fun `lobby and match follow the engine report`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())

        assertEquals(OperationResult.Accepted, session.openLobby())
        assertEquals(EnginePhase.LOBBY, session.phase())
        assertEquals(OperationResult.Accepted, session.startMatch())
        assertEquals(EnginePhase.IN_MATCH, session.phase())
        assertEquals(4L, session.snapshot().tick)
    }

    @Test
    fun `start is rejected before the engine is in the lobby`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())

        val result = session.startMatch()

        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), result)
        assertEquals(0, fake.startCalls)
        assertEquals(EnginePhase.ABSENT, session.phase())
    }

    @Test
    fun `a rejected open leaves the session on the engine phase`() {
        val fake = FakeGame()
        fake.rejectOpen = true
        val session = GameSession(fake.ports())

        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), session.openLobby())
        assertEquals(EnginePhase.ABSENT, session.phase())
    }

    @Test
    fun `stale and destroyed commands are not submitted again`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())
        session.openLobby()
        session.startMatch()
        val current = command(session.report().generation)
        val stale = command(MatchGeneration(0))

        assertTrue(session.submit(current) is Submission.Queued)
        assertEquals(Submission.Rejected(RejectReason.STALE_GENERATION), session.submit(stale))
        assertEquals(OperationResult.Accepted, session.destroy())
        assertEquals(Submission.Rejected(RejectReason.DESTROYED), session.submit(current))

        assertEquals(listOf(current), fake.submitted)
        assertEquals(1, fake.submitCalls)
        assertEquals(EnginePhase.DESTROYED, session.phase())
    }

    @Test
    fun `returning to the lobby retires the previous generation`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())
        session.openLobby()
        session.startMatch()
        val previous = command(session.report().generation)

        assertEquals(OperationResult.Accepted, session.returnToLobby())
        assertEquals(EnginePhase.LOBBY, session.phase())
        session.startMatch()
        assertEquals(Submission.Rejected(RejectReason.STALE_GENERATION), session.submit(previous))
        assertTrue(fake.submitted.isEmpty())
    }

    @Test
    fun `room control stops after destroy and does not accept a stale roster`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())
        val player = PlayerId("p1")

        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), session.assignLobbyTeam(
            LobbyAssignment(player, MatchGeneration(1), team = 1),
        ))
        session.openLobby()
        assertEquals(OperationResult.Accepted, session.sendChat("hello"))
        assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION), session.assignLobbyTeam(
            LobbyAssignment(player, MatchGeneration(0), team = 2),
        ))
        session.destroy()
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), session.sendChat("again"))
        assertEquals(listOf("hello"), fake.chats)
    }

    @Test
    fun `only the current controller may change the room in the lobby`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())
        val controller = PlayerId("p1")
        val other = PlayerId("p2")
        fake.players = listOf(
            player(controller, slot = 0, joinSequence = 1),
            player(other, slot = 1, joinSequence = 2),
        )
        session.openLobby()
        assertEquals(OperationResult.Accepted, session.processPendingRoomRequests().controllerUpdate)
        val generation = session.report().generation

        // 非控制者被拒，且不落到引擎。
        assertEquals(
            OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
            session.applyLobbyAction(request(other, generation)),
        )
        // 过期代次被拒。
        assertEquals(
            OperationResult.Rejected(RejectReason.STALE_GENERATION),
            session.applyLobbyAction(request(controller, MatchGeneration(0))),
        )
        assertTrue(fake.lobbyActions.isEmpty())

        // 控制者通过，交给引擎执行。
        assertEquals(OperationResult.Accepted, session.applyLobbyAction(request(controller, generation)))
        assertEquals(listOf(controller), fake.lobbyActions.map { (it.actor as RoomActor.Player).id })

        // 进入对局后房间操作被拒。
        session.startMatch()
        assertEquals(
            OperationResult.Rejected(RejectReason.INVALID_STATE),
            session.applyLobbyAction(request(controller, session.report().generation)),
        )
    }

    private fun request(actor: PlayerId, generation: MatchGeneration) = LobbyRequest(
        actor = RoomActor.Player(actor),
        generation = generation,
        action = LobbyAction.AddAi,
    )

    private fun player(id: PlayerId, slot: Int, joinSequence: Long) = PlayerView(
        id = id,
        generation = MatchGeneration(1),
        slot = slot,
        connected = true,
        remoteHuman = true,
        joinSequence = joinSequence,
    )

    private fun command(generation: MatchGeneration) = LockstepCommand(
        generation = generation,
        action = "spawn",
        parameters = mapOf("unit" to "builder"),
        target = null,
    )
}
