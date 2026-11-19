package tserver.launcher.deployment

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.ExecutionException

class DeploymentCleanupTest {
    @AfterEach
    fun clearInterrupt() {
        Thread.interrupted()
    }

    @Test fun interruptedReleaseStillClosesLaterResourcesAndRestoresInterruptOnlyAtFinish() {
        val cleanup = DeploymentCleanup()
        val interrupted = InterruptedException("entry close interrupted")
        val laterFailure = IllegalStateException("native close failed")
        val closed = mutableListOf<String>()

        cleanup.release {
            Thread.currentThread().interrupt()
            throw interrupted
        }
        assertFalse(Thread.currentThread().isInterrupted)
        cleanup.release {
            assertFalse(Thread.currentThread().isInterrupted)
            closed += "native"
            throw laterFailure
        }
        cleanup.release { closed += "control-store" }

        val thrown = assertThrows(InterruptedException::class.java) { cleanup.finish() }
        assertSame(interrupted, thrown)
        assertArrayEquals(arrayOf<Throwable>(laterFailure), thrown.suppressed)
        assertEquals(listOf("native", "control-store"), closed)
        assertTrue(Thread.currentThread().isInterrupted)
    }

    @Test fun existingAndFlagOnlyInterruptsDoNotBlockFinalizersOrStartAnotherRetry() {
        val cleanup = DeploymentCleanup()
        var closed = 0
        var polls = 0
        Thread.currentThread().interrupt()

        cleanup.release {
            assertFalse(Thread.currentThread().isInterrupted)
            closed++
            Thread.currentThread().interrupt()
        }
        assertFalse(Thread.currentThread().isInterrupted)
        cleanup.retry(
            pending = { polls++; true },
            step = { fail<Unit>("Interrupted shutdown must not keep polling") },
            maxWait = Duration.ofSeconds(10),
        )
        cleanup.release {
            assertFalse(Thread.currentThread().isInterrupted)
            closed++
        }
        cleanup.finish()

        assertEquals(2, closed)
        assertEquals(0, polls)
        assertTrue(Thread.currentThread().isInterrupted)
    }

    @Test fun interruptedRetryStopsWaitingAndLeavesSubsequentResourcesReleasable() {
        val interrupted = InterruptedException("sleep interrupted")
        var steps = 0
        var pauses = 0
        var closed = false
        val cleanup = DeploymentCleanup(nanoTime = { 0L }, pause = {
            pauses++
            throw interrupted
        })

        cleanup.retry(pending = { true }, step = { steps++ }, maxWait = Duration.ofSeconds(10))
        assertFalse(Thread.currentThread().isInterrupted)
        cleanup.release {
            assertFalse(Thread.currentThread().isInterrupted)
            closed = true
        }

        assertSame(interrupted, assertThrows(InterruptedException::class.java) { cleanup.finish() })
        assertEquals(1, steps)
        assertEquals(1, pauses)
        assertTrue(closed)
        assertTrue(Thread.currentThread().isInterrupted)
    }

    @Test fun retryCompletesWithoutSleepingAndTimesOutUsingTheInjectedMonotonicClock() {
        var pending = true
        var successfulSteps = 0
        val immediate = DeploymentCleanup(nanoTime = { 0L }, pause = { fail<Unit>("Already closed") })
        immediate.retry(pending = { pending }, step = { successfulSteps++; pending = false }, maxWait = Duration.ofSeconds(10))
        immediate.finish()
        assertEquals(1, successfulSteps)

        // Cross Long.MAX_VALUE to exercise System.nanoTime's subtraction-based deadline accounting.
        var now = Long.MAX_VALUE - 5_000_000L
        var timedSteps = 0
        var laterClosed = false
        val waits = mutableListOf<Long>()
        val bounded = DeploymentCleanup(nanoTime = { now }, pause = { millis ->
            waits += millis
            now += millis * 1_000_000L
        })
        bounded.retry(pending = { true }, step = { timedSteps++ }, maxWait = Duration.ofMillis(25))
        bounded.release { laterClosed = true }
        bounded.finish()

        assertEquals(listOf(10L, 10L, 5L), waits)
        assertEquals(3, timedSteps)
        assertTrue(laterClosed)
        assertFalse(Thread.currentThread().isInterrupted)
    }

    @Test fun outerPrimaryExceptionSurvivesRetryFailureAndAllFinalizers() {
        val primary = IllegalArgumentException("shutdown body failed")
        val retryFailure = IllegalStateException("entry step failed")
        val closeFailure = IllegalStateException("peer close failed")
        var closed = false
        val cleanup = DeploymentCleanup(nanoTime = { 0L }, pause = { fail<Unit>("Failed step must end retry") })

        cleanup.retry(pending = { true }, step = { throw retryFailure }, maxWait = Duration.ofSeconds(10))
        cleanup.release { throw closeFailure }
        cleanup.release { closed = true }

        val thrown = assertThrows(IllegalArgumentException::class.java) { cleanup.finish(primary) }
        assertSame(primary, thrown)
        assertArrayEquals(arrayOf<Throwable>(retryFailure, closeFailure), thrown.suppressed)
        assertTrue(closed)
        assertFalse(Thread.currentThread().isInterrupted)
    }

    @Test fun directAndFutureWrappedFatalFailuresOutrankOuterExceptionAndPreserveLaterFinalizers() {
        for (wrapped in listOf(false, true)) {
            val primary = InterruptedException("outer shutdown interrupted")
            val ordinary = IllegalStateException("peer close failed")
            val fatal = object : VirtualMachineError("fatal cleanup") {}
            var closed = false
            val cleanup = DeploymentCleanup()

            cleanup.release { throw ordinary }
            cleanup.release { throw if (wrapped) ExecutionException(fatal) else fatal }
            cleanup.release { closed = true }

            val thrown = assertThrows(VirtualMachineError::class.java) { cleanup.finish(primary) }
            assertSame(fatal, thrown)
            assertArrayEquals(arrayOf<Throwable>(primary, ordinary), thrown.suppressed)
            assertTrue(closed)
            assertTrue(Thread.interrupted())
        }
    }
}
