package tserver.launcher.deployment

import tserver.launcher.bootstrap.ServerConfiguration
import tserver.launcher.cluster.RoomControlClient
import tserver.launcher.cluster.RoomControlServer
import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import tserver.launcher.entry.LegacyEntryStrategy
import tserver.launcher.entry.ProtocolEntryBackend
import tserver.launcher.entry.resolveProtocolRoomSpec
import tserver.launcher.entry.writeEntryFlowDeploymentDefaults
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import tserver.api.room.*
import tserver.runtime.room.*
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.RoomCompositionPluginHost
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Files
import java.io.*
import java.net.*
import java.net.http.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import tserver.room.ConnectionIdentity

class RoomDeploymentTest {
    @TempDir lateinit var temp: Path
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

    private inner class Fixture(val flow: Boolean = false, strategy: LegacyEntryStrategy = LegacyEntryStrategy.AUTO_REDIRECT,
        serverNamespace: String? = null) : AutoCloseable {
        val port = ServerSocket(0).use { it.localPort }
        val backend = if (serverNamespace == null)
            ProtocolEntryBackend(port, 2, TimeUnit.MILLISECONDS.toNanos(150), TimeUnit.SECONDS.toNanos(3))
        else ProtocolEntryBackend(port, 2, TimeUnit.MILLISECONDS.toNanos(150), TimeUnit.SECONDS.toNanos(3), serverNamespace)
        private val native = PluginNativeServices()
        val namespaces = mutableListOf<String>()
        val builder = RoomCompositionBuilder()
        val host: RoomCompositionPluginHost
        lateinit var questions: RoomQuestionCapability
        var calls = 0
        init {
            builder.registerHostComponent(ProtocolEntryBackend.DEFINITION) { backend }
            host = if (flow) {
                val plugins = Files.createTempDirectory(temp, "plugins")
                Files.copy(Path.of(System.getProperty("bundledEntryFlowJar")), plugins.resolve("entry-flow.jar"))
                val catalog = PluginCatalog.scan(plugins)
                native.prepare(catalog)
                val spec = ServerConfiguration().resolveProtocolRoomSpec(catalog, "entry", authenticated = false)
                writeEntryFlowDeploymentDefaults(plugins, "default", strategy)
                builder.registerHostComponent(RoomComponentDefinition(StandardRoomComponents.ENTRY_SERVICES,
                    setOf(StandardRoomCapabilityContracts.ENTRY_ROUTING))) {
                    object : RoomComponent {
                        override fun start(context: RoomComponentContext) {
                            context.publish(StandardRoomCapabilityContracts.ENTRY_ROUTING, object : RoomEntryRoutingCapability {
                                override fun route(connection: ConnectionRef, pool: PoolId): RoomEntryRouteState {
                                    assertEquals(PoolId("default"), pool)
                                    calls++
                                    return RoomEntryRouteState.Rejected(RoomFailure.FULL)
                                }
                                override fun state(connection: ConnectionRef) = RoomEntryRouteState.Rejected(RoomFailure.FULL)
                                override fun forget(connection: ConnectionRef) {}
                            })
                        }
                        override fun close(context: RoomCleanupContext) {}
                    }
                }
                spec.createPluginHost(plugins, catalog, builder, room.server, room, nativeServices = native)
            } else {
                val probe = RoomComponentDefinition(RoomComponentId("core.probe"), emptySet(), setOf(StandardRoomCapabilityContracts.QUESTION))
                builder.registerHostComponent(probe) {
                    object : RoomComponent {
                        override fun start(context: RoomComponentContext) { questions = context.require(StandardRoomCapabilityContracts.QUESTION) }
                        override fun close(context: RoomCleanupContext) {}
                    }
                }
                RoomCompositionPluginHost(temp, PluginCatalog.empty(), builder, room.server, StandardRoomTypes.ENTRY,
                    components = setOf(probe.id), roomRef = room)
            }
            assertTrue(host.open() is RoomResult.Value, host.lastFailure)
            host.step()
        }
        fun pumpUntil(condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (System.nanoTime() < deadline) {
                native.drain()
                host.step()
                if (condition()) return
                Thread.sleep(5)
            }
            fail<Unit>("Condition did not become true")
        }
        fun preregister(fragmented: Boolean = false): Socket {
            val socket = Socket("127.0.0.1", port).apply { soTimeout = 3000 }
            val bytes = ProtocolEntryBackend.packet(160) { writeUTF("com.corrodinggames.rts"); writeInt(4) }
            if (fragmented) {
                socket.getOutputStream().write(bytes, 0, 3)
                Thread.sleep(250)
                socket.getOutputStream().write(bytes, 3, bytes.size - 3)
            } else socket.getOutputStream().write(bytes)
            val (type, payload) = read(socket)
            assertEquals(161, type)
            assertEquals("com.corrodinggames.rts", payload.readUTF())
            assertEquals(1, payload.readInt())
            assertEquals(176, payload.readInt()); assertEquals(176, payload.readInt())
            assertEquals("com.corrodinggames.rts.server", payload.readUTF())
            namespaces += payload.readUTF()
            assertEquals(0, payload.readInt()); assertEquals(0, payload.available())
            assertTrue(backend.transport.snapshot().orEmpty().isEmpty())
            return socket
        }
        fun connect(fragmented: Boolean = false, name: String = "Alice", fingerprint: String = "fingerprint", schema: Int = 5): Socket {
            val socket = preregister(fragmented)
            socket.getOutputStream().write(registration(name, fingerprint, schema))
            pumpUntil { backend.transport.snapshot().orEmpty().isNotEmpty() && (!flow || calls > 0) }
            return socket
        }
        override fun close() {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            do {
                native.drain()
                try { host.close() } catch (error: Exception) {
                    if (!host.isClosePending) throw error
                }
                if (!host.isCloseConfirmed) Thread.sleep(5)
            } while (!host.isCloseConfirmed && System.nanoTime() < deadline)
            assertTrue(host.isCloseConfirmed)
            builder.close()
            assertTrue(native.finishClose(3_000))
            ServerSocket(port).close()
        }
    }
    private fun read(socket: Socket): Pair<Int, DataInputStream> {
        val input = DataInputStream(socket.getInputStream())
        while (true) {
            val length = input.readInt()
            val kind = input.readInt()
            val body = input.readNBytes(length)
            if (kind == 108) {
                socket.getOutputStream().write(ProtocolEntryBackend.packet(109) { writeLong(DataInputStream(ByteArrayInputStream(body)).readLong()); writeByte(1); writeByte(60) })
            } else return kind to DataInputStream(ByteArrayInputStream(body))
        }
    }
    private fun question(socket: Socket): Int {
        val (kind, payload) = read(socket)
        assertEquals(117, kind)
        assertEquals(1, payload.readByte().toInt())
        return payload.readInt().also { assertTrue(payload.readUTF().isNotEmpty()) }
    }
    private fun answer(socket: Socket, id: Int, text: String) {
        socket.getOutputStream().write(ProtocolEntryBackend.packet(118) { writeByte(1); writeInt(id); writeUTF(text) })
    }

    @Test fun `protocol handles fragmented registration raw answers and one shot redirect`() {
        Fixture().use { f -> f.connect(true).use { socket ->
            val ref = f.backend.transport.snapshot()!!.single().ref
            val first = (f.questions.ask(ref, RoomQuestionPrompt("first")) as RoomQuestionSubmission.Asked).ticket
            val id = question(socket)
            assertEquals(RoomQuestionSubmission.Rejected(RoomQuestionFailure.QUESTION_OUTSTANDING), f.questions.ask(ref, RoomQuestionPrompt("second")))
            answer(socket, id + 100, "wrong")
            answer(socket, id, " 中文 😀 ")
            var state: RoomQuestionState = RoomQuestionState.Pending
            f.pumpUntil { state = f.questions.poll(first); state != RoomQuestionState.Pending }
            assertEquals(" 中文 😀 ", (state as RoomQuestionState.Answered).text)
            assertEquals(RoomQuestionState.Closed(RoomQuestionClosure.UNKNOWN_TICKET), f.questions.poll(first))
            val second = (f.questions.ask(ref, RoomQuestionPrompt("second")) as RoomQuestionSubmission.Asked).ticket
            assertTrue(question(socket) > id)
            assertEquals(RedirectSubmission.Submitted, f.backend.transport.redirect(ref, RedirectEndpoint("localhost", 5123, "handoff")))
            assertEquals(RoomQuestionState.Closed(RoomQuestionClosure.REDIRECTED), f.questions.poll(second))
            assertEquals(RoomQuestionSubmission.Rejected(RoomQuestionFailure.STALE_CONNECTION), f.questions.ask(ref, RoomQuestionPrompt("late")))
            assertTrue(f.backend.transport.redirect(ref, RedirectEndpoint("localhost", 5123)) is RedirectSubmission.Rejected)
            val (kind, payload) = read(socket)
            assertEquals(178, kind)
            payload.readByte(); payload.readInt(); payload.readBoolean(); payload.readInt()
            assertEquals("localhost:5123/handoff", payload.readUTF())
        } }
    }

    @Test fun `withdraw and input limits reject old and oversized answers`() {
        Fixture().use { f -> f.connect().use { socket ->
            val ref = f.backend.transport.snapshot()!!.single().ref
            val old = (f.questions.ask(ref, RoomQuestionPrompt("old")) as RoomQuestionSubmission.Asked).ticket
            val oldId = question(socket)
            f.questions.withdraw(old)
            assertEquals(RoomQuestionState.Closed(RoomQuestionClosure.WITHDRAWN), f.questions.poll(old))
            val ticket = (f.questions.ask(ref, RoomQuestionPrompt("limited", RoomAnswerLimits(4, 4))) as RoomQuestionSubmission.Asked).ticket
            val id = question(socket)
            answer(socket, oldId, "old")
            answer(socket, id, "中文")
            var state: RoomQuestionState = RoomQuestionState.Pending
            f.pumpUntil { state = f.questions.poll(ticket); state != RoomQuestionState.Pending }
            assertEquals(RoomQuestionState.Closed(RoomQuestionClosure.REJECTED_INPUT), state)
        } }
    }

    @Test fun `answer then recheck keeps the question until input`() {
        Fixture(flow = true, strategy = LegacyEntryStrategy.ANSWER_THEN_RECHECK).use { f -> f.connect().use { socket ->
            val id = question(socket)
            val calls = f.calls
            repeat(5) { f.host.step() }
            assertEquals(calls, f.calls)
            answer(socket, id, "")
            f.pumpUntil { f.calls > calls }
            assertTrue(question(socket) > id)
        } }
    }

    @Test fun `waiting flow repeats only after answer and cancel disconnects`() {
        Fixture(flow = true).use { f -> f.connect().use { socket ->
            val id = question(socket)
            answer(socket, id, "default")
            val before = f.calls
            f.pumpUntil { f.calls > before }
            val next = question(socket)
            assertTrue(next > id)
            answer(socket, next, "cancel")
            f.pumpUntil { f.backend.transport.snapshot().orEmpty().isEmpty() }
            assertEquals(-1, socket.getInputStream().read())
        } }
    }

    private fun registration(name: String = "Alice", fingerprint: String = "fingerprint", schema: Int = 5): ByteArray =
        ProtocolEntryBackend.packet(110) {
            writeUTF("com.corrodinggames.rts"); writeInt(schema); writeInt(176); writeInt(176)
            writeUTF(name); writeBoolean(true); writeUTF("ignored-server-password-hash")
            if (schema >= 1) writeUTF("AI") // This field is platform metadata, never an auth bypass.
            if (schema >= 2) writeUTF(fingerprint)
            if (schema >= 3) writeInt(123)
            if (schema >= 4) writeUTF("challenge-one")
            if (schema >= 5) writeUTF("challenge-two")
        }

    @Test fun `registration publishes immutable exact identity across threads and removes it on disconnect`() {
        Fixture().use { f -> f.connect(name = " 名字 Aa😀 ", fingerprint = "untrusted-AI").use { socket ->
            val ref = f.backend.transport.snapshot()!!.single().ref
            val identity = f.backend.identity(ref)
            assertEquals(ConnectionIdentity(" 名字 Aa😀 ", "untrusted-AI"), identity)
            assertEquals(identity, CompletableFuture.supplyAsync { f.backend.identity(ref) }.get(2, TimeUnit.SECONDS))
            socket.close()
            f.pumpUntil { f.backend.identity(ref) == null && f.backend.transport.snapshot().orEmpty().isEmpty() }
            assertEquals(" 名字 Aa😀 ", identity!!.name) // Previously published snapshots do not mutate.
        } }
        Fixture().use { f -> f.connect(schema = 0).use {
            val ref = f.backend.transport.snapshot()!!.single().ref
            assertEquals(ConnectionIdentity("Alice", null), f.backend.identity(ref))
        } }
    }

    @Test fun `malformed registration never publishes a connection or identity`() {
        val badMagic = ProtocolEntryBackend.packet(110) { writeUTF("AI"); writeInt(5) }
        val badBoolean = ProtocolEntryBackend.packet(110) {
            writeUTF("com.corrodinggames.rts"); writeInt(0); writeInt(176); writeInt(176); writeUTF("Alice"); writeByte(2)
        }
        val validBody = registration().copyOfRange(8, registration().size)
        val malformed = listOf(
            ProtocolEntryBackend.packet(110) {}, badMagic, badBoolean,
            ProtocolEntryBackend.packet(110) { write(validBody.copyOf(validBody.size - 1)) },
            ProtocolEntryBackend.packet(110) { write(validBody); writeBoolean(true) },
            registration(schema = 6), registration(name = "x".repeat(21)),
            registration(fingerprint = "x".repeat(257)),
            // Header alone must be rejected without waiting for an oversized body.
            ByteArrayOutputStream().also { DataOutputStream(it).apply { writeInt(10001); writeInt(110) } }.toByteArray(),
        )
        for (bytes in malformed) Fixture().use { f -> f.preregister().use { socket ->
            socket.getOutputStream().write(bytes)
            assertThrows(EOFException::class.java) { read(socket) }
            f.host.step()
            assertTrue(f.backend.transport.snapshot().orEmpty().isEmpty())
        } }
    }

    @Test fun `second registration cannot replace published metadata`() {
        Fixture().use { f -> f.connect().use { socket ->
            val ref = f.backend.transport.snapshot()!!.single().ref
            val original = f.backend.identity(ref)
            socket.getOutputStream().write(registration(name = "Mallory"))
            assertThrows(EOFException::class.java) { read(socket) }
            f.pumpUntil { f.backend.identity(ref) == null }
            assertEquals("Alice", original!!.name)
        } }
    }

    @Test fun `withdraw discards already arrived password answer and disconnect clears unanswered ticket`() {
        Fixture().use { f -> f.connect().use { socket ->
            val ref = f.backend.transport.snapshot()!!.single().ref
            val ticket = (f.questions.ask(ref, RoomQuestionPrompt("password")) as RoomQuestionSubmission.Asked).ticket
            val id = question(socket)
            answer(socket, id, " private answer ")
            // Wait for a subsequent question to become possible, without consuming the first answer.
            var next: RoomQuestionSubmission = RoomQuestionSubmission.Rejected(RoomQuestionFailure.QUESTION_OUTSTANDING)
            f.pumpUntil { next = f.questions.ask(ref, RoomQuestionPrompt("next")); next is RoomQuestionSubmission.Asked }
            f.questions.withdraw(ticket)
            assertEquals(RoomQuestionState.Closed(RoomQuestionClosure.WITHDRAWN), f.questions.poll(ticket))
            socket.close()
            var state: RoomQuestionState = RoomQuestionState.Pending
            f.pumpUntil { state = f.questions.poll((next as RoomQuestionSubmission.Asked).ticket); state != RoomQuestionState.Pending }
            assertEquals(RoomQuestionState.Closed(RoomQuestionClosure.DISCONNECTED), state)
        } }
    }

    @Test fun `entry namespace is stable across connections and honors constructor injection`() {
        for (injected in listOf(null, "persistent-deployment-namespace")) {
            Fixture(serverNamespace = injected).use { f ->
                repeat(2) {
                    f.connect().use { socket ->
                        val ref = f.backend.transport.snapshot()!!.single().ref
                        socket.close()
                        f.pumpUntil { f.backend.identity(ref) == null && f.backend.transport.snapshot().orEmpty().isEmpty() }
                    }
                }
                assertEquals(2, f.namespaces.size)
                assertTrue(f.namespaces.first().isNotEmpty())
                assertEquals(f.namespaces.first(), f.namespaces.last())
                if (injected != null) assertEquals(injected, f.namespaces.first())
                else assertDoesNotThrow { java.util.UUID.fromString(f.namespaces.first()) }
            }
        }
    }
}
