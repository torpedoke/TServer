package tserver.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.*
import java.time.Duration

class SessionLifecycleTest {
    @Test
    fun `official countdown extends confirmation deadline and duplicate requests do not restart it`() {
        val host = Host()
        var now = 0L
        val lifecycle = SessionLifecycle(host, Duration.ofSeconds(30)) { now }
        val request = host.request(SessionEndTarget.RETURN_TO_LOBBY).copy(returnDelaySeconds = 60)
        assertEquals(OperationResult.Accepted, lifecycle.request(request))
        assertEquals(60, host.lastReturnDelay)
        now = Duration.ofSeconds(40).toNanos()
        assertEquals(SessionEndState.PENDING, lifecycle.poll()!!.state)
        assertEquals(OperationResult.Accepted, lifecycle.request(request))
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), lifecycle.request(request.copy(returnDelaySeconds = 0)))
        assertEquals(1, host.returnCalls)
        now = Duration.ofSeconds(90).toNanos()
        assertEquals(SessionEndFailure.TIMED_OUT, lifecycle.poll()!!.failure)
    }

    @Test
    fun `invalid delays never reach official host or replace lifecycle operation`() {
        val host = Host()
        val lifecycle = SessionLifecycle(host)
        for (target in SessionEndTarget.entries) for (delay in listOf(-1, 3601, Int.MAX_VALUE)) {
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT),
                lifecycle.request(host.request(target).copy(returnDelaySeconds = delay)))
        }
        assertEquals(0, host.returnCalls)
        assertEquals(0, host.closeCalls)
        assertEquals(null, lifecycle.status())
    }

    @Test
    fun `delayed close submits destroy once after the configured countdown`() {
        val host = Host()
        var now = 0L
        val lifecycle = SessionLifecycle(host, Duration.ofSeconds(30)) { now }
        val request = host.request(SessionEndTarget.CLOSE).copy(returnDelaySeconds = 5)
        assertEquals(OperationResult.Accepted, lifecycle.request(request))
        assertEquals(SessionEndState.PENDING, lifecycle.status()?.state)
        assertTrue(lifecycle.blocksMutations())

        now = Duration.ofSeconds(4).toNanos()
        assertEquals(SessionEndState.PENDING, lifecycle.poll()?.state)
        assertEquals(0, host.closeCalls)
        assertEquals(OperationResult.Accepted, lifecycle.request(request))
        assertEquals(0, host.closeCalls)

        now = Duration.ofSeconds(5).toNanos()
        assertEquals(SessionEndState.COMPLETED, lifecycle.poll()?.state)
        assertEquals(1, host.closeCalls)
        assertEquals(EnginePhase.DESTROYED, host.phase)
    }

    @Test
    fun `accepted return waits for lobby and a new generation without resending`() {
        val host = Host()
        val lifecycle = SessionLifecycle(host)
        val request = host.request(SessionEndTarget.RETURN_TO_LOBBY)
        assertEquals(OperationResult.Accepted, lifecycle.request(request))
        assertTrue(lifecycle.blocksMutations())
        assertEquals(OperationResult.Accepted, lifecycle.request(request))
        assertEquals(1, host.returnCalls)
        host.phase = EnginePhase.LOBBY
        assertEquals(SessionEndState.PENDING, lifecycle.poll()?.state)
        host.generation = MatchGeneration(2)
        assertEquals(SessionEndState.COMPLETED, lifecycle.poll()?.state)
        assertFalse(lifecycle.blocksMutations())
    }

    @Test
    fun `timeout remains blocked and only explicit close invokes cleanup`() {
        val host = Host()
        var now = 0L
        val lifecycle = SessionLifecycle(host, Duration.ofSeconds(1)) { now }
        val request = host.request(SessionEndTarget.RETURN_TO_LOBBY)
        lifecycle.request(request)
        now = 1_000_000_000L
        assertEquals(SessionEndFailure.TIMED_OUT, lifecycle.poll()?.failure)
        assertTrue(lifecycle.blocksMutations())
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), lifecycle.request(request))
        assertEquals(1, host.returnCalls)
        assertEquals(0, host.closeCalls)
        assertEquals(OperationResult.Accepted, lifecycle.request(host.request(SessionEndTarget.CLOSE)))
        assertEquals(SessionEndState.COMPLETED, lifecycle.status()?.state)
        assertFalse(lifecycle.blocksMutations())
    }

    @Test
    fun `destroyed phase cannot hide a cleanup failure and close can be retried`() {
        val host = Host().apply { rejectClose = true }
        val lifecycle = SessionLifecycle(host)
        assertEquals(OperationResult.Rejected(RejectReason.RELEASE_FAILED),
            lifecycle.request(host.request(SessionEndTarget.CLOSE)))
        assertEquals(EnginePhase.DESTROYED, host.phase)
        assertEquals(SessionEndState.FAILED, lifecycle.poll()?.state)
        host.rejectClose = false
        assertEquals(OperationResult.Accepted, lifecycle.request(host.request(SessionEndTarget.CLOSE)))
        assertEquals(2, host.closeCalls)
        lifecycle.request(host.request(SessionEndTarget.CLOSE))
        assertEquals(2, host.closeCalls)
    }

    @Test
    fun `stale requests never reach host and unexpected generation cannot complete return`() {
        val host = Host()
        val lifecycle = SessionLifecycle(host)
        val request = host.request(SessionEndTarget.RETURN_TO_LOBBY)
        assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION),
            lifecycle.request(request.copy(sessionId = SessionId("other"))))
        assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION),
            lifecycle.request(request.copy(generation = MatchGeneration(0))))
        assertEquals(0, host.returnCalls)
        lifecycle.request(request)
        host.generation = MatchGeneration(2)
        assertEquals(SessionEndFailure.CONTEXT_CHANGED, lifecycle.poll()?.failure)
        assertTrue(lifecycle.blocksMutations())
    }

    @Test
    fun `unsupported return leaves session usable but pending return blocks lockstep`() {
        val fake = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val host = Host().apply { rejectReturn = true }
        val session = GameSession(fake.ports().copy(lifecycle = host))
        assertEquals(OperationResult.Rejected(RejectReason.UNSUPPORTED), session.returnToLobby())
        val command = LockstepCommand(host.generation, "test", emptyMap(), null)
        assertTrue(session.submit(command) is Submission.Queued)
        host.rejectReturn = false
        session.returnToLobby()
        val submission = session.submit(command)
        assertEquals(Submission.Rejected(RejectReason.INVALID_STATE), submission)
        assertEquals(1, fake.submitCalls)
    }

    private class Host : HostLifecycle {
        var phase = EnginePhase.IN_MATCH
        var generation = MatchGeneration(1)
        var returnCalls = 0
        var lastReturnDelay: Int? = null
        var closeCalls = 0
        var rejectClose = false
        var rejectReturn = false
        override fun report() = EngineReport(phase, SessionId("test"), generation, 10)
        fun request(target: SessionEndTarget) = SessionEndRequest(report().sessionId, generation,
            target, SessionEndReason.ADMINISTRATIVE)
        override fun load() = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun openLobby() = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun startMatch() = OperationResult.Rejected(RejectReason.UNSUPPORTED)
        override fun returnToLobby(delaySeconds: Int): OperationResult {
            returnCalls++
            lastReturnDelay = delaySeconds
            return if (rejectReturn) OperationResult.Rejected(RejectReason.UNSUPPORTED) else OperationResult.Accepted
        }
        override fun destroy(): OperationResult {
            closeCalls++
            phase = EnginePhase.DESTROYED
            return if (rejectClose) OperationResult.Rejected(RejectReason.RELEASE_FAILED) else OperationResult.Accepted
        }
    }
}
