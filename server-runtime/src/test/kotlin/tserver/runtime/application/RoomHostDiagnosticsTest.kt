package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.application.*
import tserver.game.OperationResult
import tserver.room.*
import java.time.Instant

class RoomHostDiagnosticsTest {
    private class Room(val id: String) : ApplicationHostedRoom {
        var closed = false
        var diagnosticsAvailable = true
        val cached = RoomDiagnosticsSnapshot(
            RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId(id)),
            "OPEN", Instant.EPOCH, 1, null, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        override fun open() = OperationResult.Accepted
        override fun close(): OperationResult { closed = true; return OperationResult.Accepted }
        override fun isCloseConfirmed() = closed
        override fun roomSnapshot() = RoomSnapshot(RoomContext(id, 1), RoomState.LOBBY, emptyList())
        override fun roomDiagnostics() = cached.takeIf { diagnosticsAvailable }
        override fun returnToLobby(delaySeconds: Int) = OperationResult.Accepted
        override fun lifecycleOperation(): tserver.runtime.SessionEndOperation? = null
        override fun pollLifecycle(): tserver.runtime.SessionEndOperation? = null
    }

    @Test
    fun recreationPublishesNewInstanceWithoutRelabellingOldCache() {
        var next = 0
        val host = RoomHost { Room("instance-" + ++next) }
        val backend = RoomHostApplicationBackend("app", host)
        val operations = ApplicationOperations(backend)
        assertTrue(operations.roomDiagnostics().rooms.isEmpty())
        assertTrue(operations.snapshot().roomStates.isEmpty())
        host.open(); operations.publish()
        val oldState = operations.snapshot().roomStates.single()
        val old = operations.roomDiagnostics().rooms.single()
        assertSame(host.room!!.cached, old)
        assertEquals(old.room, oldState.ref)
        operations.publish()
        assertEquals(old.room, operations.snapshot().roomStates.single().ref)
        host.close(); operations.publish()
        assertTrue(operations.roomDiagnostics().rooms.isEmpty())
        assertTrue(operations.snapshot().roomStates.isEmpty())
        host.open(); operations.publish()
        val fresh = operations.roomDiagnostics().rooms.single()
        val freshState = operations.snapshot().roomStates.single()
        assertEquals(fresh.room, freshState.ref)
        assertNotEquals(oldState.ref, freshState.ref)
        assertEquals(old.room, oldState.ref)
        assertNotEquals(old.room, fresh.room)
        assertEquals("instance-1", old.room.instance.value)
        assertEquals("instance-2", fresh.room.instance.value)
        operations.close(); host.close()
    }

    @Test
    fun firstRealPublicationReplacesTheLegacyFallbackInBothViews() {
        val host = RoomHost { Room("real-instance").apply { diagnosticsAvailable = false } }
        val backend = RoomHostApplicationBackend("legacy-fallback", host)
        val operations = ApplicationOperations(backend)
        host.open(); operations.publish()
        val fallback = operations.snapshot().roomStates.single().ref
        assertEquals("legacy-fallback", fallback.server.server.value)
        assertSame(RoomDiagnosticsReport.Unsupported, operations.roomDiagnostics())
        host.room!!.diagnosticsAvailable = true
        operations.publish()
        val real = operations.roomDiagnostics().rooms.single().room
        assertEquals("real-instance", real.instance.value)
        assertNotEquals(fallback, real)
        assertEquals(real, operations.snapshot().roomStates.single().ref)
        operations.close(); host.close()
    }

    @Test
    fun hostedRoomsWithoutDiagnosticsAreExplicitlyUnsupported() {
        val host = RoomHost { object : ApplicationHostedRoom {
            override fun open() = OperationResult.Accepted
            override fun close() = OperationResult.Accepted
            override fun isCloseConfirmed() = true
            override fun roomSnapshot(): RoomSnapshot? = null
            override fun returnToLobby(delaySeconds: Int) = OperationResult.Accepted
            override fun lifecycleOperation(): tserver.runtime.SessionEndOperation? = null
            override fun pollLifecycle(): tserver.runtime.SessionEndOperation? = null
        } }
        val backend = RoomHostApplicationBackend("legacy", host)
        host.open()
        assertSame(RoomDiagnosticsReport.Unsupported, backend.roomDiagnostics())
        val fallback = backend.snapshot().roomStates.single().ref
        assertEquals("legacy", fallback.server.server.value)
        assertEquals(fallback, backend.snapshot().roomStates.single().ref)
        host.close()
        assertEquals(DiagnosticsAvailability.AVAILABLE, backend.roomDiagnostics().availability)
        assertTrue(backend.roomDiagnostics().rooms.isEmpty())
    }
}
