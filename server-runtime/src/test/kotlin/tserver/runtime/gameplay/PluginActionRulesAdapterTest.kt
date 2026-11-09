package tserver.runtime.gameplay

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.gameplay.*
import tserver.game.EnginePhase
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class PluginActionRulesAdapterTest {
    private fun game() = FakeGame().apply { phase = EnginePhase.LOBBY }
    private fun result(game: FakeGame): tserver.game.UnitActionRulesResult {
        val context = tserver.game.GameplayContext(tserver.game.SessionId("fake"), game.generation, game.epoch)
        val rules = tserver.game.UnitActionRuleTable.compile(setOf("pad/action:deploy"), setOf("pad/action:deploy"))
        return tserver.game.UnitActionRulesResult.Available(tserver.game.UnitActionRulesSnapshot(context,
            rules.revision, rules.rules, 2, 1))
    }

    @Test fun lobbyAndMatchQueriesReturnDetachedReadOnlyConfiguration() {
        val game = game()
        game.actionRulesRead = { result(game) }
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        val snapshot = (adapter.readActionRules() as UnitActionRulesResult.Available).snapshot
        assertEquals(1L, snapshot.revision)
        assertEquals(2L, snapshot.deniedClientCommands)
        assertEquals(1L, snapshot.failedClientChecks)
        assertEquals(UnitActionClientScope.UNIT_TYPE, snapshot.rules.single().clientScope)
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.rules as MutableList).clear() }
        assertFalse(snapshot.javaClass.name.startsWith("tserver.game."))
        game.phase = EnginePhase.IN_MATCH
        assertInstanceOf(UnitActionRulesResult.Available::class.java, adapter.readActionRules())
    }

    @Test fun inactiveLeaseWrongThreadAndUnavailableRoomNeverExposeRules() {
        val game = game()
        var reads = 0
        game.actionRulesRead = { reads++; result(game) }
        var active = false
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { active })
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.OWNER_CLOSED), adapter.readActionRules())
        active = true
        var threaded: UnitActionRulesResult? = null
        Thread { threaded = adapter.readActionRules() }.apply { start(); join() }
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.WRONG_THREAD), threaded)
        game.phase = EnginePhase.DESTROYED
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.NOT_READY), adapter.readActionRules())
        assertEquals(0, reads)
    }

    @Test fun staleContextAndBackendFailuresRemainExplicitAndDoNotBecomeAnEmptyTable() {
        val game = game()
        game.actionRulesRead = { val old = result(game); game.epoch = tserver.game.SimulationEpoch(2); old }
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.STALE_CONTEXT), adapter.readActionRules())
        game.actionRulesRead = { error("backend unavailable") }
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.ENGINE_FAILURE), adapter.readActionRules())
        game.actionRulesRead = { tserver.game.UnitActionRulesResult.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED) }
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.UNSUPPORTED), adapter.readActionRules())
    }

    @Test fun ruleReadsUseTheExistingPluginQueryBudget() {
        val game = game()
        var reads = 0
        game.actionRulesRead = { reads++; result(game) }
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true },
            queryLimiter = UnitQueryRateLimiter(1, { 0L }))
        assertInstanceOf(UnitActionRulesResult.Available::class.java, adapter.readActionRules())
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.RATE_LIMITED), adapter.readActionRules())
        assertEquals(1, reads)
    }
}
