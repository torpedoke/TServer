package tserver.runtime.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.game.OperationResult.Rejected
import tserver.game.RejectReason

class RoomHostTest {
    @Test
    fun `initial state is closed with zero revision`() {
        val fixture = Fixture()
        assertEquals(HostState.CLOSED, fixture.host.state)
        assertEquals(0L, fixture.host.revision)
        assertNull(fixture.host.room)
        assertEquals(0, fixture.createCount)
    }

    @Test
    fun `open creates the room before opening it`() {
        val fixture = Fixture()
        assertEquals(Accepted, fixture.host.open())
        assertEquals(HostState.OPEN, fixture.host.state)
        val room = requireNotNull(fixture.host.room)
        assertSame(fixture.rooms.single(), room)
        assertEquals(1, room.openCount)
        assertEquals(listOf("create:room1", "open:room1"), fixture.log)
        // 创建实例与进入 OPEN 各推进一次。
        assertEquals(2L, fixture.host.revision)
    }

    @Test
    fun `open while open is rejected without creating another room`() {
        val fixture = Fixture()
        fixture.host.open()
        val room = requireNotNull(fixture.host.room)
        assertEquals(Rejected(RejectReason.INVALID_STATE), fixture.host.open())
        assertEquals(1, fixture.createCount)
        assertEquals(1, room.openCount)
        assertEquals(2L, fixture.host.revision)
    }

    @Test
    fun `confirmed close releases the room and reopen creates a new instance`() {
        val fixture = Fixture()
        fixture.host.open()
        val first = requireNotNull(fixture.host.room)
        assertEquals(Accepted, fixture.host.close())
        assertEquals(HostState.CLOSED, fixture.host.state)
        assertNull(fixture.host.room)
        assertEquals(1, first.closeCount)
        val revisionAfterClose = fixture.host.revision
        assertEquals(3L, revisionAfterClose)

        assertEquals(Accepted, fixture.host.open())
        val second = requireNotNull(fixture.host.room)
        assertNotSame(first, second)
        // 已销毁的旧对象绝不再 open。
        assertEquals(1, first.openCount)
        assertEquals(1, second.openCount)
        assertEquals(5L, fixture.host.revision)
    }

    @Test
    fun `rejected close keeps the instance for explicit retry`() {
        val fixture = Fixture()
        fixture.configure = { closeResult = { Rejected(RejectReason.RELEASE_FAILED) } }
        fixture.host.open()
        val room = requireNotNull(fixture.host.room)

        assertEquals(Rejected(RejectReason.RELEASE_FAILED), fixture.host.close())
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        assertSame(room, fixture.host.room)
        val failedRevision = fixture.host.revision

        // 残留实例期间不得创建新房，open 直接拒绝。
        assertEquals(Rejected(RejectReason.INVALID_STATE), fixture.host.open())
        assertEquals(1, fixture.createCount)
        assertEquals(failedRevision, fixture.host.revision)

        room.closeResult = { Accepted }
        assertEquals(Accepted, fixture.host.close())
        assertEquals(HostState.CLOSED, fixture.host.state)
        assertNull(fixture.host.room)
        assertEquals(2, room.closeCount)
        assertTrue(fixture.host.revision > failedRevision)
    }

    @Test
    fun `accepted close without confirmation must not release the room`() {
        val fixture = Fixture()
        fixture.configure = { confirmed = false }
        fixture.host.open()
        val room = requireNotNull(fixture.host.room)

        assertEquals(Rejected(RejectReason.RELEASE_FAILED), fixture.host.close())
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        assertSame(room, fixture.host.room)
        assertEquals(1, room.closeCount)
    }

    @Test
    fun `restart replaces the room object only after confirmed close`() {
        val fixture = Fixture()
        fixture.host.open()
        val first = requireNotNull(fixture.host.room)

        assertEquals(Accepted, fixture.host.restart())
        val second = requireNotNull(fixture.host.room)
        assertNotSame(first, second)
        assertEquals(HostState.OPEN, fixture.host.state)
        assertEquals(1, first.openCount)
        assertEquals(1, first.closeCount)
        assertEquals(1, second.openCount)
        assertEquals(
            listOf(
                "create:room1", "open:room1",
                "close:room1", "confirmed:room1",
                "create:room2", "open:room2",
            ),
            fixture.log,
        )
    }

    @Test
    fun `restart from closed opens the first room`() {
        val fixture = Fixture()
        assertEquals(Accepted, fixture.host.restart())
        assertEquals(HostState.OPEN, fixture.host.state)
        assertEquals(1, fixture.createCount)
        assertEquals(1, requireNotNull(fixture.host.room).openCount)
    }

    @Test
    fun `restart must not create a new room when close fails`() {
        val fixture = Fixture()
        fixture.configure = { closeResult = { Rejected(RejectReason.RELEASE_FAILED) } }
        fixture.host.open()
        val first = requireNotNull(fixture.host.room)

        assertEquals(Rejected(RejectReason.RELEASE_FAILED), fixture.host.restart())
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        assertSame(first, fixture.host.room)
        assertEquals(1, fixture.createCount)
        assertEquals(1, first.openCount)
    }

    @Test
    fun `restart must not create a new room when close is unconfirmed`() {
        val fixture = Fixture()
        fixture.configure = { confirmed = false }
        fixture.host.open()
        val first = requireNotNull(fixture.host.room)

        assertEquals(Rejected(RejectReason.RELEASE_FAILED), fixture.host.restart())
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        assertSame(first, fixture.host.room)
        assertEquals(1, fixture.createCount)
        // 首次失败后重试 restart 仍未确认，revision 不应因为幂等失败而变化。
        val revisionAfterFirstFailure = fixture.host.revision
        assertEquals(Rejected(RejectReason.RELEASE_FAILED), fixture.host.restart())
        assertEquals(revisionAfterFirstFailure, fixture.host.revision)
        assertEquals(1, fixture.createCount)
    }

    @Test
    fun `restart retries close on a retained cleanup failure`() {
        val fixture = Fixture()
        fixture.configure = { closeResult = { Rejected(RejectReason.RELEASE_FAILED) } }
        fixture.host.open()
        val first = requireNotNull(fixture.host.room)
        assertEquals(Rejected(RejectReason.RELEASE_FAILED), fixture.host.close())
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)

        first.closeResult = { Accepted }
        assertEquals(Accepted, fixture.host.restart())
        val second = requireNotNull(fixture.host.room)
        assertNotSame(first, second)
        assertEquals(HostState.OPEN, fixture.host.state)
        assertEquals(2, first.closeCount)
        assertEquals(2, fixture.createCount)
    }

    @Test
    fun `rejected open cleans up once and reports open failure`() {
        val fixture = Fixture()
        fixture.configure = { openResult = { Rejected(RejectReason.INVALID_CONFIGURATION) } }

        assertEquals(Rejected(RejectReason.OPEN_FAILED), fixture.host.open())
        assertEquals(HostState.CLOSED, fixture.host.state)
        assertNull(fixture.host.room)
        val room = fixture.rooms.single()
        assertEquals(1, room.openCount)
        assertEquals(1, room.closeCount)
        assertEquals(listOf("create:room1", "open:room1", "close:room1", "confirmed:room1"), fixture.log)
    }

    @Test
    fun `failed open cleanup failure keeps the instance and blocks new creation`() {
        val fixture = Fixture()
        fixture.configure = {
            openResult = { Rejected(RejectReason.INVALID_CONFIGURATION) }
            closeResult = { Rejected(RejectReason.RELEASE_FAILED) }
        }

        assertEquals(Rejected(RejectReason.OPEN_FAILED), fixture.host.open())
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        val room = requireNotNull(fixture.host.room)
        assertSame(fixture.rooms.single(), room)
        assertEquals(1, room.closeCount)

        assertEquals(Rejected(RejectReason.INVALID_STATE), fixture.host.open())
        assertEquals(1, fixture.createCount)
    }

    @Test
    fun `open exception is converted to a failure and cleaned up`() {
        val fixture = Fixture()
        fixture.configure = { openResult = { throw IllegalStateException("open boom") } }

        assertEquals(Rejected(RejectReason.OPEN_FAILED), fixture.host.open())
        assertEquals(HostState.CLOSED, fixture.host.state)
        assertNull(fixture.host.room)
        assertEquals(1, fixture.rooms.single().closeCount)
        assertEquals(1, fixture.rooms.single().openCount)
    }

    @Test
    fun `close exception marks cleanup failed and can be retried`() {
        val fixture = Fixture()
        fixture.configure = { closeResult = { throw IllegalStateException("close boom") } }
        fixture.host.open()
        val room = requireNotNull(fixture.host.room)

        assertEquals(Rejected(RejectReason.RELEASE_FAILED), fixture.host.close())
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        assertSame(room, fixture.host.room)

        room.closeResult = { Accepted }
        assertEquals(Accepted, fixture.host.close())
        assertEquals(HostState.CLOSED, fixture.host.state)
        assertNull(fixture.host.room)
    }

    @Test
    fun `interrupted open restores the interrupt flag`() {
        val fixture = Fixture()
        fixture.configure = { openResult = { throw InterruptedException("open interrupted") } }
        try {
            assertEquals(Rejected(RejectReason.OPEN_FAILED), fixture.host.open())
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(HostState.CLOSED, fixture.host.state)
        } finally {
            // 清掉中断标记，避免影响同一线程上的后续测试。
            Thread.interrupted()
        }
    }

    @Test
    fun `create exception leaves the host closed without a cleanup attempt`() {
        val fixture = Fixture()
        fixture.createError = IllegalStateException("create boom")

        assertEquals(Rejected(RejectReason.OPEN_FAILED), fixture.host.open())
        assertEquals(HostState.CLOSED, fixture.host.state)
        assertNull(fixture.host.room)
        assertEquals(0L, fixture.host.revision)
        assertEquals(0, fixture.rooms.size)
    }

    @Test
    fun `virtual machine error from open is propagated and not swallowed`() {
        val fixture = Fixture()
        fixture.configure = { openResult = { throw FakeVirtualMachineError() } }

        assertThrows(FakeVirtualMachineError::class.java) { fixture.host.open() }
        // 系统级错误不自动清理，但边界要明确：保留实例，等待显式处理。
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        val room = requireNotNull(fixture.host.room)
        assertEquals(1, room.openCount)
        assertEquals(0, room.closeCount)
    }

    @Test
    fun `shutdown closes the room and rejects further lifecycle calls`() {
        val fixture = Fixture()
        fixture.host.open()
        val room = requireNotNull(fixture.host.room)

        assertEquals(Accepted, fixture.host.shutdown())
        assertEquals(HostState.STOPPED, fixture.host.state)
        assertNull(fixture.host.room)
        assertEquals(1, room.closeCount)
        val revisionAfterStop = fixture.host.revision

        // shutdown / close 在 STOPPED 下幂等，revision 不变。
        assertEquals(Accepted, fixture.host.shutdown())
        assertEquals(Accepted, fixture.host.close())
        assertEquals(revisionAfterStop, fixture.host.revision)
        assertEquals(1, room.closeCount)

        assertEquals(Rejected(RejectReason.INVALID_STATE), fixture.host.open())
        assertEquals(Rejected(RejectReason.INVALID_STATE), fixture.host.restart())
        assertEquals(1, fixture.createCount)
    }

    @Test
    fun `shutdown from closed still reaches stopped`() {
        val fixture = Fixture()
        assertEquals(Accepted, fixture.host.shutdown())
        assertEquals(HostState.STOPPED, fixture.host.state)
        assertNull(fixture.host.room)
        assertEquals(1L, fixture.host.revision)
    }

    @Test
    fun `failed shutdown keeps the room and can be retried`() {
        val fixture = Fixture()
        fixture.configure = { closeResult = { Rejected(RejectReason.RELEASE_FAILED) } }
        fixture.host.open()
        val room = requireNotNull(fixture.host.room)

        assertEquals(Rejected(RejectReason.RELEASE_FAILED), fixture.host.shutdown())
        assertEquals(HostState.CLEANUP_FAILED, fixture.host.state)
        assertSame(room, fixture.host.room)

        room.closeResult = { Accepted }
        assertEquals(Accepted, fixture.host.shutdown())
        assertEquals(HostState.STOPPED, fixture.host.state)
        assertNull(fixture.host.room)
        assertEquals(2, room.closeCount)
    }

    @Test
    fun `close on closed is idempotent without touching the factory`() {
        val fixture = Fixture()
        assertEquals(Accepted, fixture.host.close())
        assertEquals(HostState.CLOSED, fixture.host.state)
        assertEquals(0L, fixture.host.revision)
        assertEquals(0, fixture.createCount)
        assertEquals(emptyList<String>(), fixture.log)
    }

    @Test
    fun `a destroyed room object is never opened again`() {
        val fixture = Fixture()
        fixture.configure = {
            if (fixture.rooms.isEmpty()) openResult = { Rejected(RejectReason.OPEN_FAILED) }
        }

        assertEquals(Rejected(RejectReason.OPEN_FAILED), fixture.host.open())
        assertEquals(HostState.CLOSED, fixture.host.state)
        val abandoned = fixture.rooms.single()
        assertEquals(1, abandoned.openCount)
        assertEquals(1, abandoned.closeCount)

        assertEquals(Accepted, fixture.host.open())
        val active = requireNotNull(fixture.host.room)
        assertNotSame(abandoned, active)
        assertEquals(1, abandoned.openCount)
        assertEquals(1, active.openCount)
        assertEquals(2, fixture.createCount)
    }
}

/** 记录工厂创建顺序与房间调用顺序；测试通过 [configure] 定制每个新实例的行为。 */
private class Fixture {
    val log = mutableListOf<String>()
    val rooms = mutableListOf<FakeRoom>()
    var createCount = 0
    var createError: Exception? = null
    var configure: FakeRoom.() -> Unit = {}

    val host = RoomHost {
        createCount += 1
        createError?.let { error ->
            log += "create:error"
            throw error
        }
        val room = FakeRoom("room$createCount", log)
        room.configure()
        rooms += room
        log += "create:${room.name}"
        room
    }
}

private class FakeRoom(val name: String, private val log: MutableList<String>) : HostedRoom {
    var openCount = 0
        private set
    var closeCount = 0
        private set
    var openResult: () -> OperationResult = { Accepted }
    var closeResult: () -> OperationResult = { Accepted }
    var confirmed = true

    override fun open(): OperationResult {
        openCount += 1
        log += "open:$name"
        return openResult()
    }

    override fun close(): OperationResult {
        closeCount += 1
        log += "close:$name"
        return closeResult()
    }

    override fun isCloseConfirmed(): Boolean {
        log += "confirmed:$name"
        return confirmed
    }
}

/** [VirtualMachineError] 是抽象类；用它验证系统级错误不会被转成普通失败。 */
private class FakeVirtualMachineError : VirtualMachineError("vm boom")
