package tserver.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Duration

class RoomContractTest {
    @Test fun `redirect endpoint rejects injected routing syntax and redacts bearer query`() {
        listOf("host:123", "host/path", "host\nname", "-host", "host..name", "host name").forEach { host ->
            assertThrows(IllegalArgumentException::class.java) { RedirectEndpoint(host, 5123) }
        }
        assertThrows(IllegalArgumentException::class.java) { RedirectEndpoint("localhost", 0) }
        assertThrows(IllegalArgumentException::class.java) { RedirectEndpoint("localhost", 5123, "foo/bar") }
        val endpoint = RedirectEndpoint("game.example.com", 5123, "secret_token")
        assertEquals("game.example.com:5123/secret_token", endpoint.wireAddress())
        assertFalse(endpoint.toString().contains("secret_token"))
        assertFalse(HandoffToken("secret_token").toString().contains("secret_token"))
    }

    @Test fun `descriptor and server report defensively copy collections`() {
        val server = ServerRef(ClusterId("cluster"), ServerId("server"))
        val caps = mutableSetOf(RoomCapability.BATTLEROOM)
        val descriptor = RoomDescriptor(RoomRef(server, RoomInstanceId("room")),
            EntryRoomSpec(RoomSpecId("entry"), CompatibilityKey("115", "vanilla"), EntryMode.LOBBY),
            RoomLifecycle.READY, null, AdmissionMode.OPEN, RoomCapacity(10, 0, 0), null, caps)
        caps.clear()
        assertEquals(setOf(RoomCapability.BATTLEROOM), descriptor.capabilities)
        val rooms = mutableListOf(descriptor)
        val report = ServerPresence(server, ServerInstanceId("boot"), 0, rooms)
        rooms.clear()
        assertEquals(1, report.rooms.size)
        assertThrows(UnsupportedOperationException::class.java) { (report.rooms as MutableList).clear() }
        assertFalse(descriptor.acceptsNewPlayers)
    }

    @Test fun `budgets and identifiers cannot introduce unbounded requests or ambiguous ids`() {
        assertThrows(IllegalArgumentException::class.java) { RoomInstanceId("room/child") }
        assertThrows(IllegalArgumentException::class.java) { RequestBudget(Duration.ZERO) }
        assertThrows(IllegalArgumentException::class.java) { RequestBudget(Duration.ofHours(1)) }
    }
}
