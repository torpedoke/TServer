package tserver.plugins.extraction.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.io.IoSubmission
import tserver.api.io.TaskDelivery
import tserver.api.io.TaskExecution
import tserver.api.io.TaskSnapshot
import tserver.api.io.TaskTicket

class RecoveryCycleTrackerTest {
    @Test
    fun `a running cycle rejects overlap and becomes reclaimable after its timeout`() {
        val tracker = RecoveryCycleTracker(timeoutMillis = 1_000)

        val first = tracker.begin(elapsedMillis = 10)
        val generation = requireNotNull(first.generation)
        assertFalse(first.previousCycleExpired)
        assertNull(tracker.begin(elapsedMillis = 500).generation)
        assertTrue(tracker.isCurrent(generation))

        val replacement = tracker.begin(elapsedMillis = 1_010)
        val replacementGeneration = requireNotNull(replacement.generation)
        assertTrue(replacement.previousCycleExpired)
        assertEquals(generation + 1, replacementGeneration)
        assertFalse(tracker.isCurrent(generation))
        assertTrue(tracker.isCurrent(replacementGeneration))
    }

    @Test
    fun `stale completion cannot finish the replacement cycle`() {
        val tracker = RecoveryCycleTracker(timeoutMillis = 10)
        val first = requireNotNull(tracker.begin(0).generation)
        val second = requireNotNull(tracker.begin(10).generation)

        assertFalse(tracker.finish(first))
        assertTrue(tracker.isCurrent(second))
        assertTrue(tracker.finish(second))
        assertFalse(tracker.isCurrent(second))
    }

    @Test
    fun `disable invalidates callbacks from the active cycle`() {
        val tracker = RecoveryCycleTracker(timeoutMillis = 10)
        val generation = requireNotNull(tracker.begin(0).generation)

        tracker.cancel()

        assertFalse(tracker.isCurrent(generation))
        assertFalse(tracker.finish(generation))
    }

    @Test
    fun `only definitive recovery failures move an attempt to review`() {
        assertTrue(shouldMarkAttemptReview(CoreErrorCode.CONFIG_CONFLICT))
        assertTrue(shouldMarkAttemptReview(CoreErrorCode.VERSION_CONFLICT))
        assertTrue(shouldMarkAttemptReview(CoreErrorCode.FACT_MISMATCH))
        assertFalse(shouldMarkAttemptReview(CoreErrorCode.STORAGE_FAILED))
        assertFalse(shouldMarkAttemptReview(CoreErrorCode.OUTCOME_UNKNOWN))
    }

    @Test
    fun `a new replacement generation cancels the previous active submission`() {
        val tracker = RecoverySubmissionTracker()
        tracker.advanceGeneration(generation = 1)
        val firstToken = requireNotNull(tracker.start(generation = 1))
        val firstTicket = TestTicket()
        tracker.bind(1, firstToken, IoSubmission.Accepted(firstTicket))

        tracker.advanceGeneration(generation = 2)

        assertTrue(firstTicket.cancelled)
        val lateTicket = TestTicket()
        tracker.bind(1, firstToken, IoSubmission.Accepted(lateTicket))
        assertTrue(lateTicket.cancelled)
    }

    @Test
    fun `an accepted ticket delivered after synchronous completion is cancelled`() {
        val tracker = RecoverySubmissionTracker()
        tracker.advanceGeneration(generation = 1)
        val token = requireNotNull(tracker.start(generation = 1))
        tracker.finish(1, token)

        val ticket = TestTicket()
        tracker.bind(1, token, IoSubmission.Accepted(ticket))

        assertTrue(ticket.cancelled)
    }

    @Test
    fun `disable cancels the active ticket and invalidates late bindings`() {
        val tracker = RecoverySubmissionTracker()
        tracker.advanceGeneration(generation = 1)
        val token = requireNotNull(tracker.start(generation = 1))
        val ticket = TestTicket()
        tracker.bind(1, token, IoSubmission.Accepted(ticket))

        tracker.cancel()
        val lateTicket = TestTicket()
        tracker.bind(1, token, IoSubmission.Accepted(lateTicket))

        assertTrue(ticket.cancelled)
        assertTrue(lateTicket.cancelled)
    }

    @Test
    fun `a stale callback cannot replace the active replacement generation ticket`() {
        val tracker = RecoverySubmissionTracker()
        tracker.advanceGeneration(generation = 1)
        val firstToken = requireNotNull(tracker.start(generation = 1))
        tracker.bind(1, firstToken, IoSubmission.Accepted(TestTicket()))

        tracker.advanceGeneration(generation = 2)
        val secondToken = requireNotNull(tracker.start(generation = 2))
        val secondTicket = TestTicket()
        tracker.bind(2, secondToken, IoSubmission.Accepted(secondTicket))

        assertNull(tracker.start(generation = 1))
        assertFalse(secondTicket.cancelled)
    }

    @Test
    fun `a short recovery page wraps the keyset sweep immediately`() {
        val tracker = RecoverySweepTracker(maxPages = 4)

        assertFalse(tracker.completePage(shortPage = false))
        assertTrue(tracker.completePage(shortPage = true))
        assertFalse(tracker.completePage(shortPage = false))
    }

    @Test
    fun `continuous full recovery pages force a bounded wrap`() {
        val tracker = RecoverySweepTracker(maxPages = 3)

        assertFalse(tracker.completePage(shortPage = false))
        assertFalse(tracker.completePage(shortPage = false))
        assertTrue(tracker.completePage(shortPage = false))
        assertFalse(tracker.completePage(shortPage = false))
    }

    private class TestTicket : TaskTicket {
        var cancelled = false

        override fun snapshot() = TaskSnapshot(
            id = 1,
            execution = TaskExecution.QUEUED,
            delivery = TaskDelivery.RESERVED,
            cancellationRequested = cancelled,
        )

        override fun cancel(): Boolean {
            cancelled = true
            return true
        }
    }
}
