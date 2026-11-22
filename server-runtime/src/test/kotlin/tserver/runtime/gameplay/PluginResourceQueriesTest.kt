package tserver.runtime.gameplay

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.gameplay.*
import tserver.game.EnginePhase
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import java.util.concurrent.atomic.AtomicReference

class PluginResourceQueriesTest {
    private fun game() = FakeGame().apply { phase = EnginePhase.IN_MATCH }
    private fun context(game: FakeGame) = tserver.game.GameplayContext(tserver.game.SessionId("fake"), game.generation, game.epoch)
    private fun apiContext(game: FakeGame) = GameplayContext("fake", game.generation.value, game.epoch.value)
    private fun player(game: FakeGame, query: tserver.game.PlayerResourceQuery) = tserver.game.PlayerResourceResult.Available(
        tserver.game.PlayerResourceSnapshot(context(game), 42, query.ownerSlot, 7,
            query.resourceKeys.associateWith { tserver.game.ResourceAmount(2.5, tserver.game.ResourceScope.PLAYER) }))
    private fun unit(game: FakeGame, query: tserver.game.UnitResourceQuery) = tserver.game.UnitResourceResult.Available(
        tserver.game.UnitResourceSnapshot(query.target, 42, 1, 7, false,
            query.resourceKeys.associateWith { tserver.game.ResourceAmount(3.0, tserver.game.ResourceScope.UNIT) }))
    private fun unitQuery(game: FakeGame) = UnitResourceQuery(UnitRef(apiContext(game), 10), setOf("l_cargo"))

    @Test fun `player projection preserves keys owner context fractional values and immutable copy`() {
        val game = game()
        val values = linkedMapOf("g_坦克" to tserver.game.ResourceAmount(2.5, tserver.game.ResourceScope.PLAYER))
        val keys = linkedSetOf("g_坦克")
        var forwarded: tserver.game.PlayerResourceQuery? = null
        game.playerResourceRead = { query ->
            forwarded = query
            keys.clear()
            tserver.game.PlayerResourceResult.Available(tserver.game.PlayerResourceSnapshot(context(game), 42, 1, 7, values))
        }
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        val result = adapter.readPlayerResources(PlayerResourceQuery(1, keys, apiContext(game))) as PlayerResourceResult.Available
        assertEquals(setOf("g_坦克"), forwarded!!.resourceKeys)
        assertEquals(apiContext(game), result.snapshot.context); assertEquals(1, result.snapshot.ownerSlot)
        assertEquals(42L, result.snapshot.tick); assertEquals(7, result.snapshot.team)
        values.clear()
        assertEquals(ResourceAmount(2.5, ResourceScope.PLAYER), result.snapshot.resources["g_坦克"])
        assertThrows(UnsupportedOperationException::class.java) { (result.snapshot.resources as MutableMap).clear() }
    }
    @Test fun `unit projection preserves exact reference owner scopes and dead option`() {
        val game = game()
        game.unitResourceRead = { query ->
            assertTrue(query.includeDead)
            tserver.game.UnitResourceResult.Available(tserver.game.UnitResourceSnapshot(query.target, 43, 2, 9, true,
                mapOf("l_cargo" to tserver.game.ResourceAmount(4.0, tserver.game.ResourceScope.UNIT),
                    "credits" to tserver.game.ResourceAmount(0.0, tserver.game.ResourceScope.PLAYER))))
        }
        val query = UnitResourceQuery(UnitRef(apiContext(game), 10), setOf("l_cargo", "credits"), true)
        val result = PluginGameplayAdapter(GameSession(game.ports()), { true }).readUnitResources(query) as UnitResourceResult.Available
        assertEquals(query.target, result.snapshot.target); assertEquals(2, result.snapshot.ownerSlot)
        assertTrue(result.snapshot.dead)
        assertEquals(ResourceAmount(0.0, ResourceScope.PLAYER), result.snapshot.resources["credits"])
        assertThrows(UnsupportedOperationException::class.java) { (result.snapshot.resources as MutableMap).clear() }
    }
    @Test fun `wrong thread and closed lease reject both entry points before engine invocation`() {
        val game = game()
        game.playerResourceRead = { error("must not invoke") }; game.unitResourceRead = { error("must not invoke") }
        var active = true
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { active })
        val player = AtomicReference<PlayerResourceResult>(); val unit = AtomicReference<UnitResourceResult>()
        Thread {
            player.set(adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
            unit.set(adapter.readUnitResources(unitQuery(game)))
        }.apply { start(); join() }
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.WRONG_THREAD), player.get())
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.WRONG_THREAD), unit.get())
        active = false
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.OWNER_CLOSED), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.OWNER_CLOSED), adapter.readUnitResources(unitQuery(game)))
    }
    @Test fun `resource queries share plugin limit with unit reads`() {
        val game = game(); game.playerResourceRead = { player(game, it) }
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true }, queryLimiter = UnitQueryRateLimiter(1) { 0L })
        assertInstanceOf(PlayerResourceResult.Available::class.java, adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertEquals(UnitQueryResult.Rejected(UnitGameplayFailure.RATE_LIMITED), adapter.readUnits())
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.RATE_LIMITED), adapter.readUnitResources(unitQuery(game)))
    }
    @Test fun `resource queries share session limit across plugins and query types`() {
        val game = game(); game.playerResourceRead = { player(game, it) }; game.unitResourceRead = { unit(game, it) }
        val session = GameSession(game.ports(), unitQueriesPerSecond = 1, queryClock = { 0L })
        assertInstanceOf(PlayerResourceResult.Available::class.java, PluginGameplayAdapter(session, { true }).readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.RATE_LIMITED), PluginGameplayAdapter(session, { true }).readUnitResources(unitQuery(game)))
        assertEquals(tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.RATE_LIMITED), session.readUnits())
    }
    @Test fun `invalid and stale requested contexts are rejected before native query`() {
        val game = game(); game.playerResourceRead = { error("must not invoke") }; game.unitResourceRead = { error("must not invoke") }
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.INVALID_ARGUMENT), adapter.readPlayerResources(PlayerResourceQuery(-1, setOf("credits"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.INVALID_ARGUMENT), adapter.readUnitResources(unitQuery(game).copy(resourceKeys = emptySet())))
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.STALE_CONTEXT), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"), apiContext(game).copy(epoch = 10))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.STALE_CONTEXT), adapter.readUnitResources(unitQuery(game).copy(target = UnitRef(apiContext(game).copy(epoch = 10), 10))))
    }
    @Test fun `new epoch player observation accepted only when caller did not pin previous context`() {
        val game = game(); val session = GameSession(game.ports())
        game.playerResourceRead = { query -> game.epoch = tserver.game.SimulationEpoch(game.epoch.value + 1); player(game, query) }
        assertInstanceOf(tserver.game.PlayerResourceResult.Available::class.java, session.readPlayerResources(tserver.game.PlayerResourceQuery(1, setOf("credits"))))
        val pinned = context(game)
        assertEquals(tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.STALE_CONTEXT), session.readPlayerResources(tserver.game.PlayerResourceQuery(1, setOf("credits"), pinned)))
    }
    @Test fun `post sample resync stale unit and lobby transition do not expose observations`() {
        val game = game(); val session = GameSession(game.ports())
        game.unitResourceRead = { query -> game.epoch = tserver.game.SimulationEpoch(1); unit(game, query) }
        assertEquals(tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.STALE_CONTEXT), session.readUnitResources(tserver.game.UnitResourceQuery(tserver.game.UnitRef(context(game), 10), setOf("l_cargo"))))
        game.playerResourceRead = { query -> val result = player(game, query); game.phase = EnginePhase.LOBBY; result }
        assertEquals(tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.NOT_READY), session.readPlayerResources(tserver.game.PlayerResourceQuery(1, setOf("credits"))))
    }
    @Test fun `backend wrong owner missing key wrong unit or nonfinite values are not successful snapshots`() {
        val game = game(); val session = GameSession(game.ports()); val q = tserver.game.PlayerResourceQuery(1, setOf("credits"))
        game.playerResourceRead = { player(game, it).let { value -> value.copy(snapshot = value.snapshot.copy(ownerSlot = 2)) } }
        assertEquals(tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.ENGINE_FAILURE), session.readPlayerResources(q))
        game.playerResourceRead = { player(game, it).let { value -> value.copy(snapshot = value.snapshot.copy(resources = emptyMap())) } }
        assertEquals(tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.ENGINE_FAILURE), session.readPlayerResources(q))
        game.playerResourceRead = { player(game, it).let { value -> value.copy(snapshot = value.snapshot.copy(resources = mapOf("credits" to tserver.game.ResourceAmount(Double.NaN, tserver.game.ResourceScope.PLAYER)))) } }
        assertEquals(tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.INVALID_RESOURCE_VALUE), session.readPlayerResources(q))
        game.unitResourceRead = { unit(game, it).let { value -> value.copy(snapshot = value.snapshot.copy(target = value.snapshot.target.copy(id = 11))) } }
        assertEquals(tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.ENGINE_FAILURE), session.readUnitResources(tserver.game.UnitResourceQuery(tserver.game.UnitRef(context(game), 10), setOf("l_cargo"))))
    }
    @Test fun `backend failures and exceptions propagate without partial or zero results`() {
        val game = game(); val session = GameSession(game.ports(), unitQueriesPerSecond = 1000)
        val adapter = PluginGameplayAdapter(session, { true }, queryLimiter = UnitQueryRateLimiter(1000))
        for (failure in tserver.game.ResourceQueryFailure.entries) {
            game.playerResourceRead = { tserver.game.PlayerResourceResult.Rejected(failure, "g_missing") }
            game.unitResourceRead = { tserver.game.UnitResourceResult.Rejected(failure, "l_missing") }
            assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.valueOf(failure.name), "g_missing"), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
            assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.valueOf(failure.name), "l_missing"), adapter.readUnitResources(unitQuery(game)))
        }
        game.playerResourceRead = { throw java.io.IOException("failed") }; game.unitResourceRead = { throw java.io.IOException("failed") }
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.ENGINE_FAILURE), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.ENGINE_FAILURE), adapter.readUnitResources(unitQuery(game)))
    }
    @Test fun `accepted delayed return blocks live reads while phase remains in match`() {
        val game = game().apply { deferReturn = true }
        game.playerResourceRead = { player(game, it) }
        game.unitResourceRead = { unit(game, it) }
        val session = GameSession(game.ports())
        val adapter = PluginGameplayAdapter(session, { true })
        val saved = (adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))) as PlayerResourceResult.Available).snapshot
        assertInstanceOf(UnitResourceResult.Available::class.java, adapter.readUnitResources(unitQuery(game)))
        assertEquals(tserver.game.OperationResult.Accepted, session.returnToLobby(15))
        assertEquals(1, game.returnCalls)
        assertEquals(15, game.lastReturnDelay)
        assertEquals(EnginePhase.IN_MATCH, session.phase())
        assertEquals(tserver.runtime.SessionEndState.PENDING, session.lifecycleStatus()?.state)
        game.playerResourceRead = { error("must not read through lifecycle barrier") }
        game.unitResourceRead = { error("must not read through lifecycle barrier") }
        game.unitRead = { error("must not read through lifecycle barrier") }
        game.unitCount = { error("must not read through lifecycle barrier") }
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.NOT_READY), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.NOT_READY), adapter.readUnitResources(unitQuery(game)))
        assertEquals(UnitQueryResult.Rejected(UnitGameplayFailure.NOT_READY), adapter.readUnits())
        assertEquals(UnitCountResult.Rejected(UnitGameplayFailure.NOT_READY), adapter.count(UnitCountQuery(setOf("tank"), setOf(1))))
        assertEquals(tserver.game.OperationResult.Accepted, game.completeDeferredReturn())
        session.pollLifecycle()
        assertEquals(tserver.runtime.SessionEndState.COMPLETED, session.lifecycleStatus()?.state)
        assertEquals(ResourceAmount(2.5, ResourceScope.PLAYER), saved.resources["credits"])
        assertEquals(42L, saved.tick)
        assertNotEquals(apiContext(game), saved.context)
    }

    @Test fun `return accepted during resource sample rejects both late observations`() {
        for (playerQuery in listOf(true, false)) {
            val game = game().apply { deferReturn = true }
            val session = GameSession(game.ports())
            val adapter = PluginGameplayAdapter(session, { true })
            if (playerQuery) {
                game.playerResourceRead = { query ->
                    val sampled = player(game, query)
                    assertEquals(tserver.game.OperationResult.Accepted, session.returnToLobby(15))
                    sampled
                }
                assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.NOT_READY), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
            } else {
                game.unitResourceRead = { query ->
                    val sampled = unit(game, query)
                    assertEquals(tserver.game.OperationResult.Accepted, session.returnToLobby(15))
                    sampled
                }
                assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.NOT_READY), adapter.readUnitResources(unitQuery(game)))
            }
            assertEquals(EnginePhase.IN_MATCH, session.phase())
            assertEquals(tserver.runtime.SessionEndState.PENDING, session.lifecycleStatus()?.state)
        }
    }

    @Test fun `known no effect return rejection does not close resource reads`() {
        val game = game()
        game.playerResourceRead = { player(game, it) }
        game.unitResourceRead = { unit(game, it) }
        val host = object : tserver.game.HostLifecycle by game {
            override fun returnToLobby(delaySeconds: Int) = tserver.game.OperationResult.Rejected(tserver.game.RejectReason.UNSUPPORTED)
        }
        val session = GameSession(game.ports().copy(lifecycle = host))
        val adapter = PluginGameplayAdapter(session, { true })
        assertInstanceOf(tserver.game.OperationResult.Rejected::class.java, session.returnToLobby(15))
        assertEquals(true, session.lifecycleStatus()?.retrySafe)
        assertInstanceOf(PlayerResourceResult.Available::class.java, adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertInstanceOf(UnitResourceResult.Available::class.java, adapter.readUnitResources(unitQuery(game)))
    }

    @Test fun `uncertain return rejection keeps resources blocked despite in match phase`() {
        val game = game().apply { rejectReturn = true }
        game.playerResourceRead = { error("must not read after uncertain return") }
        game.unitResourceRead = { error("must not read after uncertain return") }
        val session = GameSession(game.ports())
        val adapter = PluginGameplayAdapter(session, { true })
        assertEquals(tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE), session.returnToLobby(15))
        assertEquals(tserver.runtime.SessionEndState.FAILED, session.lifecycleStatus()?.state)
        assertEquals(true, session.lifecycleStatus()?.uncertain)
        assertEquals(EnginePhase.IN_MATCH, session.phase())
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.NOT_READY), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.NOT_READY), adapter.readUnitResources(unitQuery(game)))
    }

    @Test fun `unsupported and lobby are explicit rejections not empty maps`() {
        val game = game(); val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.UNSUPPORTED), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.UNSUPPORTED), adapter.readUnitResources(unitQuery(game)))
        game.phase = EnginePhase.LOBBY
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.NOT_READY), adapter.readPlayerResources(PlayerResourceQuery(1, setOf("credits"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.NOT_READY), adapter.readUnitResources(unitQuery(game)))
    }
}
