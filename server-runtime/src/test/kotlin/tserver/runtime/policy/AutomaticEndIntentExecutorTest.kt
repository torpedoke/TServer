package tserver.runtime.policy

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.*
import tserver.runtime.*
import java.time.Duration

class AutomaticEndIntentExecutorTest {
    @Test fun `attempt follows its request outcome when a reentrant recovery changes latest status`() {
        val f = Fixture()
        f.returnResult = OperationResult.Rejected(RejectReason.INVALID_STATE)
        var submittedId: Long? = null
        f.onReturn = {
            val original = f.session.lifecycleStatus()!!
            submittedId = original.id
            assertEquals(OperationResult.Accepted, f.session.recoverClose(original.id,
                original.request.copy(target = SessionEndTarget.CLOSE, returnDelaySeconds = 0)))
        }
        val plan = f.plan()
        assertTrue(f.execute(plan))
        val latest = f.session.lifecycleStatus()!!
        assertNotEquals(submittedId, latest.id)
        assertEquals(SessionEndTarget.CLOSE, latest.request.target)
        assertEquals(SessionEndState.COMPLETED, latest.state)
        assertEquals(submittedId, f.session.lifecycleLastRequestOutcome()!!.operationId)
        assertEquals(submittedId.toString(), plan.attempts.single().operationId)
        assertEquals(AutomaticEndIntentState.UNKNOWN, plan.state)
        assertFalse(plan.attempts.single().retrySafe)
        assertEquals(1, f.game.returnCalls)
        assertEquals(1, f.closeCalls)
    }

    @Test fun `older unknown blocks every automatic action despite latest no effect failure`() {
        for (action in AutomaticEndAction.entries) {
            val f = Fixture()
            f.game.rejectReturn = true
            f.session.requestEnd(f.request())
            val originalId = f.session.lifecycleStatus()!!.id
            assertTrue(f.session.lifecycleStatus(originalId)!!.uncertain)
            f.session.recoverClose(originalId, f.request(SessionEndTarget.CLOSE, delaySeconds = 5))
            f.now = Duration.ofSeconds(6).toNanos()
            f.reportFailure = IllegalStateException("delayed close preflight observation unavailable")
            val latest = f.session.pollLifecycle()!!
            assertEquals(SessionEndFailure.EXECUTION_FAILED, latest.failure)
            assertEquals(SessionEndEvidence.POLL_FAILED, latest.transitions.last().evidence)
            // Optional lobby catalogue warm-up cannot throw a second report error or rewrite ownership.
            assertEquals(latest, f.session.lifecycleStatus())
            assertTrue(latest.retrySafe)
            assertFalse(latest.uncertain)
            assertEquals(SessionEndSubmissionState.NOT_SUBMITTED, latest.submissionState)
            f.reportFailure = null
            val plan = f.plan(action)
            assertFalse(f.execute(plan), action.name)
            assertEquals(AutomaticEndIntentState.PLANNED, plan.state)
            assertEquals(AutomaticEndIntentBlocker.EXISTING_OPERATION, plan.blocker)
            assertTrue(plan.attempts.isEmpty())
            assertEquals(latest.id, f.session.lifecycleStatus()!!.id)
            assertTrue(f.session.lifecycleStatus(originalId)!!.uncertain)
            assertEquals(1, f.game.returnCalls)
            assertEquals(0, f.closeCalls)
        }
    }

    @Test fun `confirmed close is a release barrier without rewriting older unknown history`() {
        val f = Fixture()
        f.game.rejectReturn = true
        f.session.requestEnd(f.request())
        val originalId = f.session.lifecycleStatus()!!.id
        assertEquals(OperationResult.Accepted,
            f.session.recoverClose(originalId, f.request(SessionEndTarget.CLOSE)))
        assertEquals(SessionEndState.COMPLETED, f.session.lifecycleStatus()!!.state)
        // Simulate fresh backend context after the coordinator has confirmed resource release.
        f.game.phase = EnginePhase.IN_MATCH
        f.game.generation = MatchGeneration(f.game.generation.value + 1)
        f.game.rejectReturn = false
        val plan = f.plan()
        assertTrue(f.execute(plan))
        assertEquals(AutomaticEndIntentState.PENDING, plan.state)
        assertTrue(f.session.lifecycleStatus(originalId)!!.uncertain)
        assertEquals(2, f.game.returnCalls)
        assertEquals(1, f.closeCalls)
    }

    @Test fun `known backend preflight rejection binds its exact retry safe operation`() {
        val f = Fixture()
        f.returnResult = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        val plan = f.plan()
        assertFalse(f.execute(plan))
        val operation = f.session.lifecycleStatus()!!
        assertEquals(AutomaticEndIntentState.FAILED, plan.state)
        assertEquals(operation.id.toString(), plan.attempts.single().operationId)
        assertEquals(RejectReason.UNSUPPORTED.name, plan.attempts.single().rejectionCode)
        assertTrue(plan.attempts.single().retrySafe)
    }

    @Test fun `automatic end connections carry only each sampled players authenticated account`() {
        val generation = MatchGeneration(1)
        val account = AuthenticatedPlayerAccount("account", "host", "subject")
        val player = PlayerView(PlayerId("online"), generation, 0, true, true, 1,
            name = "claimed", clientFingerprint = "claim", authenticatedAccount = account)
        val snapshot = MatchSnapshot(SessionId("test"), generation, 1, listOf(player,
            player.copy(id = PlayerId("anonymous"), authenticatedAccount = null),
            player.copy(id = PlayerId("offline"), connected = false),
            player.copy(id = PlayerId("stale"), generation = MatchGeneration(0))))
        val connections = snapshot.automaticEndConnections()
        assertEquals(listOf("online", "anonymous"), connections.map { it.playerId })
        assertEquals(tserver.api.AuthenticatedAccount("account", "host", "subject"), connections[0].authenticatedAccount)
        assertNull(connections[1].authenticatedAccount)
    }

    private class Fixture {
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH; deferReturn = true }
        var now = 0L
        var reportFailure: RuntimeException? = null
        var returnResult: OperationResult? = null
        var onReturn: (() -> Unit)? = null
        var closeCalls = 0
        private val host = object : HostLifecycle by game {
            override fun report(): EngineReport {
                reportFailure?.let { throw it }
                return game.report()
            }
            override fun returnToLobby(delaySeconds: Int): OperationResult {
                val result = returnResult?.also { game.returnCalls++ } ?: game.returnToLobby(delaySeconds)
                onReturn?.invoke()
                return result
            }
            override fun destroy(): OperationResult {
                closeCalls++
                return game.destroy()
            }
        }
        val session = GameSession(game.ports().copy(lifecycle = host), lifecycleNanoTime = { now })
        private val ledger get() = session.automaticEndIntentLedger()

        fun request(target: SessionEndTarget = SessionEndTarget.RETURN_TO_LOBBY, delaySeconds: Int = 0) =
            SessionEndRequest(SessionId("fake"), game.generation, target, SessionEndReason.ADMINISTRATIVE, delaySeconds)

        fun plan(action: AutomaticEndAction = AutomaticEndAction.RETURN_TO_LOBBY): AutomaticEndIntentLedger.Plan {
            val scope = MessageScope("fake", game.messageInstanceId, game.generation.value, RoomPhase.IN_MATCH)
            session.observePolicyScope(scope)
            return ledger.offer("plugin", scope, PolicyId("plugin", "deadline"), AutomaticEndIntentSource.SELECTED_POLICY,
                AutomaticEndDecision.Propose(action, Duration.ZERO, "deadline"), SessionEndReason.POLICY,
                0, 0, session.automaticEndEvidence(game.snapshot()), authority = { true })
        }

        fun execute(plan: AutomaticEndIntentLedger.Plan): Boolean =
            AutomaticEndIntentExecutor.execute(session, null, ledger, plan, plan.identity.scope)
    }
}
