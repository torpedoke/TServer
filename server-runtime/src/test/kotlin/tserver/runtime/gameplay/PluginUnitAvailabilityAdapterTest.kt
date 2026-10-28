package tserver.runtime.gameplay

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.gameplay.*
import tserver.api.io.CallbackTargetResult
import tserver.game.EnginePhase
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.io.IoScope
import tserver.runtime.io.PluginIoRuntime

class PluginUnitAvailabilityAdapterTest {
    @Test
    fun `resync during the query cannot deliver to the old match target`() {
        var now = 0L
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val runtime = PluginIoRuntime(nanoTime = { now })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("fake", game.generation.value, game.epoch.value) }
            val gameplay = PluginGameplayAdapter(GameSession(game.ports(), queryClock = { now }), { true },
                queryLimiter = UnitQueryRateLimiter(10) { now })
            val adapter = PluginUnitAvailabilityAdapter(gameplay, gameplay, owner)
            val target = (owner.targets.currentMatch() as CallbackTargetResult.Captured).target
            val context = GameplayContext("fake", game.generation.value, game.epoch.value)
            var calls = 0
            val waiting = (adapter.whenAvailable(target, UnitAvailabilitySpec(context, UnitQuery(), 0, 1000)) {
                calls++
            } as AvailabilitySubmission.Accepted).ticket
            game.unitRead = {
                game.epoch = tserver.game.SimulationEpoch(game.epoch.value + 1)
                game.availableUnits()
            }
            now = 100_000_000
            runtime.drain()
            assertEquals(0, calls)
            assertEquals(AvailabilityState.CONTEXT_EXPIRED, waiting.state())
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test
    fun `wait observes matching units across cycles without blocking`() {
        var now = 0L
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val runtime = PluginIoRuntime(nanoTime = { now })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("fake", game.generation.value, game.epoch.value) }
            val gameplay = PluginGameplayAdapter(GameSession(game.ports(), queryClock = { now }), { true },
                queryLimiter = UnitQueryRateLimiter(10) { now })
            val adapter = PluginUnitAvailabilityAdapter(gameplay, gameplay, owner)
            val target = (owner.targets.currentMatch() as CallbackTargetResult.Captured).target
            val context = GameplayContext("fake", game.generation.value, game.epoch.value)
            val received = mutableListOf<UnitAvailabilityResult>()
            val waiting = (adapter.whenAvailable(target,
                UnitAvailabilitySpec(context, UnitQuery(typeKey = "helper"), 10, 1000)) { received += it }
                as AvailabilitySubmission.Accepted).ticket
            game.unitRead = { game.availableUnits() }
            now = 100_000_000
            runtime.drain()
            assertTrue(received.isEmpty())
            game.unitRead = {
                val current = tserver.game.GameplayContext(tserver.game.SessionId("fake"), game.generation, game.epoch)
                tserver.game.UnitQueryResult.Available(tserver.game.UnitSnapshot(current, 12, listOf(
                    tserver.game.UnitView(tserver.game.UnitRef(current, 1), "helper", 0, 0,
                        1.0, 1.0, 0.0, 0.0, false, null, null, null, null))))
            }
            now = 200_000_000
            runtime.drain()
            assertTrue(received.single() is UnitAvailabilityResult.Available)
            assertEquals(AvailabilityState.AVAILABLE, waiting.state())
            now = 1_000_000_000
            runtime.drain()
            assertEquals(1, received.size)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test
    fun `timeout is distinct from failed generation and expired match never calls old listener`() {
        var now = 0L
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH; unitRead = { availableUnits() } }
        val runtime = PluginIoRuntime(nanoTime = { now })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("fake", game.generation.value, game.epoch.value) }
            val gameplay = PluginGameplayAdapter(GameSession(game.ports(), queryClock = { now }), { true },
                queryLimiter = UnitQueryRateLimiter(10) { now })
            val adapter = PluginUnitAvailabilityAdapter(gameplay, gameplay, owner)
            val target = (owner.targets.currentMatch() as CallbackTargetResult.Captured).target
            val context = GameplayContext("fake", game.generation.value, game.epoch.value)
            val received = mutableListOf<UnitAvailabilityResult>()
            val timed = (adapter.whenAvailable(target, UnitAvailabilitySpec(context, UnitQuery(), 0, 200)) {
                received += it
            } as AvailabilitySubmission.Accepted).ticket
            now = 200_000_000
            runtime.drain()
            assertEquals(listOf(UnitAvailabilityResult.TimedOut), received)
            assertEquals(AvailabilityState.TIMED_OUT, timed.state())
            val stale = (adapter.whenAvailable(target, UnitAvailabilitySpec(context, UnitQuery(), 0, 1000)) {
                received += it
            } as AvailabilitySubmission.Accepted).ticket
            game.epoch = tserver.game.SimulationEpoch(game.epoch.value + 1)
            now += 100_000_000
            runtime.drain()
            assertEquals(AvailabilityState.CONTEXT_EXPIRED, stale.state())
            assertEquals(1, received.size)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }
}
