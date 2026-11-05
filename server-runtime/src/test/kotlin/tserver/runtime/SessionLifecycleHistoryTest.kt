package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import java.time.Duration
import java.time.Instant

class SessionLifecycleHistoryTest {
    @Test
    fun `timeout and recovered close retain both original identity and transition evidence`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val original = f.lifecycle.status()!!
        f.now = SECOND
        val unknown = f.lifecycle.poll()!!
        assertTrue(unknown.uncertain)
        assertFalse(unknown.retrySafe)
        assertEquals(SessionEndFailure.TIMED_OUT, unknown.failure)
        val oldSnapshot = f.lifecycle.history()

        assertEquals(OperationResult.Accepted,
            f.lifecycle.recoverClose(original.id, f.host.request(SessionEndTarget.CLOSE)))
        val close = f.lifecycle.status()!!
        assertEquals(original.id, close.linkedOperationId)
        assertEquals(SessionEndState.COMPLETED, close.state)
        val retained = f.lifecycle.status(original.id)!!
        assertEquals(original.request, retained.request)
        assertEquals(original.submittedAt, retained.submittedAt)
        assertTrue(retained.uncertain)
        assertEquals(SessionEndFailure.TIMED_OUT, retained.failure)
        assertEquals(SessionEndEvidence.SUPERSEDED, retained.transitions.last().evidence)
        assertEquals(listOf(original.id, close.id), f.lifecycle.history().map { it.id })
        assertEquals(listOf(unknown), oldSnapshot)
        assertFalse(f.lifecycle.blocksMutations())
        assertEquals(1, f.host.returns)
        assertEquals(1, f.host.closes)
    }

    @Test
    fun `pending return is retained as unknown when trusted close supersedes it`() {
        val f = Fixture()
        val request = f.host.request().copy(returnDelaySeconds = 5)
        f.lifecycle.request(request)
        val original = f.lifecycle.status()!!
        f.now = 2 * SECOND
        f.wall = Instant.ofEpochSecond(900)
        f.lifecycle.request(request)
        assertEquals(original, f.lifecycle.status())
        assertEquals(3, f.lifecycle.remainingDelaySeconds())
        assertEquals(1, f.host.returns)
        f.lifecycle.request(f.host.request(SessionEndTarget.CLOSE))
        val retained = f.lifecycle.status(original.id)!!
        assertTrue(retained.uncertain)
        assertFalse(retained.retrySafe)
        assertEquals(original.submittedAt, retained.submittedAt)
        assertEquals(original.id, f.lifecycle.status()!!.linkedOperationId)
    }

    @Test
    fun `superseded unsubmitted close is cancelled with no effect evidence and never submitted later`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request(SessionEndTarget.CLOSE).copy(returnDelaySeconds = 60))
        val original = f.lifecycle.status()!!
        assertEquals(SessionEndSubmissionState.NOT_SUBMITTED, original.submissionState)
        assertFalse(original.retrySafe)
        f.lifecycle.recoverClose(original.id, f.host.request(SessionEndTarget.CLOSE))
        val retained = f.lifecycle.status(original.id)!!
        assertTrue(retained.retrySafe)
        assertFalse(retained.uncertain)
        assertEquals(SessionEndEvidence.SUPERSEDED, retained.transitions.last().evidence)
        f.now = 120 * SECOND
        repeat(5) { f.lifecycle.poll() }
        assertEquals(1, f.host.closes)
    }

    @Test
    fun `late return confirmation reconciles same id and retains earlier timeout`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val id = f.lifecycle.status()!!.id
        f.now = SECOND
        f.lifecycle.poll()
        f.lifecycle.request(f.host.request())
        assertFalse(f.lifecycle.lastRequestOutcome()!!.retrySafe)
        assertEquals(id, f.lifecycle.lastRequestOutcome()!!.operationId)
        assertEquals(1, f.host.returns)
        f.host.onPoll = { f.host.completeReturn() }
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.poll()!!.state)
        val completed = f.lifecycle.status(id)!!
        assertFalse(completed.uncertain)
        assertFalse(completed.retrySafe)
        assertNull(completed.failure)
        assertTrue(completed.transitions.any { it.evidence == SessionEndEvidence.TIMED_OUT && it.uncertain })
        assertEquals(SessionEndEvidence.CONFIRMED, completed.transitions.last().evidence)
        assertEquals(1, f.lifecycle.history().size)
        assertEquals(1, f.host.returns)
    }

    @Test
    fun `throwing submission can reconcile original return but never resubmit`() {
        val f = Fixture()
        f.host.returnError = IllegalStateException("reply lost after scheduling")
        f.lifecycle.request(f.host.request())
        val unknown = f.lifecycle.status()!!
        assertEquals(SessionEndSubmissionState.MAY_HAVE_EXECUTED, unknown.submissionState)
        assertFalse(unknown.retrySafe)
        assertFalse(f.lifecycle.lastRequestOutcome()!!.retrySafe)
        f.host.onPoll = { f.host.completeReturn() }
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.poll()!!.state)
        assertEquals(unknown.id, f.lifecycle.status()!!.id)
        assertEquals(1, f.host.returns)
        assertTrue(f.lifecycle.status()!!.transitions.any { it.evidence == SessionEndEvidence.SUBMISSION_FAILED })
    }

    @Test
    fun `destroyed after failed close is never proof of released resources`() {
        for (throws in listOf(false, true)) {
            val f = Fixture()
            f.host.closeResult = OperationResult.Rejected(RejectReason.RELEASE_FAILED)
            if (throws) f.host.closeError = IllegalStateException("partially released")
            f.lifecycle.request(f.host.request(SessionEndTarget.CLOSE))
            val failed = f.lifecycle.status()!!
            assertEquals(EnginePhase.DESTROYED, f.host.phase)
            repeat(10) { f.lifecycle.poll() }
            assertEquals(failed, f.lifecycle.status())
            assertTrue(failed.uncertain)
            assertFalse(failed.retrySafe)
            assertFalse(f.lifecycle.lastRequestOutcome()!!.retrySafe)
            assertTrue(f.lifecycle.blocksMutations())
            assertEquals(1, f.host.closes)
        }
    }

    @Test
    fun `recovery retries form a chain and replaying a failed child is not another close`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val originalId = f.lifecycle.status()!!.id
        f.host.closeResult = OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        val closeRequest = f.host.request(SessionEndTarget.CLOSE)
        f.lifecycle.recoverClose(originalId, closeRequest)
        val failedId = f.lifecycle.status()!!.id
        repeat(3) { f.lifecycle.recoverClose(originalId, closeRequest) }
        assertEquals(1, f.host.closes)
        assertEquals(failedId, f.lifecycle.lastRequestOutcome()!!.operationId)
        assertFalse(f.lifecycle.lastRequestOutcome()!!.retrySafe)
        f.host.closeResult = OperationResult.Accepted
        f.lifecycle.recoverClose(failedId, closeRequest)
        val completed = f.lifecycle.status()!!
        assertEquals(failedId, completed.linkedOperationId)
        repeat(3) { f.lifecycle.recoverClose(failedId, closeRequest) }
        assertEquals(2, f.host.closes)
        assertEquals(3, f.lifecycle.history().size)
        assertTrue(f.lifecycle.status(originalId)!!.uncertain)
        assertTrue(f.lifecycle.status(failedId)!!.uncertain)
        assertFalse(f.lifecycle.blocksMutations())
    }

    @Test
    fun `duplicate pending recovery keeps countdown and mismatched parameters do not branch`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val originalId = f.lifecycle.status()!!.id
        val closeRequest = f.host.request(SessionEndTarget.CLOSE).copy(returnDelaySeconds = 5)
        f.lifecycle.recoverClose(originalId, closeRequest)
        val recovery = f.lifecycle.status()!!
        f.now = 4 * SECOND
        repeat(3) { assertEquals(OperationResult.Accepted, f.lifecycle.recoverClose(originalId, closeRequest)) }
        assertEquals(recovery, f.lifecycle.status())
        assertEquals(1, f.lifecycle.remainingDelaySeconds())
        assertTrue(f.lifecycle.recoverClose(originalId, closeRequest.copy(returnDelaySeconds = 0)) is OperationResult.Rejected)
        assertEquals(0, f.host.closes)
        f.now = 5 * SECOND
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.poll()!!.state)
        assertEquals(1, f.host.closes)
    }

    @Test
    fun `competing close cannot retroactively confirm original return`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val originalId = f.lifecycle.status()!!.id
        f.lifecycle.recoverClose(originalId, f.host.request(SessionEndTarget.CLOSE).copy(returnDelaySeconds = 5))
        f.host.completeReturn()
        f.now = 5 * SECOND
        assertEquals(SessionEndFailure.CONTEXT_CHANGED, f.lifecycle.poll()!!.failure)
        assertTrue(f.lifecycle.status()!!.retrySafe)
        repeat(3) { f.lifecycle.poll() }
        assertTrue(f.lifecycle.status(originalId)!!.uncertain)
        assertTrue(f.lifecycle.blocksMutations())
        assertEquals(0, f.host.closes)
        assertFalse(f.lifecycle.status(originalId)!!.transitions.any { it.evidence == SessionEndEvidence.CONFIRMED })
        // 已失效但未提交的恢复 CLOSE 也保留链路，显式继续清理不另开无关联分支。
        val cancelledRecoveryId = f.lifecycle.status()!!.id
        f.lifecycle.request(f.host.request(SessionEndTarget.CLOSE))
        assertEquals(cancelledRecoveryId, f.lifecycle.status()!!.linkedOperationId)
        assertTrue(f.lifecycle.status(originalId)!!.uncertain)
        assertEquals(1, f.host.closes)
    }

    @Test
    fun `context discontinuity or skipped generations cannot be mistaken for late return`() {
        for (change in listOf<(Host) -> Unit>(
            { it.generation = MatchGeneration(2) },
            { it.generation = MatchGeneration(3); it.phase = EnginePhase.LOBBY },
            { it.sessionId = SessionId("replacement") },
        )) {
            val f = Fixture()
            f.lifecycle.request(f.host.request())
            val id = f.lifecycle.status()!!.id
            f.now = SECOND
            f.lifecycle.poll()
            change(f.host)
            f.lifecycle.poll()
            f.host.sessionId = SessionId("history-test")
            f.host.generation = MatchGeneration(2)
            f.host.phase = EnginePhase.LOBBY
            repeat(5) { f.lifecycle.poll() }
            assertTrue(f.lifecycle.status(id)!!.uncertain)
            assertEquals(SessionEndFailure.TIMED_OUT, f.lifecycle.status(id)!!.failure)
            assertTrue(f.lifecycle.status(id)!!.transitions.any { it.evidence == SessionEndEvidence.CONTEXT_CHANGED })
            assertEquals(1, f.host.returns)
        }
    }

    @Test
    fun `invalid links stale scopes and completed originals never authorize recovery`() {
        val f = Fixture()
        val close = f.host.request(SessionEndTarget.CLOSE)
        assertTrue(f.lifecycle.recoverClose(999, close) is OperationResult.Rejected)
        f.lifecycle.request(f.host.request())
        val original = f.lifecycle.status()!!
        assertTrue(f.lifecycle.recoverClose(original.id, f.host.request()) is OperationResult.Rejected)
        assertTrue(f.lifecycle.recoverClose(original.id, close.copy(sessionId = SessionId("other"))) is OperationResult.Rejected)
        f.host.sessionId = SessionId("replacement")
        assertTrue(f.lifecycle.recoverClose(original.id, f.host.request(SessionEndTarget.CLOSE)) is OperationResult.Rejected)
        f.host.sessionId = original.request.sessionId
        f.host.completeReturn()
        f.lifecycle.poll()
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.status()!!.state)
        assertTrue(f.lifecycle.recoverClose(original.id, f.host.request(SessionEndTarget.CLOSE)) is OperationResult.Rejected)
        assertEquals(0, f.host.closes)
        assertEquals(1, f.lifecycle.history().size)
    }

    @Test
    fun `only proven no effect rejection is retry safe and each new attempt retains prior rejection`() {
        val f = Fixture()
        f.host.returnResult = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        f.lifecycle.request(f.host.request())
        val rejected = f.lifecycle.status()!!
        assertTrue(rejected.retrySafe)
        assertTrue(f.lifecycle.lastRequestOutcome()!!.retrySafe)
        assertEquals(SessionEndSubmissionState.REJECTED_WITHOUT_EFFECT, rejected.submissionState)
        assertFalse(f.lifecycle.blocksMutations())
        f.host.returnResult = OperationResult.Accepted
        f.lifecycle.request(f.host.request())
        assertEquals(rejected, f.lifecycle.status(rejected.id))
        assertEquals(2, f.lifecycle.history().size)
        assertFalse(f.lifecycle.status()!!.retrySafe)

        val uncertain = Fixture()
        uncertain.host.returnResult = OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        uncertain.lifecycle.request(uncertain.host.request())
        assertTrue(uncertain.lifecycle.status()!!.uncertain)
        assertFalse(uncertain.lifecycle.status()!!.retrySafe)
        assertFalse(uncertain.lifecycle.lastRequestOutcome()!!.retrySafe)
        assertFalse(SessionEndOperation(9, f.host.request(), SessionEndState.FAILED).retrySafe)
    }

    @Test
    fun `full history rejects before submission or superseding and preserves active and unknown`() {
        val f = Fixture(capacity = 2)
        f.lifecycle.request(f.host.request())
        val originalId = f.lifecycle.status()!!.id
        f.lifecycle.recoverClose(originalId, f.host.request(SessionEndTarget.CLOSE).copy(returnDelaySeconds = 30))
        val before = f.lifecycle.history()
        val pendingId = f.lifecycle.status()!!.id
        assertTrue(f.lifecycle.recoverClose(pendingId, f.host.request(SessionEndTarget.CLOSE)) is OperationResult.Rejected)
        val outcome = f.lifecycle.lastRequestOutcome()!!
        assertEquals(SessionEndRequestRejection.HISTORY_CAPACITY, outcome.rejection)
        assertEquals(SessionEndSubmissionState.NOT_SUBMITTED, outcome.submissionState)
        assertTrue(outcome.retrySafe)
        assertNull(outcome.operationId)
        assertEquals(before, f.lifecycle.history())
        assertEquals(0, f.host.closes)
        assertTrue(f.lifecycle.blocksMutations())
        f.now = 30 * SECOND
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.poll()!!.state)
        assertEquals(1, f.host.closes)
        assertTrue(f.lifecycle.status(originalId)!!.uncertain)
    }

    @Test
    fun `terminal history is retained at capacity and duplicates remain queryable`() {
        val f = Fixture(capacity = 1)
        f.host.returnResult = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        f.lifecycle.request(f.host.request())
        val before = f.lifecycle.history()
        f.host.returnResult = OperationResult.Accepted
        f.lifecycle.request(f.host.request())
        assertEquals(SessionEndRequestRejection.HISTORY_CAPACITY, f.lifecycle.lastRequestOutcome()!!.rejection)
        assertEquals(before, f.lifecycle.history())
        assertEquals(1, f.host.returns)
        assertNull(f.lifecycle.status(2))
        assertEquals(1024, SessionLifecycle(Host()).historyCapacity)
        assertThrows(IllegalArgumentException::class.java) { Fixture(capacity = 0) }

        val pending = Fixture(capacity = 1)
        val request = pending.host.request()
        pending.lifecycle.request(request)
        repeat(3) { assertEquals(OperationResult.Accepted, pending.lifecycle.request(request)) }
        assertEquals(1, pending.host.returns)
    }

    @Test
    fun `validation rejection exposes separate no submission receipt without borrowing latest operation`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val pending = f.lifecycle.status()!!
        f.lifecycle.request(f.host.request().copy(returnDelaySeconds = -1))
        val outcome = f.lifecycle.lastRequestOutcome()!!
        assertTrue(outcome.retrySafe)
        assertNull(outcome.operationId)
        assertEquals(SessionEndRequestRejection.VALIDATION, outcome.rejection)
        assertEquals(pending, f.lifecycle.status())
        assertEquals(1, f.host.returns)
    }

    @Test
    fun `repeated unknown polling keeps evidence bounded and history snapshots are immutable`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val snapshot = f.lifecycle.history()
        val transitions = snapshot.single().transitions
        f.now = SECOND
        f.lifecycle.poll()
        val unknown = f.lifecycle.status()!!
        repeat(100) { f.lifecycle.poll() }
        assertEquals(unknown, f.lifecycle.status())
        assertEquals(SessionEndState.PENDING, snapshot.single().state)
        assertEquals(3, transitions.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (snapshot as MutableList<SessionEndOperation>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (unknown.transitions as MutableList<SessionEndTransition>).clear()
        }
        assertEquals(unknown, f.lifecycle.status())
        assertEquals(1, f.host.returns)
    }

    @Test
    fun `polling failure can reconcile but repeated failure does not replace original evidence`() {
        val f = Fixture()
        f.host.onPoll = { throw IllegalStateException("poll failed") }
        f.lifecycle.request(f.host.request())
        val failed = f.lifecycle.status()!!
        assertTrue(failed.uncertain)
        assertFalse(failed.retrySafe)
        f.lifecycle.poll()
        assertEquals(failed, f.lifecycle.status())
        f.host.onPoll = { f.host.completeReturn() }
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.poll()!!.state)
        assertTrue(f.lifecycle.status()!!.transitions.any { it.evidence == SessionEndEvidence.POLL_FAILED })
        assertEquals(1, f.host.returns)
    }

    @Test
    fun `different match identity invalidates reconciliation even without generation movement`() {
        val f = Fixture()
        f.host.matchId = "original-match"
        f.lifecycle.request(f.host.request())
        f.now = SECOND
        f.lifecycle.poll()
        f.host.matchId = "competing-match"
        f.lifecycle.poll()
        f.host.matchId = null
        f.host.completeReturn()
        assertTrue(f.lifecycle.poll()!!.uncertain)
        assertEquals(1, f.host.returns)
        assertTrue(f.lifecycle.status()!!.transitions.any { it.evidence == SessionEndEvidence.CONTEXT_CHANGED })
    }

    @Test
    fun `delayed close sampling failure is proven unsubmitted and never automatically retried`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request(SessionEndTarget.CLOSE).copy(returnDelaySeconds = 5))
        f.now = 5 * SECOND
        f.host.reportError = IllegalStateException("no report")
        val failed = f.lifecycle.poll()!!
        assertTrue(failed.retrySafe)
        assertEquals(SessionEndSubmissionState.NOT_SUBMITTED, failed.submissionState)
        f.host.reportError = null
        repeat(3) { f.lifecycle.poll() }
        assertEquals(0, f.host.closes)
        assertEquals(failed, f.lifecycle.status())
    }

    @Test
    fun `accepted close may reconcile report failure but requires the actual release acceptance`() {
        val f = Fixture()
        f.host.onClose = { f.host.reportError = IllegalStateException("report unavailable after release") }
        assertEquals(OperationResult.Accepted, f.lifecycle.request(f.host.request(SessionEndTarget.CLOSE)))
        val unknown = f.lifecycle.status()!!
        assertTrue(unknown.uncertain)
        assertEquals(SessionEndSubmissionState.ACCEPTED, unknown.submissionState)
        f.host.reportError = null
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.poll()!!.state)
        assertEquals(1, f.host.closes)
        assertEquals(unknown.id, f.lifecycle.status()!!.id)
        assertTrue(f.lifecycle.status()!!.transitions.any { it.evidence == SessionEndEvidence.POLL_FAILED })
    }

    @Test
    fun `return generation overflow never supplies confirmation`() {
        val f = Fixture()
        f.host.generation = MatchGeneration(Long.MAX_VALUE)
        f.lifecycle.request(f.host.request())
        f.host.generation = MatchGeneration(Long.MIN_VALUE)
        f.host.phase = EnginePhase.LOBBY
        assertTrue(f.lifecycle.poll()!!.uncertain)
        assertEquals(SessionEndFailure.CONTEXT_CHANGED, f.lifecycle.status()!!.failure)
        assertEquals(1, f.host.returns)
    }

    @Test
    fun `same unknown request after generation movement returns original unsafe receipt`() {
        val f = Fixture()
        val request = f.host.request()
        f.lifecycle.request(request)
        val id = f.lifecycle.status()!!.id
        f.now = SECOND
        f.lifecycle.poll()
        f.host.completeReturn()
        assertTrue(f.lifecycle.request(request) is OperationResult.Rejected)
        val outcome = f.lifecycle.lastRequestOutcome()!!
        assertEquals(id, outcome.operationId)
        assertFalse(outcome.retrySafe)
        assertEquals(1, f.host.returns)
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.poll()!!.state)
    }

    @Test
    fun `recovery replay after context movement returns original unknown child without new submission`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val originalId = f.lifecycle.status()!!.id
        val close = f.host.request(SessionEndTarget.CLOSE)
        f.host.closeResult = OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        f.lifecycle.recoverClose(originalId, close)
        val childId = f.lifecycle.status()!!.id
        f.host.generation = MatchGeneration(2)
        assertTrue(f.lifecycle.recoverClose(originalId, close) is OperationResult.Rejected)
        assertEquals(childId, f.lifecycle.lastRequestOutcome()!!.operationId)
        assertFalse(f.lifecycle.lastRequestOutcome()!!.retrySafe)
        assertEquals(1, f.host.closes)
    }

    @Test
    fun `latest no effect failure must not hide an older unknown from automatic execution guard`() {
        val f = Fixture()
        f.lifecycle.request(f.host.request())
        val originalId = f.lifecycle.status()!!.id
        f.now = SECOND
        f.lifecycle.poll()
        assertTrue(f.lifecycle.status(originalId)!!.uncertain)
        f.lifecycle.recoverClose(originalId, f.host.request(SessionEndTarget.CLOSE).copy(returnDelaySeconds = 5))
        f.host.generation = MatchGeneration(2)
        f.now = 6 * SECOND
        val latest = f.lifecycle.poll()!!
        assertEquals(SessionEndState.FAILED, latest.state)
        assertFalse(latest.uncertain)
        assertTrue(latest.retrySafe)
        assertEquals(SessionEndSubmissionState.NOT_SUBMITTED, latest.submissionState)
        assertTrue(f.lifecycle.blocksMutations(), "latest status alone is not the automatic execution guard")
        assertTrue(f.lifecycle.status(originalId)!!.uncertain)
        assertEquals(0, f.host.closes)
    }

    @Test
    fun `all known return preflight refusals and every close refusal have explicit safety evidence`() {
        val returnNoEffect = setOf(RejectReason.UNSUPPORTED,
            RejectReason.DESTROYED, RejectReason.STALE_GENERATION, RejectReason.NOT_AUTHORIZED,
            RejectReason.INVALID_ARGUMENT)
        for (reason in RejectReason.entries) {
            val returning = Fixture()
            returning.host.returnResult = OperationResult.Rejected(reason)
            returning.lifecycle.request(returning.host.request())
            val returnOp = returning.lifecycle.status()!!
            assertEquals(reason in returnNoEffect, returnOp.retrySafe, "return $reason")
            assertEquals(returnOp.retrySafe, returning.lifecycle.lastRequestOutcome()!!.retrySafe)
            assertEquals(reason !in returnNoEffect, returnOp.uncertain)

            val closing = Fixture()
            closing.host.closeResult = OperationResult.Rejected(reason)
            closing.lifecycle.request(closing.host.request(SessionEndTarget.CLOSE))
            val closeOp = closing.lifecycle.status()!!
            assertFalse(closeOp.retrySafe, "close $reason")
            assertTrue(closeOp.uncertain, "close $reason")
            assertEquals(SessionEndSubmissionState.MAY_HAVE_EXECUTED, closeOp.submissionState)
            assertFalse(closing.lifecycle.lastRequestOutcome()!!.retrySafe)
        }
    }

    @Test
    fun `interrupted backend submission stays unknown and preserves interrupt without replay`() {
        assertFalse(Thread.currentThread().isInterrupted)
        val f = Fixture()
        try {
            f.host.returnError = InterruptedException("interrupted after enqueue")
            f.lifecycle.request(f.host.request())
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(f.lifecycle.status()!!.uncertain)
            assertFalse(f.lifecycle.status()!!.retrySafe)
            assertEquals(SessionEndSubmissionState.MAY_HAVE_EXECUTED, f.lifecycle.status()!!.submissionState)
            assertFalse(f.lifecycle.lastRequestOutcome()!!.retrySafe)
            assertTrue(f.lifecycle.request(f.host.request()) is OperationResult.Rejected)
            assertEquals(1, f.host.returns)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `capacity refusal cannot turn preserved original unknown into retryable operation`() {
        val f = Fixture(capacity = 1)
        f.lifecycle.request(f.host.request())
        val originalId = f.lifecycle.status()!!.id
        f.now = SECOND
        val unknown = f.lifecycle.poll()!!
        val before = f.lifecycle.history()
        f.lifecycle.recoverClose(originalId, f.host.request(SessionEndTarget.CLOSE))
        val refusal = f.lifecycle.lastRequestOutcome()!!
        assertEquals(SessionEndRequestRejection.HISTORY_CAPACITY, refusal.rejection)
        assertTrue(refusal.retrySafe)
        assertNull(refusal.operationId)
        assertEquals(before, f.lifecycle.history())
        assertEquals(unknown, f.lifecycle.status())
        assertFalse(f.lifecycle.status(originalId)!!.retrySafe)
        assertTrue(f.lifecycle.blocksMutations())
        assertEquals(0, f.host.closes)
    }

    @Test
    fun `backend invalid state is unknown and only original late receipt may reconcile it`() {
        val f = Fixture()
        val request = f.host.request()
        f.host.returnResult = OperationResult.Rejected(RejectReason.INVALID_STATE)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), f.lifecycle.request(request))
        val original = f.lifecycle.status()!!
        assertEquals(SessionEndState.FAILED, original.state)
        assertEquals(SessionEndFailure.REJECTED, original.failure)
        assertEquals(RejectReason.INVALID_STATE, original.rejection)
        assertEquals(SessionEndSubmissionState.MAY_HAVE_EXECUTED, original.submissionState)
        assertTrue(original.uncertain)
        assertFalse(original.retrySafe)
        assertFalse(f.lifecycle.lastRequestOutcome()!!.retrySafe)
        assertEquals(original.id, f.lifecycle.lastRequestOutcome()!!.operationId)
        assertTrue(f.lifecycle.blocksMutations())
        repeat(3) { f.lifecycle.request(request); f.lifecycle.poll() }
        assertEquals(1, f.host.returns)
        assertEquals(original.id, f.lifecycle.status()!!.id)
        f.host.onPoll = { f.host.completeReturn() }
        assertEquals(SessionEndState.COMPLETED, f.lifecycle.poll()!!.state)
        assertEquals(original.id, f.lifecycle.status()!!.id)
        assertEquals(1, f.host.returns)
        assertTrue(f.lifecycle.status()!!.transitions.any {
            it.evidence == SessionEndEvidence.HOST_REJECTED && it.uncertain &&
                it.rejection == RejectReason.INVALID_STATE
        })
    }

    @Test
    fun `local invalid state preflight refusal is independently proven unsubmitted`() {
        val f = Fixture()
        f.host.phase = EnginePhase.LOBBY
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), f.lifecycle.request(f.host.request()))
        val refusal = f.lifecycle.lastRequestOutcome()!!
        assertNull(refusal.operationId)
        assertEquals(SessionEndSubmissionState.NOT_SUBMITTED, refusal.submissionState)
        assertTrue(refusal.retrySafe)
        assertNull(f.lifecycle.status())
        assertTrue(f.lifecycle.history().isEmpty())
        assertEquals(0, f.host.returns)
        assertFalse(f.lifecycle.blocksMutations())
    }

    private class Fixture(capacity: Int = 1024) {
        val host = Host()
        var now = 0L
        var wall = Instant.ofEpochSecond(100)
        val lifecycle = SessionLifecycle(host, Duration.ofSeconds(1), wallTime = { wall },
            historyCapacity = capacity, nanoTime = { now })
    }

    private class Host : HostLifecycle {
        var sessionId = SessionId("history-test")
        var generation = MatchGeneration(1)
        var phase = EnginePhase.IN_MATCH
        var returns = 0
        var closes = 0
        var returnResult: OperationResult = OperationResult.Accepted
        var closeResult: OperationResult = OperationResult.Accepted
        var returnError: Exception? = null
        var closeError: Exception? = null
        var onPoll: () -> Unit = {}
        var onClose: () -> Unit = {}
        var reportError: Exception? = null
        var matchId: String? = null
        fun request(target: SessionEndTarget = SessionEndTarget.RETURN_TO_LOBBY) =
            SessionEndRequest(sessionId, generation, target, SessionEndReason.ADMINISTRATIVE)
        fun completeReturn() { phase = EnginePhase.LOBBY; generation = MatchGeneration(2) }
        override fun report(): EngineReport {
            reportError?.let { throw it }
            return EngineReport(phase, sessionId, generation, 10,
                matchTimeOrigin = matchId?.let { MatchTimeOrigin(it, Instant.EPOCH, 0) })
        }
        override fun load() = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun openLobby() = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun startMatch() = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun returnToLobby(delaySeconds: Int): OperationResult {
            returns++
            returnError?.let { throw it }
            return returnResult
        }
        override fun pollLifecycle() = onPoll()
        override fun destroy(): OperationResult {
            closes++
            phase = EnginePhase.DESTROYED
            closeError?.let { throw it }
            onClose()
            return closeResult
        }
    }

    private companion object { const val SECOND = 1_000_000_000L }
}
