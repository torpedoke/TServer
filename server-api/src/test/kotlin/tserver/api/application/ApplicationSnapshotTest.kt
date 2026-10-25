package tserver.api.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ApplicationSnapshotTest {
    @Test
    fun `published room roster cannot change when the producer reuses its list`() {
        val player = RoomPlayer("connection-1", 1, "player", true, false)
        val source = mutableListOf(player)
        val room = RoomSnapshot(RoomContext("room-1", 1), RoomState.LOBBY, source)
        val snapshot = ApplicationSnapshot(HostContext("worker-1", 2), ApplicationState.READY, room)
        source.clear()
        assertEquals(listOf(player), snapshot.room!!.players)
        assertThrows(UnsupportedOperationException::class.java) {
            (snapshot.room.players as MutableList<RoomPlayer>).clear()
        }
    }
}
