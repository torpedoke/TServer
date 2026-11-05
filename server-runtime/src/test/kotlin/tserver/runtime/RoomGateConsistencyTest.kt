package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.Registration
import tserver.api.policy.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.policy.RoomPolicyRuntime

class RoomGateConsistencyTest {
    private val room = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("room"))
    private fun game() = FakeGame().apply {
        phase = EnginePhase.LOBBY
        players = listOf(PlayerView(PlayerId("host"), generation, 0, true, true, 1))
        controller = PlayerId("host")
    }

    @Test fun `controller ui host and plugin start all share the selected gate`() {
        for (path in 0..3) {
            val game = game()
            val runtime = RoomPolicyRuntime(room, PolicySelection(startGates = setOf(PolicyId("test", "ready"))))
            val session = GameSession(game.ports(), policyRuntime = runtime)
            var called = 0
            runtime.forOwner("test") { true }.registerStartGate("ready") { facts ->
                called++
                assertEquals(tserver.api.RoomPhase.LOBBY, facts.scope.phase)
                assertEquals(RoomSampleQuality.FRESH, facts.sampleQuality)
                assertEquals(PolicyFactSource.BACKEND_SNAPSHOT, facts.source)
                assertTrue(facts.factsRevision > 0)
                GateDecision.Deny(GateReason.NOT_READY)
            }
            when (path) {
                0 -> session.requestStartMatch(PlayerId("host"), game.generation)
                1 -> session.startMatch()
                3 -> {
                    game.pendingStartRequests += ControllerStartRequest(PlayerId("host"), game.generation)
                    session.processPendingRoomRequests()
                }
                2 -> {
                    val adapter = tserver.runtime.room.PluginRoomAutomationAdapter("test", session) { true }
                    adapter.subscribe { adapter.requestStart(it) }
                    adapter.observe(game.snapshot())
                }
            }
            assertEquals(1, called)
            assertEquals(0, game.startCalls)
        }
    }

    @Test fun `gate revocation reconfiguration and roster mutation cannot authorize start`() {
        for (change in 0..2) {
            val game = game()
            val runtime = RoomPolicyRuntime(room, PolicySelection(startGates = setOf(PolicyId("test", "ready"))))
            val session = GameSession(game.ports(), policyRuntime = runtime)
            var handle: Registration? = null
            handle = runtime.forOwner("test") { true }.registerStartGate("ready") {
                when (change) {
                    0 -> handle!!.close()
                    1 -> runtime.select(PolicySelection())
                    2 -> game.players = emptyList()
                }
                GateDecision.Allow
            }
            assertInstanceOf(OperationResult.Rejected::class.java, session.startMatch())
            assertEquals(0, game.startCalls)
        }
    }

    @Test fun `global admission gate never mislabels current players as applicants`() {
        val game = game()
        val runtime = RoomPolicyRuntime(room, PolicySelection(admissionGates = setOf(PolicyId("test", "global"))))
        val session = GameSession(game.ports(), policyRuntime = runtime)
        var evaluated = false
        runtime.forOwner("test") { true }.registerAdmissionGate("global") { facts ->
            evaluated = true
            assertTrue(facts.requestedConnections.isEmpty())
            assertEquals("host", facts.view.connections.single().playerId)
            assertEquals(facts.scope, facts.view.scope)
            GateDecision.Allow
        }
        assertTrue(session.admissionPolicyAllows())
        assertTrue(evaluated)
    }

    @Test fun `missing or mismatched backend facts fail closed before plugin evaluation`() {
        val game = game()
        var mismatch = false
        val ports = game.ports().copy(room = object : RoomControl by game {
            override fun messageSnapshot() = if (!mismatch) null else game.messageSnapshot()!!.copy(generation = MatchGeneration(99))
        })
        val runtime = RoomPolicyRuntime(room, PolicySelection(startGates = setOf(PolicyId("test", "ready"))))
        var calls = 0
        runtime.forOwner("test") { true }.registerStartGate("ready") { calls++; GateDecision.Allow }
        val session = GameSession(ports, policyRuntime = runtime)
        repeat(2) {
            assertInstanceOf(OperationResult.Rejected::class.java, session.startMatch())
            mismatch = true
        }
        assertEquals(0, calls)
        assertEquals(0, game.startCalls)
    }
}
