package tserver.runtime.gameplay

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.gameplay.GameplayContext
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitMemoryValue
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitRef
import tserver.game.EnginePhase
import tserver.game.UnitActionSubmission as GameActionSubmission
import tserver.game.UnitView
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class PluginGameplayAdapterTest {
    @Test
    fun `uncertain spawn propagates to plugin without becoming a refundable rejection`() {
        val game = game()
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        var submissions = 0
        game.unitSpawn = {
            submissions++
            throw java.io.IOException("receipt lost after engine accepted")
        }
        assertEquals(tserver.api.gameplay.UnitSpawnSubmission.Unknown, adapter.spawnUnit(1, "helper", 1.0, 2.0))
        assertEquals(1, submissions)
        game.unitSpawn = {
            val context = tserver.game.GameplayContext(tserver.game.SessionId("fake"), game.generation, game.epoch)
            tserver.game.UnitSpawnSubmission.Unknown(context)
        }
        assertEquals(tserver.api.gameplay.UnitSpawnSubmission.Unknown, adapter.spawnUnit(1, "helper", 1.0, 2.0))
        game.unitSpawn = { tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_AUTHORIZED) }
        assertEquals(tserver.api.gameplay.UnitSpawnSubmission.Rejected(UnitGameplayFailure.NOT_AUTHORIZED),
            adapter.spawnUnit(1, "helper", 1.0, 2.0))
    }
    @Test
    fun `aggregated counts preserve empty and rejected results and validate post sample context`() {
        val game = game()
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        val types = linkedSetOf("extractor", "extractorT2")
        val query = tserver.api.gameplay.UnitCountQuery(types, setOf(0, 1))
        types.clear()
        game.unitCount = {
            tserver.game.UnitCountResult.Available(tserver.game.UnitCountSnapshot(
                tserver.game.GameplayContext(tserver.game.SessionId("fake"), game.generation, game.epoch),
                42, listOf(tserver.game.UnitCount(0, "extractor", 2))))
        }
        val available = adapter.count(query) as tserver.api.gameplay.UnitCountResult.Available
        assertEquals(setOf("extractor", "extractorT2"), game.unitCountQueries.single().typeKeys)
        assertEquals(2L, available.snapshot.counts.single().count)
        assertThrows(UnsupportedOperationException::class.java) {
            (available.snapshot.counts as MutableList).clear()
        }
        game.unitCount = { tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.BUDGET_EXCEEDED) }
        assertEquals(UnitGameplayFailure.BUDGET_EXCEEDED,
            (adapter.count(query) as tserver.api.gameplay.UnitCountResult.Rejected).reason)
        game.unitCount = {
            val old = tserver.game.GameplayContext(tserver.game.SessionId("fake"), game.generation, game.epoch)
            game.epoch = tserver.game.SimulationEpoch(4)
            tserver.game.UnitCountResult.Available(tserver.game.UnitCountSnapshot(old, 42, emptyList()))
        }
        assertEquals(UnitGameplayFailure.STALE_CONTEXT,
            (adapter.count(query) as tserver.api.gameplay.UnitCountResult.Rejected).reason)
        assertEquals(UnitGameplayFailure.INVALID_ARGUMENT,
            (adapter.count(tserver.api.gameplay.UnitCountQuery(emptySet())) as tserver.api.gameplay.UnitCountResult.Rejected).reason)
    }

    @Test
    fun `per lease and session quotas both apply and reload cannot reset shared quota`() {
        var now = 0L
        val game = game()
        game.unitRead = { game.availableUnits() }
        val session = GameSession(game.ports(), unitQueriesPerSecond = 2, queryClock = { now })
        val first = PluginGameplayAdapter(session, { true }, queryLimiter = UnitQueryRateLimiter(1) { now })
        val second = PluginGameplayAdapter(session, { true }, queryLimiter = UnitQueryRateLimiter(1) { now })
        assertInstanceOf(UnitQueryResult.Available::class.java, first.readUnits())
        assertRejected(UnitGameplayFailure.RATE_LIMITED, first.readUnits())
        assertInstanceOf(UnitQueryResult.Available::class.java, second.readUnits())
        val reloaded = PluginGameplayAdapter(session, { true }, queryLimiter = UnitQueryRateLimiter(10) { now })
        assertRejected(UnitGameplayFailure.RATE_LIMITED, reloaded.readUnits())
        assertEquals(2, game.unitQueries.size)
        now += 1_000_000_000L
        assertInstanceOf(UnitQueryResult.Available::class.java, first.readUnits())
        assertEquals(3, game.unitQueries.size)
    }

    @Test
    fun `unit id and memory projection are bounded copied and validated before engine work`() {
        val game = game()
        game.unitRead = { game.availableUnits() }
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        val keys = linkedSetOf("seq", "flag")
        assertInstanceOf(UnitQueryResult.Available::class.java,
            adapter.readUnits(UnitQuery(unitId = 42, memory = true, memoryKeys = keys)))
        keys.clear()
        assertEquals(42L, game.unitQueries.single().unitId)
        assertEquals(setOf("seq", "flag"), game.unitQueries.single().memoryKeys)
        for (query in listOf(UnitQuery(unitId = -1), UnitQuery(memoryKeys = setOf("seq")),
            UnitQuery(memory = true, memoryKeys = setOf("UPPER")), UnitQuery(typeKey = "x".repeat(129)))) {
            assertRejected(UnitGameplayFailure.INVALID_ARGUMENT, adapter.readUnits(query))
        }
        assertEquals(1, game.unitQueries.size)
    }

    private fun game() = FakeGame().apply {
        phase = EnginePhase.IN_MATCH
        generation = tserver.game.MatchGeneration(7)
        epoch = tserver.game.SimulationEpoch(3)
    }

    private fun apiContext(game: FakeGame) = GameplayContext("fake", game.generation.value, game.epoch.value)

    private fun assertRejected(reason: UnitGameplayFailure, result: UnitQueryResult) =
        assertEquals(reason, assertInstanceOf(UnitQueryResult.Rejected::class.java, result).reason)

    @Test
    fun `read maps immutable api dto without retaining contract objects`() {
        val game = game()
        game.unitRead = {
            val context = tserver.game.GameplayContext(
                tserver.game.SessionId("fake"), game.generation, game.epoch,
            )
            tserver.game.UnitQueryResult.Available(tserver.game.UnitSnapshot(context, 12, listOf(
                UnitView(
                    ref = tserver.game.UnitRef(context, 42),
                    typeKey = "tserverProbe",
                    ownerSlot = 1,
                    team = 2,
                    hp = 80.0,
                    maxHp = 100.0,
                    x = 4.0,
                    y = 5.0,
                    dead = false,
                    instanceTags = linkedSetOf("a"),
                    declaredTags = linkedSetOf("b"),
                    memory = linkedMapOf("n" to tserver.game.UnitMemoryValue.Number(1.5),
                        "nulltext" to tserver.game.UnitMemoryValue.Text(null),
                        "missing" to tserver.game.UnitMemoryValue.Missing,
                        "u" to tserver.game.UnitMemoryValue.Unit(tserver.game.UnitRef(context, 43))),
                    actionIds = arrayListOf("clab0001"),
                    displayName = "测试基地车",
                ),
            )))
        }
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true })
        val result = assertInstanceOf(UnitQueryResult.Available::class.java,
            adapter.readUnits(UnitQuery(tags = true, memory = true, actions = true, limit = 10)))
        val snapshot = result.snapshot
        assertEquals(apiContext(game), snapshot.context)
        val unit = snapshot.units.single()
        assertEquals("tserverProbe", unit.typeKey)
        assertEquals("测试基地车", unit.displayName)
        assertEquals(listOf("clab0001"), unit.actionIds)
        assertEquals(UnitMemoryValue.Number(1.5), unit.memory!!["n"])
        assertEquals(UnitMemoryValue.Text(null), unit.memory!!["nulltext"])
        assertEquals(UnitMemoryValue.Missing, unit.memory!!["missing"])
        assertEquals(null, unit.memory!!["absent"])
        assertEquals(43, assertInstanceOf(UnitMemoryValue.Unit::class.java, unit.memory!!["u"]).value!!.id)
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (snapshot.units as MutableList<tserver.api.gameplay.UnitView>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (unit.actionIds as MutableList<String>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (unit.memory as MutableMap<String, UnitMemoryValue>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (unit.instanceTags as MutableSet<String>).clear()
        }
        assertFalse(snapshot.javaClass.name.startsWith("tserver.game."))
        assertEquals(10, game.unitQueries.single().limit)
    }

    @Test
    fun `fresh post resync snapshot is accepted even if epoch changed while reading`() {
        val game = game()
        game.unitRead = {
            game.epoch = tserver.game.SimulationEpoch(4)
            game.availableUnits()
        }
        val session = GameSession(game.ports())
        val result = assertInstanceOf(tserver.game.UnitQueryResult.Available::class.java, session.readUnits())
        assertEquals(tserver.game.SimulationEpoch(4), result.snapshot.context.epoch)
    }

    @Test
    fun `read enforces bounded limit and rejects outside match`() {
        val game = game()
        val session = GameSession(game.ports())
        val result = session.readUnits(tserver.game.UnitQuery(limit = 16385))
        assertEquals(tserver.game.UnitGameplayFailure.LIMIT_EXCEEDED,
            assertInstanceOf(tserver.game.UnitQueryResult.Rejected::class.java, result).reason)
        assertTrue(game.unitQueries.isEmpty())
        game.phase = EnginePhase.LOBBY
        assertEquals(tserver.game.UnitGameplayFailure.NOT_READY,
            assertInstanceOf(tserver.game.UnitQueryResult.Rejected::class.java, session.readUnits()).reason)
    }

    @Test
    fun `operation ids are deduplicated including unknown results`() {
        val game = game()
        val session = GameSession(game.ports())
        val adapter = PluginGameplayAdapter(session, { true })
        val target = UnitRef(apiContext(game), 42)
        game.unitWrite = {
            GameActionSubmission.Unknown(tserver.game.GameplayContext(
                tserver.game.SessionId("fake"), game.generation, game.epoch,
            ))
        }
        assertInstanceOf(UnitActionSubmission.Unknown::class.java, adapter.submit("op-1", target, "clab0001"))
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.DUPLICATE_OPERATION),
            adapter.submit("op-1", target, "clab0001"))
        assertEquals(1, game.unitActions.size)
        game.unitWrite = {
            GameActionSubmission.Queued(tserver.game.GameplayContext(
                tserver.game.SessionId("fake"), game.generation, game.epoch,
            ), 17)
        }
        assertInstanceOf(UnitActionSubmission.Queued::class.java,
            adapter.submit("op-2", target, "clab0001"))
        assertEquals(2, game.unitActions.size)
        assertEquals(target.id, game.unitActions.last().target.id)
        assertEquals("clab0001", game.unitActions.last().actionId)
    }

    @Test
    fun `bounded ledger rejects new ids instead of evicting known ones`() {
        val game = game()
        val adapter = PluginGameplayAdapter(GameSession(game.ports()), { true }, ledgerLimit = 1)
        val target = UnitRef(apiContext(game), 1)
        game.unitWrite = {
            GameActionSubmission.Rejected(tserver.game.UnitGameplayFailure.ACTION_UNAVAILABLE)
        }
        assertInstanceOf(UnitActionSubmission.Rejected::class.java, adapter.submit("a", target, "clab0001"))
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.LEDGER_FULL),
            adapter.submit("b", target, "clab0001"))
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.DUPLICATE_OPERATION),
            adapter.submit("a", target, "clab0001"))
        assertEquals(1, game.unitActions.size)
    }

    @Test
    fun `writes require match phase current reference and leave engine validation intact`() {
        val game = game()
        val session = GameSession(game.ports())
        val adapter = PluginGameplayAdapter(session, { true })
        val current = UnitRef(apiContext(game), 7)
        game.phase = EnginePhase.LOBBY
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.NOT_READY),
            adapter.submit("lobby", current, "clab0001"))
        assertTrue(game.unitActions.isEmpty())
        game.phase = EnginePhase.IN_MATCH
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.STALE_CONTEXT),
            adapter.submit("stale", current.copy(context = current.context.copy(epoch = 2)), "clab0001"))
        assertTrue(game.unitActions.isEmpty())
        game.unitWrite = {
            GameActionSubmission.Rejected(tserver.game.UnitGameplayFailure.STALE_CONTEXT)
        }
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.STALE_CONTEXT),
            adapter.submit("engine-check", current, "clab0001"))
        assertEquals(1, game.unitActions.size)
    }

    @Test
    fun `owner deactivation and wrong thread are rejected`() {
        val game = game()
        val session = GameSession(game.ports())
        val active = AtomicBoolean(true)
        val adapter = PluginGameplayAdapter(session, { active.get() })
        val target = UnitRef(apiContext(game), 1)
        val failure = AtomicReference<Any?>()
        val latch = CountDownLatch(1)
        Thread {
            failure.set(adapter.readUnits())
            latch.countDown()
        }.start()
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertEquals(UnitGameplayFailure.WRONG_THREAD,
            assertInstanceOf(UnitQueryResult.Rejected::class.java, failure.get()).reason)
        active.set(false)
        assertEquals(UnitGameplayFailure.OWNER_CLOSED,
            assertInstanceOf(UnitQueryResult.Rejected::class.java, adapter.readUnits()).reason)
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.OWNER_CLOSED),
            adapter.submit("after-close", target, "clab0001"))
        assertTrue(game.unitQueries.isEmpty())
        assertTrue(game.unitActions.isEmpty())
    }

    @Test
    fun `default context gameplay is unsupported for legacy plugins`() {
        assertEquals(UnitQueryResult.Rejected(UnitGameplayFailure.UNSUPPORTED),
            tserver.api.gameplay.PluginGameplay.Unsupported.readUnits())
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED),
            tserver.api.gameplay.PluginGameplay.Unsupported.submit(
                "legacy", UnitRef(GameplayContext("s", 1, 0), 1), "clab0001"))
    }
}
