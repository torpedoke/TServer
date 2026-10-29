package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.time.Duration

class LocalRoomDirectoryTest {
    @Test fun `old lease cannot revive or remove rebuilt room`() {
        val directory = LocalRoomDirectory()
        val old = descriptor(roomRef("old"))
        val fresh = descriptor(roomRef("new"))
        val oldLease = directory.register(old, Duration.ofSeconds(10)).value()
        directory.register(fresh, Duration.ofSeconds(10))
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), oldLease.refresh(old, 100))
        oldLease.close()
        assertNull(directory.find(old.ref))
        assertSame(fresh, directory.find(fresh.ref))
    }

    @Test fun `stale sequence does not renew directory ttl`() {
        var now = 0L
        val directory = LocalRoomDirectory(nanoTime = { now })
        val room = descriptor()
        val lease = directory.register(room, Duration.ofSeconds(1)).value()
        lease.refresh(room, 1)
        now = Duration.ofMillis(900).toNanos()
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), lease.refresh(room, 1))
        now = Duration.ofSeconds(1).toNanos()
        assertTrue(directory.rooms().isEmpty())
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), lease.refresh(room, 2))
    }

    @Test fun `pool selection prefers fuller lobby but excludes started incompatible and full rooms`() {
        val directory = LocalRoomDirectory()
        listOf(descriptor(roomRef("empty"), "empty"), descriptor(roomRef("fuller"), "fuller", occupied = 2),
            descriptor(roomRef("full"), "full", occupied = 4),
            descriptor(roomRef("playing"), "playing", occupied = 3, phase = GamePhase.IN_MATCH),
            descriptor(roomRef("mods"), "mods", occupied = 3, compatibility = CompatibilityKey("official115", "mod")))
            .forEach { directory.register(it, Duration.ofSeconds(10)) }
        val selector = DirectoryTargetSelector(directory)
        val route = RouteRequest(JoinTarget.Pool(PoolRef(testServer.cluster, PoolId("public"))), testCompatibility)
        assertEquals(SelectedTarget.Managed(roomRef("fuller")), selector.select(route).result().value())
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), selector.select(
            RouteRequest(JoinTarget.Room(roomRef("playing")), testCompatibility)).result())
    }

    @Test fun `one runtime instance cannot be registered under two configurations`() {
        val directory = LocalRoomDirectory()
        directory.register(descriptor(), Duration.ofSeconds(10))
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT),
            directory.register(descriptor(specId = "other"), Duration.ofSeconds(10)))
        assertEquals(1, directory.rooms().size)
    }
}
