package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.EnginePhase
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import java.util.concurrent.atomic.AtomicReference

class PluginRoomAutomationAdapterTest {
    private fun selected(session: GameSession): GameSession = session.also {
        it.automationCoordinator.configure(RoomWriteSelection("test-plugin", "test-plugin"))
    }

    private fun game() = FakeGame().apply {
        phase = EnginePhase.LOBBY
        players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1, ai = false, spectator = false))
    }

    @Test
    fun `only current callback may start and accepted scope cannot submit twice`() {
        val game = game()
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        var retained: AutomationSnapshot? = null
        val results = mutableListOf<RoomStartResult>()
        adapter.subscribe { snapshot ->
            retained = snapshot
            results += adapter.requestStart(snapshot.copy())
            results += adapter.requestStart(snapshot)
            results += adapter.requestStart(snapshot)
        }
        adapter.observe(game.snapshot())
        assertEquals(listOf(RoomStartResult.STALE, RoomStartResult.ACCEPTED, RoomStartResult.STALE), results)
        assertEquals(1, game.startCalls)
        assertEquals(RoomStartResult.STALE, adapter.requestStart(retained!!))
    }

    @Test
    fun `roster change between callback and start rejects stale fact`() {
        val game = game()
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        var result: RoomStartResult? = null
        adapter.subscribe { snapshot ->
            game.players = emptyList()
            result = adapter.requestStart(snapshot)
        }
        adapter.observe(game.snapshot())
        assertEquals(RoomStartResult.STALE, result)
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `sync reservations are separate facts and block start until registration completes`() {
        val game = game().apply { controller = PlayerId("one") }
        var pending = 2
        val session = GameSession(game.ports(), syncPendingProvider = { pending })
        val adapter = PluginRoomAutomationAdapter(session) { true }
        val counts = mutableListOf<Int>()
        val results = mutableListOf<RoomStartResult>()
        adapter.subscribe { snapshot ->
            counts += snapshot.syncPending
            assertEquals("one", snapshot.controller, "controller and sync count must be published together")
            assertEquals(1, snapshot.players.size, "同步占位不能伪造成已连接玩家")
            assertEquals(0, game.startCalls, "request acceptance must not execute inside observe")
            results += adapter.requestStart(snapshot)
        }
        adapter.observe(game.snapshot())
        assertEquals(0, game.startCalls)
        pending = 0
        adapter.observe(game.snapshot())
        assertEquals(listOf(2, 0), counts)
        assertEquals(listOf(RoomStartResult.UNAVAILABLE, RoomStartResult.ACCEPTED), results)
        assertEquals(1, game.startCalls)
    }

    @Test
    fun `sync reservation arriving within callback invalidates earlier ready fact`() {
        val game = game()
        var pending = 0
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports(), syncPendingProvider = { pending })) { true }
        var result: RoomStartResult? = null
        adapter.subscribe { snapshot ->
            assertEquals(0, snapshot.syncPending)
            pending = 1
            result = adapter.requestStart(snapshot)
        }
        adapter.observe(game.snapshot())
        assertEquals(RoomStartResult.STALE, result)
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `final session guard still arbitrates after automation fact is checked`() {
        val game = game()
        var guarded = false
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports(), startGuard = {
            guarded = true
            tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
        })) { true }
        var result: RoomStartResult? = null
        adapter.subscribe { result = adapter.requestStart(it) }
        adapter.observe(game.snapshot())
        assertTrue(guarded)
        assertEquals(RoomStartResult.ACCEPTED, result, "ACCEPTED means queued, not executed")
        val receipt = adapter.drainExecutions().results.single()
        assertEquals(AutomationOperationKind.START, receipt.kind)
        assertEquals(AutomationExecutionState.UNKNOWN, receipt.state)
        assertEquals("INVALID_STATE", receipt.code)
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `sync arriving after queued acceptance revokes execution and reports a receipt`() {
        val game = game()
        var pending = 0
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports(), syncPendingProvider = { pending })) { true }
        var result: RoomStartResult? = null
        adapter.subscribe { snapshot ->
            result = adapter.requestStart(snapshot)
            assertEquals(0, game.startCalls)
            assertTrue(adapter.drainExecutions().results.isEmpty())
            pending = 1
        }
        adapter.observe(game.snapshot())
        assertEquals(RoomStartResult.ACCEPTED, result)
        assertEquals(0, game.startCalls)
        val receipt = adapter.drainExecutions().results.single()
        assertEquals(AutomationOperationKind.START, receipt.kind)
        assertEquals(AutomationExecutionState.REJECTED, receipt.state)
        assertEquals("CONTEXT_REVOKED", receipt.code)
    }

    @Test
    fun `sync arriving inside final start guard is rechecked before engine submission`() {
        val game = game()
        var pending = 0
        var guarded = false
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports(),
            syncPendingProvider = { pending }, startGuard = { start ->
                guarded = true
                pending = 1
                start()
            })) { true }
        var result: RoomStartResult? = null
        adapter.subscribe { result = adapter.requestStart(it) }
        adapter.observe(game.snapshot())
        assertEquals(RoomStartResult.ACCEPTED, result)
        assertTrue(guarded)
        assertEquals(0, game.startCalls)
        val receipt = adapter.drainExecutions().results.single()
        assertEquals(AutomationExecutionState.REJECTED, receipt.state)
        assertEquals("STALE_FACTS", receipt.code)
    }

    @Test
    fun `copied and reconstructed sync facts never grant current callback authority`() {
        val game = game()
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports(), syncPendingProvider = { 1 })) { true }
        val results = mutableListOf<RoomStartResult>()
        adapter.subscribe { snapshot ->
            val copied = snapshot.copy()
            assertEquals(snapshot, copied)
            assertNotSame(snapshot, copied)
            assertEquals(1, copied.syncPending, "copy must preserve the observed sync count")
            results += adapter.requestStart(copied)
            results += adapter.requestStart(snapshot.copy(syncPending = 0))
            results += adapter.requestStart(AutomationSnapshot(snapshot.scope, snapshot.players,
                snapshot.controller, snapshot.syncPending))
            results += adapter.requestStart(snapshot)
        }
        adapter.observe(game.snapshot())
        assertEquals(listOf(RoomStartResult.STALE, RoomStartResult.STALE, RoomStartResult.STALE,
            RoomStartResult.UNAVAILABLE), results)
        assertTrue(adapter.drainExecutions().results.isEmpty(), "no unauthorized copy may enter the execution queue")
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `lobby reads reject a sync count changed during the callback`() {
        val game = game()
        var pending = 1
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports(), syncPendingProvider = { pending })) { true }
        var result: LobbyPlayersResult? = null
        adapter.subscribe { snapshot ->
            assertEquals(1, snapshot.syncPending)
            pending = 2
            result = adapter.lobbyAutomation.players(snapshot)
        }
        adapter.observe(game.snapshot())
        assertEquals(LobbyAutomationResult.STALE, (result as LobbyPlayersResult.Rejected).reason)
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `phase generation and adapter instance changes invalidate the request`() {
        for (mutation in listOf<(FakeGame) -> Unit>(
            { it.phase = EnginePhase.IN_MATCH },
            { it.generation = tserver.game.MatchGeneration(2) },
            { it.messageInstanceId = "new-instance" },
        )) {
            val game = game()
            val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
            var result: RoomStartResult? = null
            adapter.subscribe { snapshot ->
                mutation(game)
                result = adapter.requestStart(snapshot)
            }
            adapter.observe(game.snapshot())
            assertEquals(RoomStartResult.STALE, result)
            assertEquals(0, game.startCalls)
        }
    }

    @Test
    fun `wrong thread and revoked lease cannot start or receive observations`() {
        val game = game()
        var active = true
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { active }
        var observations = 0
        val results = mutableListOf<RoomStartResult>()
        adapter.subscribe { snapshot ->
            observations++
            val result = AtomicReference<RoomStartResult>()
            Thread { result.set(adapter.requestStart(snapshot)) }.apply { start(); join() }
            results += result.get()
            active = false
            results += adapter.requestStart(snapshot)
        }
        adapter.observe(game.snapshot())
        adapter.observe(game.snapshot())
        assertEquals(1, observations)
        assertEquals(listOf(RoomStartResult.STALE, RoomStartResult.STALE), results)
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `closed subscriptions and closed services stop callbacks`() {
        val game = game()
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        var callbacks = 0
        val registration = adapter.subscribe { callbacks++ }
        assertThrows(IllegalStateException::class.java) { adapter.subscribe { } }
        registration.close()
        adapter.observe(game.snapshot())
        adapter.subscribe { callbacks++ }
        adapter.close()
        adapter.observe(game.snapshot())
        assertEquals(0, callbacks)
        assertThrows(IllegalStateException::class.java) { adapter.subscribe { } }
    }

    @Test
    fun `in match callbacks cannot start and old generation observations are skipped`() {
        val game = game()
        val stale = game.snapshot()
        game.generation = tserver.game.MatchGeneration(2)
        game.phase = EnginePhase.IN_MATCH
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        var callbacks = 0
        var result: RoomStartResult? = null
        adapter.subscribe {
            callbacks++
            result = adapter.requestStart(it)
        }
        adapter.observe(stale)
        assertEquals(0, callbacks)
        adapter.observe(game.snapshot())
        assertEquals(1, callbacks)
        assertEquals(RoomStartResult.WRONG_PHASE, result)
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `closing old registration twice cannot revoke a reused listener`() {
        val game = game()
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        var callbacks = 0
        val listener = RoomAutomationListener { callbacks++ }
        val old = adapter.subscribe(listener)
        old.close()
        adapter.subscribe(listener)
        old.close()
        adapter.observe(game.snapshot())
        assertEquals(1, callbacks)
    }

    @Test
    fun `closing subscription within callback revokes its start capability`() {
        val game = game()
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        var registration: Registration? = null
        var result: RoomStartResult? = null
        registration = adapter.subscribe {
            registration!!.close()
            result = adapter.requestStart(it)
        }
        adapter.observe(game.snapshot())
        assertEquals(RoomStartResult.STALE, result)
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `in match callback may request return and repeated requests are idempotent`() {
        val game = game().apply {
            phase = EnginePhase.IN_MATCH
            deferReturn = true
        }
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        val results = mutableListOf<RoomReturnResult>()
        adapter.subscribe { snapshot ->
            results += adapter.requestReturnToLobby(snapshot.copy(), 3)
            results += adapter.requestReturnToLobby(snapshot, 7)
            results += adapter.requestReturnToLobby(snapshot, 7)
            results += adapter.requestReturnToLobby(snapshot, 8)
        }
        adapter.observe(game.snapshot())
        assertEquals(
            listOf(
                RoomReturnResult.STALE,
                RoomReturnResult.ACCEPTED,
                RoomReturnResult.ACCEPTED,
                RoomReturnResult.WRONG_PHASE,
            ),
            results,
        )
        assertEquals(7, game.lastReturnDelay)
        assertEquals(1, game.returnCalls)
    }

    @Test
    fun `return needs the current callback and in match phase`() {
        val lobby = game()
        val adapter = PluginRoomAutomationAdapter(GameSession(lobby.ports())) { true }
        var retained: AutomationSnapshot? = null
        var lobbyResult: RoomReturnResult? = null
        adapter.subscribe { snapshot ->
            retained = snapshot
            lobbyResult = adapter.requestReturnToLobby(snapshot)
        }
        adapter.observe(lobby.snapshot())
        assertEquals(RoomReturnResult.WRONG_PHASE, lobbyResult)
        assertEquals(RoomReturnResult.STALE, adapter.requestReturnToLobby(retained!!))
        assertNull(lobby.lastReturnDelay)
    }

    @Test
    fun `return rejects wrong thread and revoked lease`() {
        val game = game().apply { phase = EnginePhase.IN_MATCH }
        var active = true
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { active }
        val results = mutableListOf<RoomReturnResult>()
        adapter.subscribe { snapshot ->
            val fromThread = AtomicReference<RoomReturnResult>()
            Thread { fromThread.set(adapter.requestReturnToLobby(snapshot, 1)) }.apply { start(); join() }
            results += fromThread.get()
            active = false
            results += adapter.requestReturnToLobby(snapshot, 1)
        }
        adapter.observe(game.snapshot())
        assertEquals(listOf(RoomReturnResult.STALE, RoomReturnResult.STALE), results)
        assertNull(game.lastReturnDelay)
    }

    @Test
    fun `known match keeps fresh callbacks and return capability while messages are unavailable`() {
        for (throws in listOf(false, true)) {
            val game = game().apply { phase = EnginePhase.IN_MATCH; deferReturn = true }
            var unavailable = false
            val room = object : tserver.game.RoomControl by game {
                override fun lobbyOperationSupport() = setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                    tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: tserver.game.LobbyRequest, expected: tserver.game.LobbyWritePrecondition): tserver.game.OperationResult {
                    val raw = game.snapshot()
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return tserver.game.OperationResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
                override fun messageSnapshot(): tserver.game.MessageRoomSnapshot? {
                    if (!unavailable) return game.messageSnapshot()
                    if (throws) error("message sample failed")
                    return null
                }
            }
            val adapter = PluginRoomAutomationAdapter(selected(GameSession(game.ports().copy(room = room)))) { true }
            val samples = mutableListOf<AutomationSnapshot>()
            var result: RoomReturnResult? = null
            adapter.subscribe {
                samples += it
                if (unavailable) result = adapter.requestReturnToLobby(it, 2)
            }
            adapter.observe(game.snapshot())
            unavailable = true
            game.players = game.players.map { it.copy(connected = false) }
            repeat(3) { assertDoesNotThrow { adapter.observe(game.snapshot()) } }
            assertEquals(4, samples.size)
            assertEquals(samples.first().scope, samples.last().scope)
            assertFalse(samples.last().players.single().connected, "must not reuse the cached roster")
            assertEquals(RoomReturnResult.ACCEPTED, result)
            assertEquals(1, game.returnCalls)
            assertEquals(RoomReturnResult.STALE, adapter.requestReturnToLobby(samples.last()))
        }
    }

    @Test
    fun `missing messages cannot grant a first scope or reuse a lobby or different match scope`() {
        val game = game()
        var unavailable = true
        val room = object : tserver.game.RoomControl by game {
                override fun lobbyOperationSupport() = setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                    tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: tserver.game.LobbyRequest, expected: tserver.game.LobbyWritePrecondition): tserver.game.OperationResult {
                    val raw = game.snapshot()
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return tserver.game.OperationResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
            override fun messageSnapshot() = if (unavailable) null else game.messageSnapshot()
        }
        val adapter = PluginRoomAutomationAdapter(selected(GameSession(game.ports().copy(room = room)))) { true }
        var callbacks = 0
        adapter.subscribe { callbacks++ }
        adapter.observe(game.snapshot())
        assertEquals(0, callbacks)
        unavailable = false
        adapter.observe(game.snapshot())
        assertEquals(1, callbacks)
        unavailable = true
        game.phase = EnginePhase.IN_MATCH
        adapter.observe(game.snapshot())
        assertEquals(1, callbacks, "lobby identity must not authorize an unseen match")
        unavailable = false
        adapter.observe(game.snapshot())
        assertEquals(2, callbacks)
        unavailable = true
        game.generation = tserver.game.MatchGeneration(2)
        adapter.observe(game.snapshot())
        assertEquals(2, callbacks)
        unavailable = false
        adapter.observe(game.snapshot())
        assertEquals(3, callbacks)
        unavailable = true
        adapter.observe(game.snapshot())
        assertEquals(4, callbacks)
        adapter.close()
        adapter.observe(game.snapshot())
        assertEquals(4, callbacks)
    }

    @Test
    fun `inconsistent message context revokes fallback until a fresh scope is established`() {
        val game = game().apply { phase = EnginePhase.IN_MATCH }
        var mode = 0
        val room = object : tserver.game.RoomControl by game {
                override fun lobbyOperationSupport() = setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                    tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: tserver.game.LobbyRequest, expected: tserver.game.LobbyWritePrecondition): tserver.game.OperationResult {
                    val raw = game.snapshot()
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return tserver.game.OperationResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
            override fun messageSnapshot() = when (mode) {
                1 -> game.messageSnapshot()!!.copy(generation = tserver.game.MatchGeneration(99))
                2 -> null
                else -> game.messageSnapshot()
            }
        }
        val adapter = PluginRoomAutomationAdapter(selected(GameSession(game.ports().copy(room = room)))) { true }
        var callbacks = 0
        adapter.subscribe { callbacks++ }
        adapter.observe(game.snapshot())
        mode = 1
        adapter.observe(game.snapshot())
        mode = 2
        adapter.observe(game.snapshot())
        assertEquals(1, callbacks)
        mode = 0
        adapter.observe(game.snapshot())
        mode = 2
        adapter.observe(game.snapshot())
        assertEquals(3, callbacks)
    }

    @Test
    fun `missing lobby messages never allow automatic start from cached scope`() {
        val game = game()
        var unavailable = false
        val room = object : tserver.game.RoomControl by game {
                override fun lobbyOperationSupport() = setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                    tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: tserver.game.LobbyRequest, expected: tserver.game.LobbyWritePrecondition): tserver.game.OperationResult {
                    val raw = game.snapshot()
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return tserver.game.OperationResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
            override fun messageSnapshot() = if (unavailable) null else game.messageSnapshot()
        }
        val adapter = PluginRoomAutomationAdapter(selected(GameSession(game.ports().copy(room = room)))) { true }
        var result: RoomStartResult? = null
        var callbacks = 0
        adapter.subscribe {
            callbacks++
            unavailable = true
            result = adapter.requestStart(it)
        }
        adapter.observe(game.snapshot())
        adapter.observe(game.snapshot())
        assertEquals(1, callbacks)
        assertEquals(RoomStartResult.STALE, result)
        assertEquals(0, game.startCalls)
    }

    @Test
    fun `server automation return is not blocked by controller return config`() {
        val game = game().apply { phase = EnginePhase.IN_MATCH }
        val session = GameSession(game.ports(), allowControllerReturn = false)
        val adapter = PluginRoomAutomationAdapter(session) { true }
        var result: RoomReturnResult? = null
        adapter.subscribe { result = adapter.requestReturnToLobby(it, 1) }
        adapter.observe(game.snapshot())
        assertEquals(RoomReturnResult.ACCEPTED, result)
        assertEquals(1, game.lastReturnDelay)
    }

    @Test
    fun `lobby automation uses the current callback and real roster snapshot`() {
        val game = game()
        val results = mutableListOf<LobbyAutomationResult>()
        var actions = mutableListOf<tserver.game.LobbyAction>()
        val room = object : tserver.game.RoomControl by game {
                override fun lobbyOperationSupport() = setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                    tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: tserver.game.LobbyRequest, expected: tserver.game.LobbyWritePrecondition): tserver.game.OperationResult {
                    val raw = game.snapshot()
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return tserver.game.OperationResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
            override fun applyLobbyAction(request: tserver.game.LobbyRequest): tserver.game.OperationResult {
                actions += request.action
                game.players = when (val action = request.action) {
                    is tserver.game.LobbyAction.SetTeam -> game.players.map { player ->
                        if (player.id == action.player) player.copy(team = action.team) else player
                    }
                    is tserver.game.LobbyAction.MovePlayer -> game.players.map { player ->
                        if (player.id == action.player) player.copy(
                            slot = (action.position as? tserver.game.LobbyPosition.Slot)?.index ?: player.slot,
                            team = action.team ?: player.team,
                        ) else player
                    }
                    else -> game.players
                }
                return tserver.game.OperationResult.Accepted
            }
        }
        val actual = PluginRoomAutomationAdapter(selected(GameSession(game.ports().copy(room = room)))) { true }
        actual.subscribe { snapshot ->
            results += actual.lobbyAutomation.setTeam(snapshot, "one", 2, expectedSlot = 0)
            results += actual.lobbyAutomation.movePlayer(snapshot, "one", slot = 0, team = 3, expectedSlot = 0)
        }
        actual.observe(game.snapshot())
        assertEquals(listOf(LobbyAutomationResult.ACCEPTED, LobbyAutomationResult.ACCEPTED), results)
        assertEquals(
            listOf(
                tserver.game.LobbyAction.SetTeam(PlayerId("one"), tserver.game.LobbyTeam.Fixed(2), 0, expectedJoinSequence = 1),
                tserver.game.LobbyAction.MovePlayer(
                    PlayerId("one"), tserver.game.LobbyPosition.Slot(0),
                    tserver.game.LobbyTeam.Fixed(3), 0, allowSwap = false, expectedJoinSequence = 1,
                ),
            ),
            actions,
        )
        val retained = results.size
        actual.observe(game.snapshot())
        assertTrue(retained == 2, "callbacks are not replayed by the adapter")
    }

    @Test
    fun `move without team retains current team and supports spectator default position`() {
        val game = game().apply {
            players = players.map { it.copy(team = tserver.game.LobbyTeam.Fixed(2)) }
        }
        val actions = mutableListOf<tserver.game.LobbyAction>()
        val room = object : tserver.game.RoomControl by game {
                override fun lobbyOperationSupport() = setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                    tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: tserver.game.LobbyRequest, expected: tserver.game.LobbyWritePrecondition): tserver.game.OperationResult {
                    val raw = game.snapshot()
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return tserver.game.OperationResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
            override fun applyLobbyAction(request: tserver.game.LobbyRequest): tserver.game.OperationResult {
                actions += request.action
                game.players = when (val action = request.action) {
                    is tserver.game.LobbyAction.MovePlayer -> game.players.map { player ->
                        if (player.id == action.player) player.copy(
                            slot = (action.position as? tserver.game.LobbyPosition.Slot)?.index ?: player.slot,
                            team = action.team ?: player.team,
                        ) else player
                    }
                    else -> game.players
                }
                return tserver.game.OperationResult.Accepted
            }
        }
        val adapter = PluginRoomAutomationAdapter(selected(GameSession(game.ports().copy(room = room)))) { true }
        val results = mutableListOf<LobbyAutomationResult>()
        adapter.subscribe { snapshot ->
            results += adapter.lobbyAutomation.movePlayer(snapshot, "one", slot = 0)
            results += adapter.lobbyAutomation.movePlayer(snapshot, "one")
        }
        adapter.observe(game.snapshot())
        assertEquals(listOf(LobbyAutomationResult.ACCEPTED, LobbyAutomationResult.ACCEPTED), results)
        assertEquals(
            listOf(
                tserver.game.LobbyAction.MovePlayer(
                    PlayerId("one"), tserver.game.LobbyPosition.Slot(0), null, 0, allowSwap = false, expectedJoinSequence = 1,
                ),
                tserver.game.LobbyAction.MovePlayer(
                    PlayerId("one"), tserver.game.LobbyPosition.Spectator, null, 0, allowSwap = false, expectedJoinSequence = 1,
                ),
            ),
            actions,
        )
        assertEquals(tserver.game.LobbyTeam.Fixed(2), game.players.single().team)
    }

    @Test
    fun `lobby automation rejects stale cross generation cross room and disconnected facts`() {
        val game = game()
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        var retained: AutomationSnapshot? = null
        val results = mutableListOf<LobbyAutomationResult>()
        adapter.subscribe {
            retained = it
            results += adapter.lobbyAutomation.setTeam(it, "missing", 1)
            results += adapter.lobbyAutomation.setTeam(it, "one", 1, expectedSlot = 9)
        }
        adapter.observe(game.snapshot())
        assertEquals(
            listOf(LobbyAutomationResult.INVALID_ARGUMENT, LobbyAutomationResult.CONFLICT),
            results,
        )
        assertEquals(LobbyAutomationResult.STALE, adapter.lobbyAutomation.setTeam(retained!!, "one", 1))

        val other = game()
        val otherAdapter = PluginRoomAutomationAdapter(GameSession(other.ports())) { true }
        val foreignScope = AutomationSnapshot(
            MessageScope("other", "other-instance", other.generation.value, RoomPhase.LOBBY),
            listOf(AutomationPlayer("one", 0, true, true, false, false)),
        )
        var crossRoom: LobbyAutomationResult? = null
        otherAdapter.subscribe { crossRoom = otherAdapter.lobbyAutomation.setTeam(foreignScope, "one", 1) }
        otherAdapter.observe(other.snapshot())
        assertEquals(LobbyAutomationResult.STALE, crossRoom)

        val disconnected = game()
        disconnected.players = disconnected.players.map { it.copy(connected = false) }
        val disconnectedAdapter = PluginRoomAutomationAdapter(GameSession(disconnected.ports())) { true }
        var disconnectedResult: LobbyAutomationResult? = null
        disconnectedAdapter.subscribe {
            disconnectedResult = disconnectedAdapter.lobbyAutomation.setTeam(it, "one", 1)
        }
        disconnectedAdapter.observe(disconnected.snapshot())
        assertEquals(LobbyAutomationResult.CONFLICT, disconnectedResult)
    }

    @Test
    fun `lobby automation rejects wrong phase thread and revoked lease before mutation`() {
        val game = game().apply { phase = EnginePhase.IN_MATCH }
        var active = true
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { active }
        val results = mutableListOf<LobbyAutomationResult>()
        adapter.subscribe { snapshot ->
            results += adapter.lobbyAutomation.updateSettings(snapshot, teamsLocked = true)
            val fromThread = AtomicReference<LobbyAutomationResult>()
            Thread {
                fromThread.set(adapter.lobbyAutomation.updateSettings(snapshot, teamsLocked = true))
            }.apply { start(); join() }
            results += fromThread.get()
            active = false
            results += adapter.lobbyAutomation.updateSettings(snapshot, teamsLocked = true)
        }
        adapter.observe(game.snapshot())
        assertEquals(
            listOf(
                LobbyAutomationResult.WRONG_PHASE,
                LobbyAutomationResult.STALE,
                LobbyAutomationResult.STALE,
            ),
            results,
        )
    }

    @Test
    fun `map selection rejects non-lobby phase wrong thread and revoked lease`() {
        val game = game().apply { phase = EnginePhase.IN_MATCH }
        var active = true
        val adapter = PluginRoomAutomationAdapter(selected(GameSession(game.ports()))) { active }
        val map = LobbyMapSelection(LobbyMapType.CUSTOM, "map.tmx")
        val results = mutableListOf<LobbyAutomationResult>()
        adapter.subscribe { snapshot ->
            results += adapter.lobbyAutomation.setMap(snapshot, map)
            val threaded = AtomicReference<LobbyAutomationResult>()
            Thread { threaded.set(adapter.lobbyAutomation.setMap(snapshot, map)) }.apply { start(); join() }
            results += threaded.get()
            active = false
            results += adapter.lobbyAutomation.setMap(snapshot, map)
        }
        adapter.observe(game.snapshot())
        assertEquals(listOf(LobbyAutomationResult.WRONG_PHASE, LobbyAutomationResult.STALE, LobbyAutomationResult.STALE), results)
        assertTrue(adapter.drainExecutions().results.isEmpty())
    }

    @Test
    fun `lobby automation maps engine outcomes and validates settings arguments`() {
        for ((reason, expected) in listOf(
            tserver.game.RejectReason.NOT_AUTHORIZED to LobbyAutomationResult.NOT_ALLOWED,
            tserver.game.RejectReason.INVALID_ARGUMENT to LobbyAutomationResult.INVALID_ARGUMENT,
            tserver.game.RejectReason.UNSUPPORTED to LobbyAutomationResult.UNAVAILABLE,
            tserver.game.RejectReason.LOAD_FAILED to LobbyAutomationResult.FAILED,
        )) {
            val game = game()
            val room = object : tserver.game.RoomControl by game {
                override fun lobbyOperationSupport() = setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                    tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: tserver.game.LobbyRequest, expected: tserver.game.LobbyWritePrecondition): tserver.game.OperationResult {
                    val raw = game.snapshot()
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return tserver.game.OperationResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
                override fun applyLobbyAction(request: tserver.game.LobbyRequest) =
                    tserver.game.OperationResult.Rejected(reason)
            }
            val adapter = PluginRoomAutomationAdapter(selected(GameSession(game.ports().copy(room = room)))) { true }
            var result: LobbyAutomationResult? = null
            var emptySettings: LobbyAutomationResult? = null
            adapter.subscribe {
                result = adapter.lobbyAutomation.setTeam(it, "one", 1)
                emptySettings = adapter.lobbyAutomation.updateSettings(it)
            }
            adapter.observe(game.snapshot())
            assertEquals(LobbyAutomationResult.ACCEPTED, result)
            assertEquals(LobbyAutomationResult.INVALID_ARGUMENT, emptySettings)
            val receipt = adapter.drainExecutions().results.single()
            assertEquals(reason.name, receipt.code)
            assertEquals(AutomationExecutionState.REJECTED, receipt.state)
        }
    }

    @Test
    fun `queued start receipts preserve rejection detail without claiming execution success`() {
        val cases = listOf(
            tserver.game.OperationFailureCode.HANDSHAKES_PENDING to RoomStartResult.FAILED,
            tserver.game.OperationFailureCode.MAP_NOT_SELECTED to RoomStartResult.FAILED,
            tserver.game.OperationFailureCode.MAP_SOURCE_UNAVAILABLE to RoomStartResult.FAILED,
            tserver.game.OperationFailureCode.ALREADY_STARTING to RoomStartResult.FAILED,
            tserver.game.OperationFailureCode.POLICY_DENIED to RoomStartResult.FAILED,
            tserver.game.OperationFailureCode.WRONG_PHASE to RoomStartResult.WRONG_PHASE,
        )
        for ((code, expected) in cases) {
            val game = game().apply {
                startResult = tserver.game.OperationResult.Rejected(
                    tserver.game.RejectReason.INVALID_STATE,
                    tserver.game.OperationRejectionDetail(code, "test"),
                )
            }
            val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
            var result: RoomStartResult? = null
            adapter.subscribe { result = adapter.requestStart(it) }
            adapter.observe(game.snapshot())
            assertEquals(RoomStartResult.ACCEPTED, result, code.name)
            val receipt = adapter.drainExecutions().results.single()
            assertEquals(code.name, receipt.code)
            assertEquals(AutomationExecutionState.UNKNOWN, receipt.state)
            assertEquals(1, game.startCalls)
        }

        val detailFree = game().apply {
            startResult = tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
        }
        val adapter = PluginRoomAutomationAdapter(GameSession(detailFree.ports())) { true }
        var result: RoomStartResult? = null
        adapter.subscribe { result = adapter.requestStart(it) }
        adapter.observe(detailFree.snapshot())
        assertEquals(RoomStartResult.ACCEPTED, result)
        assertEquals(AutomationExecutionState.UNKNOWN, adapter.drainExecutions().results.single().state)
    }

    @Test
    fun `queued lobby receipts retain detailed rejection without guessing unsubmitted effects`() {
        val cases = listOf(
            null to LobbyAutomationResult.CONFLICT,
            tserver.game.OperationFailureCode.HANDSHAKES_PENDING to LobbyAutomationResult.FAILED,
            tserver.game.OperationFailureCode.MAP_CAPACITY_MISMATCH to LobbyAutomationResult.FAILED,
            tserver.game.OperationFailureCode.STALE_FACTS to LobbyAutomationResult.STALE,
            tserver.game.OperationFailureCode.WRONG_PHASE to LobbyAutomationResult.WRONG_PHASE,
        )
        for ((code, expected) in cases) {
            val game = game()
            val room = object : tserver.game.RoomControl by game {
                override fun lobbyOperationSupport() = setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                    tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: tserver.game.LobbyRequest, expected: tserver.game.LobbyWritePrecondition): tserver.game.OperationResult {
                    val raw = game.snapshot()
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return tserver.game.OperationResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
                override fun applyLobbyAction(request: tserver.game.LobbyRequest) =
                    tserver.game.OperationResult.Rejected(
                        tserver.game.RejectReason.INVALID_STATE,
                        code?.let { tserver.game.OperationRejectionDetail(it, "test") },
                    )
            }
            val adapter = PluginRoomAutomationAdapter(selected(GameSession(game.ports().copy(room = room)))) { true }
            var result: LobbyAutomationResult? = null
            adapter.subscribe { result = adapter.lobbyAutomation.setTeam(it, "one", 1) }
            adapter.observe(game.snapshot())
            assertEquals(LobbyAutomationResult.ACCEPTED, result, code?.name ?: "no detail")
            val receipt = adapter.drainExecutions().results.single()
            assertEquals(code?.name ?: "INVALID_STATE", receipt.code)
            assertEquals(AutomationExecutionState.UNKNOWN, receipt.state)
        }
    }
}
