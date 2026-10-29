package tserver.launcher

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.io.*
import java.net.*
import java.net.http.*
import java.util.concurrent.TimeUnit

class RoomDeploymentTest {
    private val token = "test-control-secret-1234567890"
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("instance"))
    @Test fun `control authenticates and follows operation without repeating mutation`() {
        var mutations = 0
        var polls = 0
        RoomControlServer(InetSocketAddress("127.0.0.1", 0), token) { o ->
            if (o.str("op") == "operation") {
                polls++; if (polls < 2) RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN) else RoomWire.ok(RoomWire.obj("accepted" to true))
            } else { mutations++; RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN) }
        }.use { server ->
            server.start()
            val uri = URI("http://127.0.0.1:${server.address.port}")
            RoomControlClient(uri, token).use { client ->
                val response = client.awaitCall("reserve", RoomWire.obj(), "original").get(5, TimeUnit.SECONDS)
                assertEquals("VALUE", response.str("status")); assertEquals(1, mutations); assertEquals(2, polls)
            }
            HttpClient.newHttpClient().use { client ->
                val response = client.send(HttpRequest.newBuilder(uri.resolve("/v1/rooms")).POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.discarding())
                assertEquals(401, response.statusCode())
            }
        }
    }
    @Test fun `wire preserves entry and game instance facts`() {
        for (spec in listOf(GameRoomSpec(RoomSpecId("game"), CompatibilityKey("115", "base")),
            EntryRoomSpec(RoomSpecId("entry"), CompatibilityKey("115", "base"), EntryMode.LOBBY))) {
            val d = RoomDescriptor(room, spec, RoomLifecycle.READY, if (spec.role == RoomRole.GAME) GamePhase.LOBBY else null,
                AdmissionMode.OPEN, RoomCapacity(10, 2, 1), RedirectEndpoint("localhost", 5123), setOf(RoomCapability.REDIRECT), setOf(PoolId("default")))
            val restored = RoomWire.descriptor(RoomWire.descriptor(d))
            assertEquals(d.ref, restored.ref); assertEquals(d.spec, restored.spec); assertEquals(d.capacity, restored.capacity)
        }
    }
    @Test fun `protocol entry handles fragmented handshake answer redirect and releases listener`() {
        val port = ServerSocket(0).use { it.localPort }
        ProtocolEntryBackend(room, port, 2).use { entry ->
            entry.start()
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                val output = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                val prereg = ProtocolEntryBackend.packet(160) { writeUTF("com.corrodinggames.rts"); writeInt(4) }
                output.write(prereg, 0, 3); output.flush(); Thread.sleep(250); output.write(prereg, 3, prereg.size - 3); output.flush()
                val len = input.readInt(); assertEquals(161, input.readInt()); input.readNBytes(len)
                output.write(ProtocolEntryBackend.packet(110) {}); output.flush()
                val questionLength = input.readInt(); assertEquals(117, input.readInt()); input.readNBytes(questionLength)
                output.write(ProtocolEntryBackend.packet(118) { writeByte(1); writeInt(1); writeUTF("default") }); output.flush()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (entry.snapshot().firstOrNull()?.let { entry.selection(it.ref) } == null && System.nanoTime() < deadline) Thread.sleep(10)
                val connection = entry.snapshot().single().ref
                assertEquals("default", entry.selection(connection))
                assertEquals(RedirectSubmission.Submitted, entry.redirect(connection, RedirectEndpoint("localhost", 5123, "handoff")))
                val size = input.readInt(); assertEquals(178, input.readInt())
                DataInputStream(ByteArrayInputStream(input.readNBytes(size))).use { payload ->
                    assertEquals(0, payload.readByte().toInt()); assertEquals(3, payload.readInt()); assertFalse(payload.readBoolean())
                    assertEquals(1, payload.readInt()); assertEquals("localhost:5123/handoff", payload.readUTF())
                }
            }
        }
        ServerSocket(port).close()
    }
}
