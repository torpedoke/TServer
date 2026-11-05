package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import java.lang.reflect.InvocationTargetException

class Official115StartAttemptsTest {
    @Test fun loadingIsNotRunningAndFailureIsTerminalUntilEngineReplacement() {
        val lifecycle = Official115StartAttempts()
        val attempt = lifecycle.begin(MatchGeneration(1), "bad-map.tmx")
        assertEquals(MatchStartState.LOADING, attempt.state)
        assertFalse(attempt.rebuildRequired)
        assertTrue(lifecycle.fail(attempt.attemptId, InvocationTargetException(IllegalArgumentException("Only orthogonal maps supported")),
            OperationFailureCode.START_LOAD_FAILED))
        val failed = requireNotNull(lifecycle.current)
        assertEquals(MatchStartState.FAILED, failed.state)
        assertTrue(failed.rebuildRequired)
        assertEquals("IllegalArgumentException: Only orthogonal maps supported", failed.failureReason)
        assertFalse(lifecycle.running(attempt.attemptId), "late success cannot repair a failed room")
        lifecycle.rejectedWithoutStart(attempt.attemptId)
        assertSame(failed, lifecycle.current)
        assertThrows(IllegalStateException::class.java) { lifecycle.returned() }
        assertThrows(IllegalStateException::class.java) { lifecycle.begin(MatchGeneration(2), "good.tmx") }
        assertEquals(MatchStartState.LOADING, Official115StartAttempts().begin(MatchGeneration(0), "good.tmx").state)
    }

    @Test fun rejectionAndConfirmedReturnAllowLaterAttemptsButStaleCallbacksDoNot() {
        val lifecycle = Official115StartAttempts()
        val rejected = lifecycle.begin(MatchGeneration(1), "map")
        lifecycle.rejectedWithoutStart(rejected.attemptId)
        assertNull(lifecycle.current)
        val next = lifecycle.begin(MatchGeneration(1), "map")
        assertNotEquals(rejected.attemptId, next.attemptId)
        assertFalse(lifecycle.running(rejected.attemptId))
        assertFalse(lifecycle.fail(rejected.attemptId, Exception("late"), OperationFailureCode.START_LOAD_FAILED))
        assertTrue(lifecycle.running(next.attemptId))
        assertFalse(lifecycle.running(next.attemptId))
        assertFalse(lifecycle.fail(next.attemptId, Exception("duplicate"), OperationFailureCode.START_LOAD_FAILED))
        lifecycle.returned()
        assertNull(lifecycle.current)
        assertTrue(lifecycle.begin(MatchGeneration(3), "another").attemptId > next.attemptId)
    }

    @Test fun uncertainCallerCannotReopenWhileTheGameThreadCompletesLate() {
        val lifecycle = Official115StartAttempts()
        val first = lifecycle.begin(MatchGeneration(1), "map")
        lifecycle.uncertain(first.generation, java.util.concurrent.TimeoutException("caller timed out"))
        assertFalse(lifecycle.running(first.attemptId))
        assertTrue(lifecycle.current!!.rebuildRequired)
        assertThrows(IllegalStateException::class.java) { lifecycle.begin(MatchGeneration(2), "map") }
        val completed = Official115StartAttempts()
        val next = completed.begin(MatchGeneration(1), "map")
        assertTrue(completed.running(next.attemptId))
        completed.uncertain(next.generation, java.util.concurrent.TimeoutException("response lost"))
        assertEquals(MatchStartState.FAILED, completed.current!!.state)
        assertEquals(OperationFailureCode.START_EXECUTION_UNCERTAIN, completed.current!!.failureCode)
    }

    @Test fun failureSummaryIsBoundedAndSeparateFromNewOperationNoEffectProof() {
        val lifecycle = Official115StartAttempts()
        val attempt = lifecycle.begin(MatchGeneration(2), "x".repeat(2048))
        lifecycle.fail(attempt.attemptId, IllegalStateException("bad\nvalue\u0000" + "x".repeat(1000)),
            OperationFailureCode.START_EXECUTION_UNCERTAIN)
        val failure = requireNotNull(lifecycle.current)
        assertEquals(1024, failure.mapId?.length)
        assertEquals(512, failure.failureReason?.length)
        assertTrue(requireNotNull(failure.failureReason).none(Char::isISOControl))
        val blocked = failure.rebuildRejection()
        assertEquals(OperationFailureCode.START_FAILED_REBUILD_REQUIRED, blocked.detail?.code)
        assertEquals("true", blocked.detail?.context?.get(EXECUTION_NOT_STARTED))
        assertEquals("START_EXECUTION_UNCERTAIN", blocked.detail?.context?.get("failureCode"))
    }
}
