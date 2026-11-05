package tserver.runtime.policy

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.api.room.ConnectionView
import tserver.game.*
import tserver.room.*
import tserver.runtime.*
import java.time.Duration
import java.time.Instant

class AutomaticEndIntentLedgerTest {
    private val room = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("room"))
    private val scope = MessageScope("session", "instance", 1, RoomPhase.IN_MATCH)
    private val proposal = AutomaticEndDecision.Propose(AutomaticEndAction.RETURN_TO_LOBBY, Duration.ofSeconds(10), "deadline")
    private val evidence = AutomaticEndEvidence("match-1", emptyList(), null)
    private var now = 0L
    private fun ledger(capacity: Int = 256) = AutomaticEndIntentLedger(room, { now }, { Instant.EPOCH.plusNanos(now) }, capacity = capacity)
        .also { it.observeScope(scope) }
    @Test fun diagnosticsRetainFinalStateWithoutOperationKeyOrPlayerFacts() {
        val ledger = ledger()
        val plan = offer(ledger, proposal.copy(operationKey = "secret-operation-key"))
        now = Duration.ofSeconds(3).toNanos()
        val projection = ledger.diagnostics().single()
        assertEquals(plan.id, projection.id)
        assertEquals(7000L, projection.remainingMillis)
        assertFalse(projection.toString().contains("secret"))
        ledger.forOwner("plugin") { true }.cancel(scope, "secret-operation-key")
        assertEquals("CANCELLED", ledger.diagnostics().single().state)
        val replacement = ledger()
        assertTrue(replacement.diagnostics().isEmpty())
    }

    private fun offer(ledger: AutomaticEndIntentLedger, p: AutomaticEndDecision.Propose = proposal,
                      e: AutomaticEndEvidence = evidence, revision: Long = 1, active: () -> Boolean = { true }) =
        ledger.offer("plugin", scope, PolicyId("plugin", "deadline"), AutomaticEndIntentSource.SELECTED_POLICY,
            p, SessionEndReason.POLICY, revision, 0, e, active)

    @Test fun `protected repeated proposal preserves first delay and conflict is queryable`() {
        val ledger = ledger()
        val plan = offer(ledger)
        ledger.block(plan, AutomaticEndIntentBlocker.PROTECTION)
        now = Duration.ofSeconds(8).toNanos()
        assertSame(plan, offer(ledger))
        assertEquals(Duration.ofSeconds(2), ledger.remaining(plan))
        offer(ledger, proposal.copy(delay = Duration.ofSeconds(30)))
        val receipt = ledger.forOwner("plugin") { true }.find(scope, "deadline")!!
        assertEquals(Instant.EPOCH, receipt.acceptedAt)
        assertEquals(AutomaticEndIntentState.PLANNED, receipt.state)
        assertEquals(AutomaticEndIntentBlocker.PROTECTION, receipt.blocker)
        assertEquals(Duration.ofSeconds(30), receipt.conflicts.single().requestedDelay)
        assertEquals(Duration.ofSeconds(10), receipt.delay)
        now = Duration.ofSeconds(20).toNanos()
        assertEquals(Duration.ZERO, ledger.remaining(plan))
    }

    @Test fun `same sample counter cannot trigger retries and explicit request has finite budget`() {
        val ledger = ledger()
        val plan = offer(ledger)
        val api = ledger.forOwner("plugin") { true }
        fun rejected() {
            val result = OperationResult.Rejected(RejectReason.INVALID_STATE)
            ledger.attempted(plan, null, result, SessionEndRequestOutcome(result, null,
                SessionEndSubmissionState.NOT_SUBMITTED, SessionEndRequestRejection.VALIDATION))
        }
        rejected()
        now = Duration.ofSeconds(2).toNanos()
        repeat(5) { offer(ledger, revision = it + 2L) }
        assertEquals(1, plan.attempts.size)
        assertEquals(AutomaticEndIntentState.FAILED, plan.state)
        assertEquals(AutomaticEndIntentRetryResult.REQUESTED, api.requestReevaluation(scope, "deadline"))
        offer(ledger, revision = 99)
        assertEquals(AutomaticEndIntentState.FAILED, plan.state, "a sample revision is not relevant evidence")
        val next = evidence.copy(connections = listOf(ConnectionView("new", null, "human", 0, 0, false, true, false, false, null)))
        offer(ledger, e = next, revision = 100)
        assertEquals(AutomaticEndIntentState.PLANNED, plan.state)
        rejected()
        now += Duration.ofSeconds(2).toNanos()
        assertEquals(AutomaticEndIntentRetryResult.REQUESTED, api.requestReevaluation(scope, "deadline"))
        offer(ledger, e = evidence, revision = 101)
        rejected()
        assertEquals(AutomaticEndIntentRetryResult.BUDGET_EXHAUSTED, api.requestReevaluation(scope, "deadline"))
        assertEquals(3, plan.attempts.size)
        assertEquals(Instant.EPOCH, api.find(scope, "deadline")!!.acceptedAt)
    }

    @Test fun `unknown retains operation id and cannot be cancelled retried or evicted`() {
        val ledger = ledger(1)
        val plan = offer(ledger)
        val op = SessionEndOperation(42, SessionEndRequest(SessionId("session"), MatchGeneration(1),
            SessionEndTarget.RETURN_TO_LOBBY, SessionEndReason.POLICY), SessionEndState.FAILED,
            SessionEndFailure.TIMED_OUT, uncertain = true)
        ledger.attempted(plan, op, OperationResult.Accepted,
            SessionEndRequestOutcome(OperationResult.Accepted, op.id, op.submissionState))
        val api = ledger.forOwner("plugin") { true }
        assertEquals(AutomaticEndIntentRetryResult.NOT_RETRYABLE, api.requestReevaluation(scope, "deadline"))
        assertEquals(AutomaticEndIntentCancelResult.CANNOT_CANCEL_SUBMITTED, api.cancel(scope, "deadline"))
        val refusal = offer(ledger, proposal.copy(operationKey = "other"))
        assertEquals(AutomaticEndIntentState.REJECTED, refusal.state)
        assertNull(refusal.acceptedAt)
        assertEquals(AutomaticEndIntentFailure.CAPACITY, refusal.failure)
        ledger.observeScope(scope.copy(generation = 2))
        assertEquals("42", api.get(plan.id)!!.attempts.single().operationId)
        ledger.reconcile { id -> assertEquals(42, id); op }
        assertEquals(AutomaticEndIntentState.UNKNOWN, api.get(plan.id)!!.state)
        ledger.reconcile { op.copy(state = SessionEndState.COMPLETED, uncertain = false, failure = null) }
        assertEquals(AutomaticEndIntentState.COMPLETED, api.get(plan.id)!!.state)
    }

    @Test fun `rejection without a request receipt never proves no submission`() {
        for (reason in RejectReason.entries) {
            val ledger = ledger()
            val plan = offer(ledger)
            ledger.attempted(plan, null, OperationResult.Rejected(reason), null)
            val attempt = plan.attempts.single()
            assertEquals(AutomaticEndIntentState.UNKNOWN, plan.state, reason.name)
            assertFalse(attempt.retrySafe, reason.name)
            assertNull(attempt.operationId)
            assertEquals(AutomaticEndIntentRetryResult.NOT_RETRYABLE,
                ledger.forOwner("plugin") { true }.requestReevaluation(scope, "deadline"))
        }
    }

    @Test fun `only explicit not submitted refusal proves a missing operation retry safe`() {
        for (submission in SessionEndSubmissionState.entries) {
            val ledger = ledger()
            val plan = offer(ledger)
            val result = OperationResult.Rejected(RejectReason.INVALID_STATE)
            ledger.attempted(plan, null, result, SessionEndRequestOutcome(result, null, submission))
            val safe = submission == SessionEndSubmissionState.NOT_SUBMITTED
            assertEquals(safe, plan.attempts.single().retrySafe, submission.name)
            assertEquals(if (safe) AutomaticEndIntentState.FAILED else AutomaticEndIntentState.UNKNOWN, plan.state)
        }
        val ledger = ledger()
        val plan = offer(ledger)
        ledger.attempted(plan, null, OperationResult.Accepted, SessionEndRequestOutcome(
            OperationResult.Accepted, null, SessionEndSubmissionState.NOT_SUBMITTED))
        assertEquals(AutomaticEndIntentState.UNKNOWN, plan.state)
        assertFalse(plan.attempts.single().retrySafe)
    }

    @Test fun `missing or unrelated operation preserves receipt id for exact late reconciliation`() {
        val result = OperationResult.Rejected(RejectReason.INVALID_STATE)
        val old = SessionEndOperation(41, SessionEndRequest(SessionId("session"), MatchGeneration(1),
            SessionEndTarget.RETURN_TO_LOBBY, SessionEndReason.POLICY), SessionEndState.FAILED,
            SessionEndFailure.REJECTED, RejectReason.NOT_AUTHORIZED,
            submissionState = SessionEndSubmissionState.REJECTED_WITHOUT_EFFECT)
        for (observed in listOf(null, old)) {
            val ledger = ledger()
            val plan = offer(ledger)
            ledger.attempted(plan, observed, result, SessionEndRequestOutcome(
                result, 42, SessionEndSubmissionState.MAY_HAVE_EXECUTED))
            assertEquals("42", plan.attempts.single().operationId)
            assertEquals(AutomaticEndIntentState.UNKNOWN, plan.state)
            assertFalse(plan.attempts.single().retrySafe)
            assertEquals(AutomaticEndIntentRetryResult.NOT_RETRYABLE,
                ledger.forOwner("plugin") { true }.requestReevaluation(scope, "deadline"))
            ledger.reconcile { old }
            assertEquals(AutomaticEndIntentState.UNKNOWN, plan.state, "unrelated safe failure is not evidence")
            ledger.reconcile { id ->
                assertEquals(42L, id)
                old.copy(id = id, state = SessionEndState.COMPLETED, failure = null, rejection = null,
                    submissionState = SessionEndSubmissionState.ACCEPTED)
            }
            assertEquals(AutomaticEndIntentState.COMPLETED, plan.state)
            assertEquals("42", plan.attempts.single().operationId)
            assertEquals(listOf(AutomaticEndIntentState.UNKNOWN, AutomaticEndIntentState.COMPLETED),
                plan.attempts.single().transitions.map { it.state })
        }
    }

    @Test fun `missing or contradictory receipt cannot borrow a safe operation`() {
        val result = OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        val operation = SessionEndOperation(42, SessionEndRequest(SessionId("session"), MatchGeneration(1),
            SessionEndTarget.RETURN_TO_LOBBY, SessionEndReason.POLICY), SessionEndState.FAILED,
            SessionEndFailure.REJECTED, RejectReason.NOT_AUTHORIZED,
            submissionState = SessionEndSubmissionState.REJECTED_WITHOUT_EFFECT)
        val mismatched = SessionEndRequestOutcome(OperationResult.Accepted, operation.id, operation.submissionState)
        for (receipt in listOf(null, mismatched)) {
            val ledger = ledger()
            val plan = offer(ledger)
            ledger.attempted(plan, operation, result, receipt)
            assertEquals(AutomaticEndIntentState.UNKNOWN, plan.state)
            assertNull(plan.attempts.single().operationId)
            assertFalse(plan.attempts.single().retrySafe)
        }
        val ledger = ledger()
        val plan = offer(ledger)
        ledger.attempted(plan, operation, result, SessionEndRequestOutcome(result, operation.id, operation.submissionState))
        assertEquals(AutomaticEndIntentState.FAILED, plan.state)
        assertTrue(plan.attempts.single().retrySafe)
        assertEquals("42", plan.attempts.single().operationId)
    }

    @Test fun `scope lease and evidence invalidate unsubmitted plans only`() {
        val ledger = ledger()
        var active = true
        val plan = offer(ledger, active = { active })
        active = false
        assertFalse(ledger.validate(plan, scope, evidence, 0))
        assertEquals(AutomaticEndIntentState.STALE, plan.state)
        val other = offer(ledger, proposal.copy(operationKey = "other"))
        ledger.observeScope(scope.copy(generation = 2))
        assertEquals(AutomaticEndIntentState.STALE, other.state)
        assertEquals(AutomaticEndIntentFailure.STALE_SCOPE, other.failure)
    }

    @Test fun `notifications are deferred bounded owner isolated and snapshots detached`() {
        val ledger = ledger()
        val api = ledger.forOwner("plugin") { true }
        val events = mutableListOf<AutomaticEndIntentReceipt>()
        api.subscribe { events += it }
        val plan = offer(ledger)
        assertTrue(events.isEmpty())
        ledger.dispatchNotifications()
        assertEquals(1, events.size)
        assertNull(ledger.forOwner("other") { true }.get(plan.id))
        assertThrows(UnsupportedOperationException::class.java) {
            (events.single().attempts as MutableList<AutomaticEndIntentAttempt>).clear()
        }
        api.cancel(scope, "deadline")
        assertEquals(1, events.size)
        ledger.dispatchNotifications()
        assertEquals(AutomaticEndIntentState.CANCELLED, events.last().state)
        assertEquals(AutomaticEndIntentState.PLANNED, events.first().state)
    }
}
