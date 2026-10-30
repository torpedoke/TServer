package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.OperationResult
import tserver.game.RejectReason

class RoomHostAsyncCloseTest {
    private class Room : HostedRoom {
        var done = false
        var pending = true
        var requests = 0
        var requested = false
        override fun open() = OperationResult.Accepted
        override fun close(): OperationResult {
            if (!requested) { requests++; requested = true }
            return if (done) OperationResult.Accepted else OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        }
        override fun isCloseConfirmed() = done
        override fun isClosePending() = pending
    }

    @Test fun `close is polled without reopening and pending shutdown completes once`() {
        val room = Room()
        val host = RoomHost { room }
        host.open()
        assertTrue(host.shutdown() is OperationResult.Rejected)
        assertEquals(HostState.CLOSING, host.state)
        assertTrue(host.open() is OperationResult.Rejected)
        repeat(3) { host.pollClose() }
        assertEquals(1, room.requests)
        room.done = true
        assertEquals(OperationResult.Accepted, host.pollClose())
        assertEquals(HostState.STOPPED, host.state)
        assertNull(host.room)
        assertNull(host.pollClose())
    }

    @Test fun `restart creates next room only after physical release`() {
        val old = Room()
        var creations = 0
        val host = RoomHost { creations++; if (creations == 1) old else Room() }
        host.open()
        host.restart()
        assertEquals(HostState.CLOSING, host.state)
        assertEquals(1, creations)
        old.done = true
        host.pollClose()
        assertEquals(HostState.OPEN, host.state)
        assertEquals(2, creations)
    }

    @Test fun `explicit retry gets a fresh close deadline`() {
        var now = 0L
        val room = Room()
        val host = RoomHost({ room }, { now }, 100)
        host.open()
        host.close()
        now = 101
        host.pollClose()
        assertEquals(HostState.CLEANUP_FAILED, host.state)
        host.close()
        assertEquals(HostState.CLOSING, host.state)
        now = 200
        host.pollClose()
        assertEquals(HostState.CLOSING, host.state)
        now = 202
        host.pollClose()
        assertEquals(HostState.CLEANUP_FAILED, host.state)
    }

    @Test fun `one close deadline spans polls and timed out resource is retained`() {
        var now = 0L
        val room = Room()
        val host = RoomHost({ room }, { now }, 100)
        host.open(); host.close()
        now = 99; host.pollClose()
        assertEquals(HostState.CLOSING, host.state)
        now = 101; host.pollClose()
        assertEquals(HostState.CLEANUP_FAILED, host.state)
        assertSame(room, host.room)
        assertTrue(host.open() is OperationResult.Rejected)
        assertNull(host.pollClose(), "超时后不自动重发")
        room.done = true
        assertEquals(OperationResult.Accepted, host.close(), "显式重试可完成已结束的清理")
    }
}
