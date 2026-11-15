package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.OperationResult
import tserver.game.EnginePhase
import tserver.game.GameplayContext
import tserver.game.MatchGeneration
import tserver.game.SessionId
import tserver.game.UnitQueryResult
import tserver.game.UnitSnapshot
import tserver.game.UnitView
import tserver.api.application.RoomState
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import java.time.Duration

class HostedGameRoomTest {
    @Test fun automationRegisteredInsideObservationWaitsUntilNextRoomBoundary() {
        val game = FakeGame()
        val room = HostedGameRoom(GameSession(game.ports()), null, null)
        assertEquals(OperationResult.Accepted, room.open())
        val first = room.commands.pluginRoomAutomation("first") { true }
        val later = room.commands.pluginRoomAutomation("later") { true }
        var created = false
        var lateCalls = 0
        first.subscribe {
            assertThrows(IllegalStateException::class.java) { room.step() }
            if (!created) { created = true; later.subscribe { lateCalls++ } }
        }
        room.step()
        assertEquals(0, lateCalls)
        room.step()
        assertEquals(1, lateCalls)
        room.close()
    }

    private fun policyRuntime() = tserver.runtime.policy.RoomPolicyRuntime(
        tserver.room.RoomRef(
            tserver.room.ServerRef(tserver.room.ClusterId("cluster"), tserver.room.ServerId("server")),
            tserver.room.RoomInstanceId("room"),
        ),
    )

    @Test
    fun `automatic close confirmation exception is adopted without resubmitting`() {
        val game = FakeGame()
        var destroyCalls = 0
        var failReport = false
        val lifecycle = object : tserver.game.HostLifecycle by game {
            override fun destroy(): OperationResult {
                destroyCalls++
                return game.destroy().also { failReport = true }
            }
            override fun report(): tserver.game.EngineReport {
                if (failReport) {
                    failReport = false
                    error("confirmation unavailable")
                }
                return game.report()
            }
        }
        val host = RoomHost {
            HostedGameRoom(GameSession(game.ports().copy(lifecycle = lifecycle),
                outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION), null, null,
                autoReturnPolicy = RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION, 0,
                    endMode = BuiltInEndModes.CLOSE_ROOM))
        }
        assertEquals(OperationResult.Accepted, host.open())
        val room = requireNotNull(host.room)
        game.phase = EnginePhase.IN_MATCH
        game.players = listOf(tserver.game.PlayerView(
            tserver.game.PlayerId("winner"), game.generation, 0, true, true, 1,
            ai = false, spectator = false, team = tserver.game.LobbyTeam.Fixed(0),
            participantId = tserver.game.MatchParticipantId("winner"),
            matchState = tserver.game.PlayerMatchState(true, false, false, sampledTick = 4),
        ))
        assertDoesNotThrow { room.step() }
        assertTrue(room.session.lifecycleStatus()!!.uncertain, "confirmation failure retains the submitted operation as UNKNOWN")
        assertEquals(tserver.runtime.SessionEndSubmissionState.ACCEPTED, room.session.lifecycleStatus()!!.submissionState)
        assertEquals(1, destroyCalls)
        assertEquals(OperationResult.Accepted, host.close())
        assertEquals(1, destroyCalls)
        assertEquals(HostState.CLOSED, host.state)
    }

    @Test
    fun `close confirmation exception does not resubmit destruction during polling`() {
        val game = FakeGame()
        var destroyCalls = 0
        var failReport = false
        val lifecycle = object : tserver.game.HostLifecycle by game {
            override fun destroy(): OperationResult {
                destroyCalls++
                return game.destroy().also { failReport = true }
            }
            override fun report(): tserver.game.EngineReport {
                if (failReport) {
                    failReport = false
                    error("confirmation unavailable")
                }
                return game.report()
            }
        }
        val host = RoomHost { HostedGameRoom(GameSession(game.ports().copy(lifecycle = lifecycle)), null, null) }
        assertEquals(OperationResult.Accepted, host.open())
        assertTrue(host.close() is OperationResult.Rejected)
        assertEquals(HostState.CLOSING, host.state)
        assertEquals(1, destroyCalls)
        assertEquals(OperationResult.Accepted, host.pollClose())
        assertEquals(1, destroyCalls)
        assertEquals(HostState.CLOSED, host.state)
    }

    @Test
    fun `automatic close failure is retained without retry until explicitly requested`() {
        listOf(0, 1).forEach { delay ->
            var now = 0L
            var destroyCalls = 0
            val game = FakeGame().apply { rejectDestroy = true }
            val lifecycle = object : tserver.game.HostLifecycle by game {
                override fun destroy(): OperationResult {
                    destroyCalls++
                    return game.destroy()
                }
            }
            val host = RoomHost {
                HostedGameRoom(
                    GameSession(game.ports().copy(lifecycle = lifecycle),
                        outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION,
                        lifecycleNanoTime = { now }), null, null,
                    autoReturnPolicy = RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION, delay,
                        endMode = BuiltInEndModes.CLOSE_ROOM),
                )
            }
            assertEquals(OperationResult.Accepted, host.open())
            val room = requireNotNull(host.room)
            game.phase = EnginePhase.IN_MATCH
            game.players = listOf(tserver.game.PlayerView(
                tserver.game.PlayerId("winner"), game.generation, 0, true, true, 1,
                ai = false, spectator = false, team = tserver.game.LobbyTeam.Fixed(0),
                participantId = tserver.game.MatchParticipantId("winner"),
                matchState = tserver.game.PlayerMatchState(true, false, false, sampledTick = 4),
            ))
            room.step()
            if (delay > 0) {
                assertNull(room.consumeRoomTransition())
                now = Duration.ofSeconds(delay.toLong()).toNanos()
                room.step()
            }
            assertEquals(PendingRoomTransition.CLOSE, room.consumeRoomTransition())
            assertTrue(host.close() is OperationResult.Rejected)
            assertEquals(HostState.CLEANUP_FAILED, host.state)
            assertEquals(1, destroyCalls)
            repeat(3) { host.pollClose() }
            assertEquals(1, destroyCalls)
            assertSame(room, host.room)
            game.rejectDestroy = false
            assertEquals(OperationResult.Accepted, host.close())
            assertEquals(2, destroyCalls)
            assertEquals(HostState.CLOSED, host.state)
        }
    }

    @Test
    fun `restart countdown keeps messages live until the close is due`() {
        var now = 0L
        val games = mutableListOf<FakeGame>()
        val host = RoomHost {
            val game = FakeGame().also { games += it }
            HostedGameRoom(
                GameSession(game.ports(), outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION,
                    lifecycleNanoTime = { now }), null, null,
                autoReturnPolicy = RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION, 10,
                    endMode = BuiltInEndModes.RESTART_ROOM),
            )
        }
        assertEquals(OperationResult.Accepted, host.open())
        val room = requireNotNull(host.room)
        val game = games.single()
        game.phase = EnginePhase.IN_MATCH
        game.players = listOf(tserver.game.PlayerView(
            tserver.game.PlayerId("winner"), game.generation, 0, true, true, 1,
            ai = false, spectator = false, team = tserver.game.LobbyTeam.Fixed(0),
            participantId = tserver.game.MatchParticipantId("winner"),
            matchState = tserver.game.PlayerMatchState(true, false, false, sampledTick = 4),
        ))
        room.step()
        assertNull(room.consumeRoomTransition())
        assertTrue(game.messageFrames.any { it.second.text.contains("10 秒后将关闭并重新开放房间") })
        now = Duration.ofSeconds(5).toNanos()
        room.step()
        assertNull(room.consumeRoomTransition())
        assertTrue(game.messageFrames.any { it.second.text.contains("5 秒后将关闭并重新开放房间") })
        assertEquals(EnginePhase.IN_MATCH, game.phase)
        now = Duration.ofSeconds(10).toNanos()
        room.step()
        assertEquals(PendingRoomTransition.RESTART, room.consumeRoomTransition())
        assertEquals(OperationResult.Accepted, host.restart())
        assertEquals(EnginePhase.LOBBY, games.last().phase)
        assertEquals(2, games.size)
        host.close()
    }

    @Test
    fun `stale restart countdown never closes a new match`() {
        var now = 0L
        val game = FakeGame()
        val room = HostedGameRoom(
            GameSession(game.ports(), outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION,
                lifecycleNanoTime = { now }), null, null,
            autoReturnPolicy = RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION, 10,
                endMode = BuiltInEndModes.RESTART_ROOM),
        )
        room.open()
        game.phase = EnginePhase.IN_MATCH
        game.players = listOf(tserver.game.PlayerView(
            tserver.game.PlayerId("winner"), game.generation, 0, true, true, 1,
            ai = false, spectator = false, team = tserver.game.LobbyTeam.Fixed(0),
            participantId = tserver.game.MatchParticipantId("winner"),
            matchState = tserver.game.PlayerMatchState(true, false, false, sampledTick = 4),
        ))
        room.step()
        assertNull(room.consumeRoomTransition())
        game.generation = MatchGeneration(game.generation.value + 1)
        game.players = emptyList()
        now = Duration.ofSeconds(10).toNanos()
        room.step()
        assertNull(room.consumeRoomTransition())
        assertEquals(EnginePhase.IN_MATCH, game.phase)
        assertEquals(tserver.runtime.SessionEndFailure.CONTEXT_CHANGED, room.session.lifecycleStatus()?.failure)
        room.close()
    }

    @Test
    fun `result return runs after plugin settlement and publishes new generation over three rounds`() {
        val game = FakeGame()
        val runtime = policyRuntime()
        val session = GameSession(game.ports().copy(observation = object : tserver.game.MatchObservation {
            override fun snapshot() = game.snapshot().let { snapshot ->
                snapshot.copy(players = snapshot.players.map { it.copy(generation = game.generation) })
            }
        }), policyRuntime = runtime)
        val room = HostedGameRoom(session, null, null, policyRuntime = runtime)
        room.open()
        val protections = runtime.forOwnerProtection("fixture") { true }
        var settling = true
        var lease: tserver.api.policy.ProtectionLease? = null
        var scope: tserver.api.MessageScope? = null
        val automation = room.commands.pluginRoomAutomation("fixture") { true }
        automation.subscribe { snapshot ->
            if (snapshot.scope.phase == tserver.api.RoomPhase.IN_MATCH) {
                assertNotNull(session.matchResult(), "结果应先发布再进入插件回调")
                scope = snapshot.scope
                if (settling) {
                    // 结算保护是唯一可以推迟自动结束的手段：有硬期限、可撤销。
                    lease = protections.acquire(tserver.api.policy.AutomaticEndProtectionRequest(
                        snapshot.scope, tserver.api.policy.AutomaticEndProtectionKind.MATCH_DISPOSAL,
                        "settlement", "request-$settling", Duration.ofSeconds(30),
                    ))
                }
            }
        }
        try {
            repeat(3) { round ->
                game.phase = EnginePhase.IN_MATCH
                game.players = listOf(tserver.game.PlayerView(
                    tserver.game.PlayerId("player"), game.generation, 0, true, true, 1,
                    ai = false, spectator = false, team = tserver.game.LobbyTeam.Fixed(0),
                    participantId = tserver.game.MatchParticipantId("winner-$round"),
                    matchState = tserver.game.PlayerMatchState(true, false, false, sampledTick = 4),
                ))
                settling = true
                room.step()
                assertEquals(round, game.returnCalls, "保护期间不得自动返厅")
                settling = false
                lease?.close()
                lease = null
                room.step()
                assertEquals(round + 1, game.returnCalls)
                assertEquals(RoomState.LOBBY, room.roomSnapshot()?.state)
                assertEquals(game.generation.value, room.roomSnapshot()?.context?.generation)
                room.step()
            }
        } finally {
            lease?.close()
            room.close()
        }
    }

    @Test
    fun `hosted room recovers an empty active match without a result event`() {
        val game = FakeGame()
        var now = 0L
        val room = HostedGameRoom(GameSession(game.ports()), null, null, autoReturnNanoTime = { now })
        room.open()
        try {
            game.phase = EnginePhase.IN_MATCH
            room.step()
            now = Duration.ofSeconds(119).toNanos()
            room.step()
            assertEquals(0, game.returnCalls)
            now = Duration.ofSeconds(120).toNanos()
            room.step()
            assertEquals(1, game.returnCalls)
            assertEquals(RoomState.LOBBY, room.roomSnapshot()?.state)
            assertEquals(game.generation.value, room.roomSnapshot()?.context?.generation)
        } finally {
            room.close()
        }
    }

    @Test
    fun `restart mode closes the old room and opens a fresh instance after confirmation`() {
        val games = mutableListOf<FakeGame>()
        val rooms = mutableListOf<HostedGameRoom>()
        val policy = RoomAutoReturnPolicy(
            resultPolicy = ResultReturnPolicy.STANDARD_ELIMINATION,
            delaySeconds = 0,
            endMode = BuiltInEndModes.RESTART_ROOM,
        )
        val host = RoomHost {
            val game = FakeGame().also { games += it }
            HostedGameRoom(
                GameSession(game.ports(), outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION),
                null,
                null,
                autoReturnPolicy = policy,
            ).also { rooms += it }
        }
        assertEquals(OperationResult.Accepted, host.open())
        val first = requireNotNull(host.room)
        val firstGame = games.single().apply {
            phase = EnginePhase.IN_MATCH
            deferDestroy = true
            players = listOf(tserver.game.PlayerView(
                tserver.game.PlayerId("winner"), generation, 0, true, true, 1,
                ai = false, spectator = false, team = tserver.game.LobbyTeam.Fixed(0),
                participantId = tserver.game.MatchParticipantId("winner"),
                matchState = tserver.game.PlayerMatchState(
                    victory = true,
                    defeatedByTech = false,
                    wipedOut = false,
                    surrendered = false,
                    sampledTick = 4,
                ),
            ))
        }

        first.step()
        assertEquals(PendingRoomTransition.RESTART, first.consumeRoomTransition())
        assertNull(first.consumeRoomTransition())
        assertEquals(tserver.runtime.SessionEndTarget.CLOSE, first.session.lifecycleStatus()?.request?.target)

        assertTrue(host.restart() is OperationResult.Rejected)
        assertEquals(HostState.CLOSING, host.state)
        firstGame.completeDeferredDestroy()
        assertEquals(OperationResult.Accepted, host.pollClose())
        assertEquals(HostState.OPEN, host.state)
        assertNotSame(first, host.room)
        assertEquals(2, rooms.size)
        assertEquals(2, games.size)
        assertEquals(EnginePhase.LOBBY, games.last().phase)
    }

    @Test
    fun `injected room orchestrates open publish and confirmed cleanup without official implementation`() {
        val game = FakeGame()
        var opened = 0
        val announcementChanges = mutableListOf<Boolean>()
        val room = HostedGameRoom(GameSession(game.ports()), null, null,
            onOpened = { opened++ }, setReturnAnnouncementsManaged = { announcementChanges += it })
        val host = RoomHost { room }
        assertEquals(OperationResult.Accepted, host.open())
        assertEquals(1, opened)
        assertEquals(RoomState.LOBBY, room.roomSnapshot()?.state)
        room.step()
        assertEquals(OperationResult.Accepted, host.close())
        assertTrue(room.isCloseConfirmed())
        assertNull(host.room)
        // Host semantic presentation takes ownership once and restores the protocol default on cleanup.
        assertEquals(listOf(true, false), announcementChanges)
    }

    @Test
    fun `injected startup failure cleans the same room and does not publish open state`() {
        val game = FakeGame()
        val room = HostedGameRoom(GameSession(game.ports()), null, null, onOpened = { error("startup view failed") })
        val host = RoomHost { room }
        assertTrue(host.open() is OperationResult.Rejected)
        assertEquals(HostState.CLOSED, host.state)
        assertNull(host.room)
        assertTrue(room.isCloseConfirmed())
    }

    @Test
    fun `published room includes a rate limited unit snapshot from the room loop`() {
        val game = FakeGame()
        var now = 0L
        game.unitRead = {
            UnitQueryResult.Available(UnitSnapshot(
                context = GameplayContext(SessionId("fake"), MatchGeneration(1), game.epoch),
                tick = 4,
                units = listOf(UnitView(
                    ref = tserver.game.UnitRef(
                        GameplayContext(SessionId("fake"), MatchGeneration(1), game.epoch), 8),
                    typeKey = "builder",
                    ownerSlot = 0,
                    team = 1,
                    hp = 60.0,
                    maxHp = 60.0,
                    x = 2.0,
                    y = 3.0,
                    dead = false,
                    instanceTags = null,
                    declaredTags = null,
                    memory = null,
                    actionIds = null,
                )),
            ))
        }
        val room = HostedGameRoom(
            GameSession(game.ports()),
            null,
            null,
            unitSampleInterval = Duration.ofSeconds(5),
            unitSampleNanoTime = { now },
        )
        val host = RoomHost { room }
        assertEquals(OperationResult.Accepted, host.open())
        game.phase = EnginePhase.IN_MATCH

        room.step()
        val first = room.roomSnapshot()?.unitSnapshot
        assertEquals(4L, first?.tick)
        assertEquals(listOf(8L), first?.units?.map { it.unitId })
        assertEquals(1, game.unitQueries.size)

        now = Duration.ofSeconds(4).toNanos()
        room.step()
        assertEquals(1, game.unitQueries.size)

        now = Duration.ofSeconds(5).toNanos()
        room.step()
        assertEquals(2, game.unitQueries.size)
    }
    @Test fun sameScopeDisplayCacheUsesObservationCutAndReflectsNativeMutationOnNextBoundary() {
        val game = FakeGame()
        val player = tserver.game.PlayerId("one")
        val roomControl = object : tserver.game.RoomControl by game {
            override fun applyLobbyAction(request: tserver.game.LobbyRequest): OperationResult {
                game.applyLobbyAction(request)
                game.players = game.players.map { if (it.id == player) it.copy(slot = 20, spectator = true) else it }
                return OperationResult.Accepted
            }
        }
        val room = HostedGameRoom(GameSession(game.ports().copy(room = roomControl)), null, null)
        assertEquals(OperationResult.Accepted, room.open())
        try {
            game.players = listOf(tserver.game.PlayerView(player, game.generation, 0, true, true, 1,
                team = tserver.game.LobbyTeam.Fixed(0), ai = false, spectator = false))
            game.pendingLobbyRequests += tserver.game.LobbyRequest(tserver.game.RoomActor.Player(player), game.generation,
                tserver.game.LobbyAction.MovePlayer(player, tserver.game.LobbyPosition.Spectator))
            room.step()
            assertEquals(1, game.lobbyActions.size)
            assertTrue(game.players.single().spectator == true, "The native request executed within this boundary")
            val first = requireNotNull(room.roomSnapshot())
            assertFalse(first.players.single().spectator, "Display cache is the published observation cut, not live readback")
            room.step()
            val next = requireNotNull(room.roomSnapshot())
            assertEquals(first.context, next.context)
            assertTrue(next.players.single().spectator)
            assertEquals(1, game.lobbyActions.size, "Displaying the next cut must not replay the action")
        } finally { room.close() }
    }


}
