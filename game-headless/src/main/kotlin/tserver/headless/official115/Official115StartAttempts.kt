package tserver.headless.official115

import tserver.game.*
import java.lang.reflect.InvocationTargetException

/** Small instance-local state machine. No callbacks, engine references or automatic retry. */
internal class Official115StartAttempts {
    @Volatile var current: MatchStartAttempt? = null
        private set
    private var sequence = 0L

    @Synchronized fun begin(generation: MatchGeneration, mapId: String): MatchStartAttempt {
        check(current?.state != MatchStartState.LOADING && current?.rebuildRequired != true)
        return MatchStartAttempt(++sequence, generation, MatchStartState.LOADING, clean(mapId, 1024)).also { current = it }
    }

    @Synchronized fun running(attemptId: Long): Boolean {
        val before = current?.takeIf { it.attemptId == attemptId && it.state == MatchStartState.LOADING } ?: return false
        current = before.copy(state = MatchStartState.RUNNING)
        return true
    }

    @Synchronized fun fail(attemptId: Long, error: Throwable, code: OperationFailureCode): Boolean {
        val before = current?.takeIf { it.attemptId == attemptId && it.state == MatchStartState.LOADING } ?: return false
        var cause = error
        repeat(8) { if (cause is InvocationTargetException) cause = cause.cause ?: cause }
        val reason = clean(cause.javaClass.simpleName + ": " + (cause.message ?: "no detail"), 512)
        current = before.copy(state = MatchStartState.FAILED, failureCode = code, failureReason = reason, rebuildRequired = true)
        return true
    }

    /** A caller timed out/failed around the native boundary; even RUNNING cannot prove the caller's outcome. */
    @Synchronized fun uncertain(generation: MatchGeneration, error: Throwable): MatchStartAttempt {
        val before = current
        if (before?.rebuildRequired == true || before != null && before.generation != generation) return before
        var cause = error
        repeat(8) { if (cause is InvocationTargetException) cause = cause.cause ?: cause }
        val failed = MatchStartAttempt(before?.attemptId ?: ++sequence, generation, MatchStartState.FAILED,
            before?.mapId, OperationFailureCode.START_EXECUTION_UNCERTAIN,
            clean(cause.javaClass.simpleName + ": " + (cause.message ?: "no detail"), 512))
        current = failed
        return failed
    }

    /** Only a positively rejected, never-loaded attempt may disappear; retain all failure evidence. */
    @Synchronized fun rejectedWithoutStart(attemptId: Long) {
        if (current?.attemptId == attemptId && current?.state == MatchStartState.LOADING) current = null
    }

    /** Only the successful native return/reset path calls this. A failed start is never reset in place. */
    @Synchronized fun returned() {
        check(current?.rebuildRequired != true) { "Failed start requires engine replacement" }
        current = null
    }

    private fun clean(value: String, limit: Int) = value.take(limit).map { if (it.isISOControl()) ' ' else it }.joinToString("")
}
