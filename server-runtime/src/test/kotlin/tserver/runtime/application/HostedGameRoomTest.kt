package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.OperationResult
import tserver.api.application.RoomState
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class HostedGameRoomTest {
    @Test
    fun `injected room orchestrates open publish and confirmed cleanup without official implementation`() {
        val game = FakeGame()
        var opened = 0
        val announcementChanges = mutableListOf<Boolean>()
        val room = HostedGameRoom(GameSession(game.ports()), null, null,
            onOpened = { opened++ }, setReturnAnnouncementsManaged = { announcementChanges += it })
        val host = RoomHost { room }
        assertEquals(OperationResult.Accepted, host.open())
        assertEquals(1, opened)
        assertEquals(RoomState.LOBBY, room.roomSnapshot()?.state)
        room.step()
        assertEquals(OperationResult.Accepted, host.close())
        assertTrue(room.isCloseConfirmed())
        assertNull(host.room)
        assertEquals(listOf(false), announcementChanges)
    }

    @Test
    fun `injected startup failure cleans the same room and does not publish open state`() {
        val game = FakeGame()
        val room = HostedGameRoom(GameSession(game.ports()), null, null, onOpened = { error("startup view failed") })
        val host = RoomHost { room }
        assertTrue(host.open() is OperationResult.Rejected)
        assertEquals(HostState.CLOSED, host.state)
        assertNull(host.room)
        assertTrue(room.isCloseConfirmed())
    }
}
