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
    @Test
    fun `lifecycle mode registration follows the plugin automation lease`() {
        val registry = tserver.runtime.application.RoomLifecycleModeRegistry()
        val adapter = PluginRoomAutomationAdapter("example", GameSession(FakeGame().ports()), registry) { true }
        val registration = adapter.registerLifecycleMode(tserver.api.RoomLifecycleModeDefinition(
            name = "decide",
            description = "测试模式",
            handler = tserver.api.RoomLifecycleModeHandler { tserver.api.RoomLifecycleAction.CLOSE_ROOM },
        ))
        assertEquals(
            tserver.runtime.application.RoomLifecycleModeResolution.Action(
                tserver.api.RoomLifecycleAction.CLOSE_ROOM,
            ),
            registry.resolve("example:decide", tserver.api.RoomLifecycleModeContext(
                tserver.api.RoomLifecycleTrigger.MATCH_RESULT, 1, emptyList(),
            )),
        )

        adapter.close()
        assertEquals(
            tserver.runtime.application.RoomLifecycleModeResolution.Unavailable("模式未注册或所属插件已停用"),
            registry.resolve("example:decide", tserver.api.RoomLifecycleModeContext(
                tserver.api.RoomLifecycleTrigger.MATCH_RESULT, 1, emptyList(),
            )),
        )
        registration.close()
    }

    @Test
    fun `closed lifecycle registrations are released and old handles cannot revoke replacements`() {
        val registry = tserver.runtime.application.RoomLifecycleModeRegistry()
        val adapter = PluginRoomAutomationAdapter("example", GameSession(FakeGame().ports()), registry) { true }
        val registrationsField = adapter.javaClass.getDeclaredField("lifecycleModeRegistrations").apply { isAccessible = true }
        fun trackedCount() = (registrationsField.get(adapter) as Collection<*>).size
        val mode = RoomLifecycleModeDefinition("decide", "测试模式", RoomLifecycleModeHandler { RoomLifecycleAction.CLOSE_ROOM })
        val context = RoomLifecycleModeContext(RoomLifecycleTrigger.MATCH_RESULT, 1, emptyList())

        repeat(100) {
            val registration = adapter.registerLifecycleMode(mode)
            val thread = Thread { registration.close() }
            thread.start()
            thread.join()
            assertEquals(0, trackedCount())
        }
        val old = adapter.registerLifecycleMode(mode)
        old.close()
        val replacement = adapter.registerLifecycleMode(mode)
        old.close()
        assertEquals(1, trackedCount())
        assertEquals(tserver.runtime.application.RoomLifecycleModeResolution.Action(RoomLifecycleAction.CLOSE_ROOM),
            registry.resolve("example:decide", context))
        adapter.close()
        assertEquals(0, trackedCount())
        assertTrue(registry.resolve("example:decide", context) is tserver.runtime.application.RoomLifecycleModeResolution.Unavailable)
        replacement.close()
    }

    @Test
    fun `adapter close and registration close may race`() {
        val registry = tserver.runtime.application.RoomLifecycleModeRegistry()
        val adapter = PluginRoomAutomationAdapter("example", GameSession(FakeGame().ports()), registry) { true }
        val mode = RoomLifecycleModeDefinition("decide", "测试模式", RoomLifecycleModeHandler { RoomLifecycleAction.CLOSE_ROOM })
        val registration = adapter.registerLifecycleMode(mode)
        val start = java.util.concurrent.CountDownLatch(1)
        val error = AtomicReference<Throwable>()
        val thread = Thread {
            try {
                start.await()
                registration.close()
            } catch (failure: Throwable) {
                error.set(failure)
            }
        }
        thread.start()
        start.countDown()
        adapter.close()
        thread.join()
        assertNull(error.get())
        val context = RoomLifecycleModeContext(RoomLifecycleTrigger.MATCH_RESULT, 1, emptyList())
        assertTrue(registry.resolve("example:decide", context) is tserver.runtime.application.RoomLifecycleModeResolution.Unavailable)
    }

    @Test
    fun `return deferral is scoped to live callback and clears on next successful callback or revocation`() {
        val game = game().apply { phase = EnginePhase.IN_MATCH }
        var active = true
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { active }
        var defer = true
        var retained: AutomationSnapshot? = null
        val registration = adapter.subscribe { snapshot ->
            retained = snapshot
            assertFalse(adapter.deferAutomaticReturn(snapshot.copy()))
            val foreignThread = AtomicReference<Boolean>()
            Thread { foreignThread.set(adapter.deferAutomaticReturn(snapshot)) }.apply { start(); join() }
            assertFalse(foreignThread.get())
            if (defer) assertTrue(adapter.deferAutomaticReturn(snapshot))
        }
        adapter.observe(game.snapshot())
        assertTrue(adapter.isAutomaticReturnDeferred(game.snapshot()))
        assertFalse(adapter.deferAutomaticReturn(retained!!))
        defer = false
        adapter.observe(game.snapshot())
        assertFalse(adapter.isAutomaticReturnDeferred(game.snapshot()))
        defer = true
        adapter.observe(game.snapshot())
        game.generation = tserver.game.MatchGeneration(2)
        assertFalse(adapter.isAutomaticReturnDeferred(game.snapshot()))
        adapter.observe(game.snapshot())
        active = false
        assertFalse(adapter.isAutomaticReturnDeferred(game.snapshot()))
        active = true
        registration.close()
        assertFalse(adapter.isAutomaticReturnDeferred(game.snapshot()))
    }

    @Test
    fun `failed observation retains settlement deferral instead of silently returning`() {
        val game = game().apply { phase = EnginePhase.IN_MATCH }
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports())) { true }
        var fail = false
        adapter.subscribe {
            if (fail) error("settlement unavailable")
            assertTrue(adapter.deferAutomaticReturn(it))
        }
        adapter.observe(game.snapshot())
        fail = true
        adapter.observe(game.snapshot())
        assertTrue(adapter.isAutomaticReturnDeferred(game.snapshot()))
        adapter.close()
        assertFalse(adapter.isAutomaticReturnDeferred(game.snapshot()))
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
        val game = game()
        var pending = 2
        val session = GameSession(game.ports(), syncPendingProvider = { pending })
        val adapter = PluginRoomAutomationAdapter(session) { true }
        val counts = mutableListOf<Int>()
        val results = mutableListOf<RoomStartResult>()
        adapter.subscribe { snapshot ->
            counts += snapshot.syncPending
            assertEquals(1, snapshot.players.size, "同步占位不能伪造成已连接玩家")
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
        assertEquals(RoomStartResult.WRONG_PHASE, result)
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
                override fun messageSnapshot(): tserver.game.MessageRoomSnapshot? {
                    if (!unavailable) return game.messageSnapshot()
                    if (throws) error("message sample failed")
                    return null
                }
            }
            val adapter = PluginRoomAutomationAdapter(GameSession(game.ports().copy(room = room))) { true }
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
            override fun messageSnapshot() = if (unavailable) null else game.messageSnapshot()
        }
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports().copy(room = room))) { true }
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
            override fun messageSnapshot() = when (mode) {
                1 -> game.messageSnapshot()!!.copy(generation = tserver.game.MatchGeneration(99))
                2 -> null
                else -> game.messageSnapshot()
            }
        }
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports().copy(room = room))) { true }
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
            override fun messageSnapshot() = if (unavailable) null else game.messageSnapshot()
        }
        val adapter = PluginRoomAutomationAdapter(GameSession(game.ports().copy(room = room))) { true }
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
}
