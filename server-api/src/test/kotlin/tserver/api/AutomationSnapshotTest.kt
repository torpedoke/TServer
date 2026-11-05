package tserver.api

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AutomationSnapshotTest {
    private val scope = MessageScope("session", "instance", 1, RoomPhase.LOBBY)
    private val players = listOf(AutomationPlayer("host", 0, true, true, false, false))

    @Test
    fun `controller defaults to null and sync count defaults to zero`() {
        val snapshot = AutomationSnapshot(scope, players)
        assertNull(snapshot.controller)
        assertEquals(0, snapshot.syncPending)
        val syncing = AutomationSnapshot(scope, players, syncPending = 2)
        assertNull(syncing.controller)
        assertEquals(2, syncing.syncPending)
    }

    @Test
    fun `copy and destructuring preserve all five snapshot facts`() {
        val start = RoomStartAttempt(1, 1, RoomStartState.LOADING)
        val snapshot = AutomationSnapshot(scope, players, controller = "host", syncPending = 2, startAttempt = start)
        val copied = snapshot.copy()
        assertNotSame(snapshot, copied)
        assertEquals(snapshot, copied)
        assertEquals(snapshot.hashCode(), copied.hashCode())
        val (actualScope, actualPlayers, controller, syncPending, startAttempt) = copied
        assertEquals(start, startAttempt)
        assertEquals(scope, actualScope)
        assertEquals(players, actualPlayers)
        assertEquals("host", controller)
        assertEquals(2, syncPending)
        val withoutController = snapshot.copy(controller = null)
        assertNull(withoutController.controller)
        assertEquals(2, withoutController.syncPending)
        assertEquals("host", snapshot.controller)
    }

    @Test
    fun `sync count participates in equality hashing and text`() {
        val syncing = AutomationSnapshot(scope, players, controller = "host", syncPending = 2)
        val ready = syncing.copy(syncPending = 0)
        assertNotEquals(syncing, ready)
        assertNotEquals(syncing.hashCode(), ready.hashCode())
        assertTrue(syncing.toString().contains("syncPending=2"))
        assertTrue(ready.toString().contains("syncPending=0"))
        assertEquals(2, syncing.syncPending, "copy must not mutate the source fact")
        assertEquals(0, ready.syncPending)
        assertEquals("host", ready.controller)
    }

    @Test
    fun `constructor rejects negative sync counts`() {
        for (count in listOf(-1, Int.MIN_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                AutomationSnapshot(scope, players, controller = "host", syncPending = count)
            }
        }
    }

    @Test
    fun `copy cannot create a negative sync count`() {
        val snapshot = AutomationSnapshot(scope, players, controller = "host", syncPending = 2)
        for (count in listOf(-1, Int.MIN_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { snapshot.copy(syncPending = count) }
        }
        assertEquals(2, snapshot.syncPending)
        assertEquals(0, snapshot.copy(syncPending = 0).syncPending)
        assertEquals(3, snapshot.copy(syncPending = 3).syncPending)
    }
}
