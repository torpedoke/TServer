package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.MatchGeneration
import tserver.game.SessionId
import tserver.runtime.*

class LifecycleCountdownTest {
    private fun operation(id: Long = 1, target: SessionEndTarget = SessionEndTarget.CLOSE) = SessionEndOperation(
        id, SessionEndRequest(SessionId("room"), MatchGeneration(1), target, SessionEndReason.INFERRED_RESULT, 10),
        SessionEndState.PENDING,
    )

    @Test
    fun `announces initial and crossed milestones once using actual remaining time`() {
        val countdown = LifecycleCountdown()
        val op = operation()
        assertEquals("10 秒后将关闭并重新开放房间，请稍后重新连接。", countdown.observe(op, 10, PendingRoomTransition.RESTART))
        assertNull(countdown.observe(op, 10, PendingRoomTransition.RESTART))
        assertNull(countdown.observe(op, 8, PendingRoomTransition.RESTART))
        assertEquals("4 秒后将关闭并重新开放房间，请稍后重新连接。", countdown.observe(op, 4, PendingRoomTransition.RESTART))
        assertEquals("2 秒后将关闭并重新开放房间，请稍后重新连接。", countdown.observe(op, 2, PendingRoomTransition.RESTART))
        assertNull(countdown.observe(op, 0, PendingRoomTransition.RESTART))
        assertNull(countdown.observe(op.copy(state = SessionEndState.FAILED), 1, PendingRoomTransition.RESTART))
        assertEquals("5 秒后将关闭房间。", countdown.observe(operation(2), 5, PendingRoomTransition.CLOSE))
    }

    @Test
    fun `return initial notification remains with existing publisher but later milestones are shared`() {
        val countdown = LifecycleCountdown()
        val op = operation(target = SessionEndTarget.RETURN_TO_LOBBY)
        assertNull(countdown.observe(op, 10, null))
        assertEquals("5 秒后将返回战役室。", countdown.observe(op, 5, null))
        assertNull(countdown.observe(op, 5, null))
    }
}
