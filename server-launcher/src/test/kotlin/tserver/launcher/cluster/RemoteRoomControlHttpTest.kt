package tserver.launcher.cluster

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.TimeUnit

class RemoteRoomControlHttpTest {
    private val admin = "admin-control-token-abcdefghijklmnopqrstuvwxyz"
    private val callback = "callback-control-token-abcdefghijklmnopqrstuvwxyz"
    @Test fun `callback credentials cannot submit or read administrator command operations`() {
        var invoked = 0
        RoomControlServer(InetSocketAddress("127.0.0.1", 0), admin, mapOf("coordinator" to callback)) {
            invoked++; RoomWire.ok(RoomWire.obj("principal" to it.str("_principal")))
        }.use { server ->
            server.start()
            val uri = URI("http://127.0.0.1:${server.address.port}")
            RoomControlClient(uri, callback).use { client ->
                for (op in listOf("command", "command-result", "command-context")) {
                    assertEquals("NOT_AUTHORIZED", client.call(op, RoomWire.obj("_principal" to "admin")).get(3, TimeUnit.SECONDS).str("status"))
                }
                assertEquals(0, invoked)
            }
            RoomControlClient(uri, admin).use { client ->
                val result = client.call("command-context", RoomWire.obj("_principal" to "coordinator")).get(3, TimeUnit.SECONDS)
                assertEquals("admin", result.getAsJsonObject("value").str("principal")); assertEquals(1, invoked)
            }
        }
    }
    @Test fun `secondary credentials cannot claim reserved admin principal`() {
        assertThrows(IllegalArgumentException::class.java) {
            RoomControlServer(InetSocketAddress("127.0.0.1", 0), admin, mapOf("admin" to callback)) { RoomWire.ok() }
        }
    }
}
