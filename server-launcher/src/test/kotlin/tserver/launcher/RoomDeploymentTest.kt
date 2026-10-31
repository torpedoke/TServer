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
    @Test fun `waiting notice preserves selected pool and heartbeat keeps idle connection alive`() {
        val port = ServerSocket(0).use { it.localPort }
        ProtocolEntryBackend(room, port, 2, defaultPool = "default",
            heartbeatNanos = TimeUnit.MILLISECONDS.toNanos(150), idleNanos = TimeUnit.MILLISECONDS.toNanos(900)).use { entry ->
            entry.start()
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                val output = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                output.write(ProtocolEntryBackend.packet(160) { writeUTF("com.corrodinggames.rts"); writeInt(4) }); output.flush()
                input.readNBytes(input.readInt().also { assertEquals(161, input.readInt()) })
                output.write(ProtocolEntryBackend.packet(110) {}); output.flush()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (entry.snapshot().isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
                val connection = entry.snapshot().single().ref
                assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), entry.notifyWaiting(connection, RoomFailure.NOT_AUTHORIZED))
                assertEquals(RoomResult.Value(Unit), entry.notifyWaiting(connection, RoomFailure.NOT_READY))
                assertEquals(RoomResult.Value(Unit), entry.notifyWaiting(connection, RoomFailure.NOT_READY))
                val firstSize = input.readInt(); assertEquals(117, input.readInt())
                DataInputStream(ByteArrayInputStream(input.readNBytes(firstSize))).use { payload ->
                    assertEquals(1, payload.readByte().toInt())
                    assertEquals(ProtocolEntryBackend.WAITING_QUESTION_ID, payload.readInt())
                    assertEquals(ProtocolEntryBackend.WAITING_TEXT, payload.readUTF())
                }
                output.write(ProtocolEntryBackend.packet(118) { writeByte(1); writeInt(2); writeUTF("continue") }); output.flush()
                repeat(6) {
                    val size = input.readInt(); assertEquals(108, input.readInt())
                    DataInputStream(ByteArrayInputStream(input.readNBytes(size))).use { ping ->
                        val timestamp = ping.readLong(); ping.readByte()
                        output.write(ProtocolEntryBackend.packet(109) { writeLong(timestamp); writeByte(1); writeByte(60) }); output.flush()
                    }
                }
                assertEquals("default", entry.selection(connection))
                assertNotNull(entry.connection(connection))
                assertEquals(RedirectSubmission.Submitted, entry.redirect(connection, RedirectEndpoint("localhost", 5123)))
                while (true) {
                    val size = input.readInt(); val type = input.readInt(); val body = input.readNBytes(size)
                    if (type == 178) break
                    assertEquals(108, type)
                    DataInputStream(ByteArrayInputStream(body)).use { ping ->
                        val timestamp = ping.readLong()
                        output.write(ProtocolEntryBackend.packet(109) { writeLong(timestamp); writeByte(1); writeByte(60) }); output.flush()
                    }
                }
            }
        }
    }

    @Test fun `waiting question can cancel without being treated as a pool name`() {
        val port = ServerSocket(0).use { it.localPort }
        ProtocolEntryBackend(room, port, 2, defaultPool = "default").use { entry ->
            entry.start()
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 3000
                val output = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                output.write(ProtocolEntryBackend.packet(160) { writeUTF("com.corrodinggames.rts"); writeInt(4) }); output.flush()
                val helloSize = input.readInt(); assertEquals(161, input.readInt()); input.readNBytes(helloSize)
                output.write(ProtocolEntryBackend.packet(110) {}); output.flush()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (entry.snapshot().isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
                val connection = entry.snapshot().single().ref
                assertEquals(RoomResult.Value(Unit), entry.notifyWaiting(connection, RoomFailure.FULL))
                val size = input.readInt(); assertEquals(117, input.readInt()); input.readNBytes(size)
                output.write(ProtocolEntryBackend.packet(118) { writeByte(1); writeInt(2); writeUTF("cancel") }); output.flush()
                assertEquals(-1, input.read())
            }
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
                assertEquals(RoomResult.Value(Unit), entry.notifyWaiting(connection, RoomFailure.NOT_FOUND))
                val noticeSize = input.readInt(); assertEquals(117, input.readInt()); input.readNBytes(noticeSize)
                output.write(ProtocolEntryBackend.packet(118) { writeByte(1); writeInt(2); writeUTF("continue") }); output.flush()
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
