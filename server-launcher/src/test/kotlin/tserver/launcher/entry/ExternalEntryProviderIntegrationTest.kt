package tserver.launcher.entry

import tserver.launcher.cluster.RoomControlClient
import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.str
import tserver.launcher.deployment.WorkerControl
import com.google.gson.JsonObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.AuthenticatedAccount
import tserver.api.room.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.RoomCompositionPluginHost
import tserver.runtime.plugin.RoomPluginGrants
import tserver.runtime.room.LedgerRegistrationAdmission
import tserver.runtime.room.RoomCompositionBuilder
import tserver.runtime.room.entry.EntryAuthenticationSessions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarFile

/**
 * Explicit external-artifact acceptance: real private plugin loader, PluginIo/SQLite, Entry TCP and
 * authenticated worker HTTP. The target snapshot/native slot completion are fixture facts, NOT a
 * running official engine, graphical client, multiplayer, migration or production acceptance test.
 * The dedicated task must pass entryProviderJar and entryProviderSha256; never assumes/skips.
 */
@Tag("external-entry-provider")
class ExternalEntryProviderIntegrationTest {
    private val providerId = "name-password-entry"
    private val pool = PoolId("isolated-games")
    private val compatibility = CompatibilityKey("115", "base")
    private val endpoint = RedirectEndpoint("127.0.0.1", 51230) // No game listener/engine is started.
    private val requiredCapabilities = setOf(
        StandardRoomCapabilityContracts.CONNECTION.id,
        StandardRoomCapabilityContracts.QUESTION.id,
        StandardRoomCapabilityContracts.CONNECTION_IDENTITY.id,
        StandardRoomCapabilityContracts.AUTHENTICATION.id,
        StandardRoomCapabilityContracts.ENTRY_ROUTING.id,
    )
    private lateinit var artifact: Path
    private lateinit var expectedSha256: String

    @BeforeEach fun requireExplicitVerifiedArtifact() {
        val configuredJar = System.getProperty("entryProviderJar")
        require(!configuredJar.isNullOrBlank()) { "Explicit -DentryProviderJar is required" }
        val configuredSha = System.getProperty("entryProviderSha256")
        require(!configuredSha.isNullOrBlank() && configuredSha.matches(Regex("[a-fA-F0-9]{64}"))) {
            "Explicit 64-hex -DentryProviderSha256 is required"
        }
        artifact = Path.of(configuredJar).toAbsolutePath().normalize()
        expectedSha256 = configuredSha.lowercase()
        require(Files.isRegularFile(artifact) && Files.isReadable(artifact)) { "External provider JAR is not a readable regular file: $artifact" }
        assertEquals(expectedSha256, sha256(artifact), "External provider JAR SHA-256 mismatch")
        JarFile(artifact.toFile()).use { jar ->
            assertNotNull(jar.getJarEntry("org/sqlite/JDBC.class"), "External provider must bundle its own SQLite driver")
            assertNull(jar.getJarEntry("tserver/api/Plugin.class"), "External artifact must not bundle the public SDK")
        }
    }

    private fun sha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private data class Frame(val type: Int, val bytes: ByteArray)
    private data class Question(val id: Int, val text: String)

    /** Incremental framing: a partial header/body is retained rather than lost to a socket timeout. */
    private class Client(port: Int, val identity: ConnectionIdentity) : AutoCloseable {
        val socket = Socket().apply { connect(java.net.InetSocketAddress("127.0.0.1", port), 2_000); tcpNoDelay = true }
        lateinit var ref: ConnectionRef
        private val pending = ByteArrayOutputStream()
        private val frames = mutableListOf<Frame>()
        var redirects = 0
            private set
        private var closed = false
        fun send(packet: ByteArray) { socket.getOutputStream().write(packet); socket.getOutputStream().flush() }
        fun pollWire() {
            if (closed) return
            val input = socket.getInputStream()
            val scratch = ByteArray(8192)
            while (input.available() > 0) {
                val count = input.read(scratch, 0, minOf(input.available(), scratch.size))
                check(count > 0) { "Entry socket closed while reading a frame" }
                pending.write(scratch, 0, count)
            }
            val bytes = pending.toByteArray()
            var offset = 0
            while (bytes.size - offset >= 8) {
                val header = DataInputStream(ByteArrayInputStream(bytes, offset, bytes.size - offset))
                val size = header.readInt()
                val type = header.readInt()
                check(size in 0..65536) { "Invalid Entry packet length" }
                if (bytes.size - offset < size + 8) break
                val payload = bytes.copyOfRange(offset + 8, offset + 8 + size)
                if (type == 108) {
                    val ping = DataInputStream(ByteArrayInputStream(payload)).readLong()
                    send(ProtocolEntryBackend.packet(109) { writeLong(ping); writeByte(1); writeByte(60) })
                } else {
                    check(frames.size < 128) { "Entry fixture frame queue exceeded its bound" }
                    frames += Frame(type, payload)
                    if (type == 178) redirects++
                }
                offset += size + 8
            }
            pending.reset()
            pending.write(bytes, offset, bytes.size - offset)
            check(pending.size() <= 65544) { "Entry fixture partial frame exceeded its bound" }
        }
        fun take(type: Int): Frame? = frames.indexOfFirst { it.type == type }.takeIf { it >= 0 }?.let(frames::removeAt)
        fun answer(question: Question, text: String) = send(ProtocolEntryBackend.packet(118) {
            writeByte(1); writeInt(question.id); writeUTF(text)
        })
        override fun close() { if (!closed) { closed = true; socket.close() } }
    }

    private inner class Fixture(
        val root: Path,
        missingGrant: RoomCapabilityId? = null,
        missingService: RoomCapabilityId? = null,
    ) : AutoCloseable {
        private val server = ServerRef(ClusterId("external-entry"), ServerId(UUID.randomUUID().toString()))
        val entry = RoomRef(server, RoomInstanceId("entry"))
        private val game = RoomRef(server, RoomInstanceId("game"))
        private val pluginData = root.resolve(providerId)
        val database: Path = pluginData.resolve("isolated/accounts.db").toAbsolutePath().normalize()
        private val installedJar = root.resolve("external-provider.jar")
        private val catalog: PluginCatalog
        private val port = ServerSocket(0).use { it.localPort }
        val backend = ProtocolEntryBackend(port, 8, serverNamespace = "external-provider-isolated-namespace")
        private val builder = RoomCompositionBuilder()
        private val native = PluginNativeServices() // Deliberately no StorageBackend.
        private val workerSecret = "external-worker-" + UUID.randomUUID()
        private val worker: WorkerControl
        private val rpc: RoomControlClient
        private val authority: AuthenticatedGameAdmission
        val sessions: EntryAuthenticationSessions
        private val transfer: AuthenticatedEntryTransfer
        private val gameAdmission: LedgerRegistrationAdmission
        val host: RoomCompositionPluginHost
        private val clients = mutableListOf<Client>()
        private val issueCount = AtomicInteger()
        val issued: Int get() = issueCount.get()
        private var opened = false
        private var closed = false

        init {
            Files.createDirectories(pluginData)
            check(database.startsWith(root.toAbsolutePath().normalize())) { "Fixture DB escaped the temporary root" }
            Files.copy(artifact, installedJar, REPLACE_EXISTING)
            assertEquals(expectedSha256, sha256(installedJar), "Copied external JAR changed")
            Files.writeString(pluginData.resolve("entry-login.properties"), """
                accountStore.path=isolated/accounts.db
                route.pool=${pool.value}
                tickMillis=100
                operationTimeoutMillis=10000
                questionTimeoutMillis=30000
                maxWaitMillis=60000
                retryBackoffMillis=50
                maxBackoffMillis=100
                maxFailures=5
                maxSessions=16
                maxPerTick=16
                exitCommands.enabled=true
            """.trimIndent() + "\n", UTF_8)
            catalog = PluginCatalog.scan(root)
            assertEquals(listOf(providerId), catalog.forLifecycle(PluginLifecycle.ROOM).map { it.id },
                "Actual external JAR must be accepted by PluginCatalog: " + catalog.diagnostics.snapshot())
            val descriptor = catalog.descriptors.single()
            assertEquals(requiredCapabilities, descriptor.requiredRoomCapabilities)
            assertNull(descriptor.storageNamespace, "Provider owns its DB through PluginIo, not host StorageBackend")
            assertThrows(ClassNotFoundException::class.java) {
                Class.forName(descriptor.main, false, ExternalEntryProviderIntegrationTest::class.java.classLoader)
            }
            native.prepare(catalog)
            worker = WorkerControl(game, GameRoomSpec(RoomSpecId("isolated-game"), compatibility), endpoint, setOf(pool),
                4, workerSecret, 0, authenticationRequired = true,
                archivePath = root.resolve("isolated-worker-control.sqlite"))
            authority = requireNotNull(worker.authentication)
            worker.start()
            rpc = RoomControlClient(URI("http://127.0.0.1:" + worker.controlAddress.port),
                // Keep the actual worker secret scoped to this fixture, never serialized to clients.
                workerSecret)
            sessions = EntryAuthenticationSessions(entry, { backend.transport.snapshot()?.map { it.ref } }, backend::identity)
            val target = object : AuthenticatedRouteTarget {
                override val room = game
                override val endpoint = this@ExternalEntryProviderIntegrationTest.endpoint
                override fun available() = authority.isReady()
                override fun request(operation: String, body: JsonObject): CompletableFuture<JsonObject> {
                    val request = body.deepCopy().apply { add("target", RoomWire.ref(game)) }
                    return rpc.call(operation, request).thenApply { reply ->
                        if (operation == "auth-ticket" && reply.str("status") == "VALUE") issueCount.incrementAndGet()
                        reply
                    }
                }
            }
            transfer = AuthenticatedEntryTransfer(entry, { requested -> if (requested == pool) listOf(target) else emptyList() },
                sessions::account, backend::identity, { backend.transport })
            gameAdmission = LedgerRegistrationAdmission(worker.ledger, authentication = authority)
            builder.registerHostComponent(ProtocolEntryBackend.DEFINITION) { backend }
            val published = setOf(StandardRoomCapabilityContracts.AUTHENTICATION, StandardRoomCapabilityContracts.ENTRY_ROUTING)
                .filterNot { it.id == missingService }.toSet()
            val services = RoomComponentId("core.external-entry-test-services")
            builder.registerHostComponent(RoomComponentDefinition(services, published,
                setOf(StandardRoomCapabilityContracts.CONNECTION, StandardRoomCapabilityContracts.CONNECTION_IDENTITY))) {
                object : RoomComponent {
                    override fun start(context: RoomComponentContext) {
                        if (StandardRoomCapabilityContracts.AUTHENTICATION in published)
                            context.publish(StandardRoomCapabilityContracts.AUTHENTICATION, sessions)
                        if (StandardRoomCapabilityContracts.ENTRY_ROUTING in published)
                            context.publish(StandardRoomCapabilityContracts.ENTRY_ROUTING, transfer)
                    }
                    override fun step() { sessions.prune() }
                    override fun close(context: RoomCleanupContext) { transfer.close(); sessions.close() }
                }
            }
            host = RoomCompositionPluginHost(root, catalog, builder, server, StandardRoomTypes.ENTRY,
                components = setOf(services), grants = mapOf(providerId to RoomPluginGrants(consume = requiredCapabilities - setOfNotNull(missingGrant))),
                requiredPlugins = setOf(providerId), roomRef = entry, nativeServices = native)
        }

        fun open() {
            assertEquals(RoomResult.Value(entry), host.open(), "External provider must load and enable in its isolated loader")
            assertEquals(setOf(providerId), host.enabledPluginIds())
            opened = true // open() already activated admission after successful required-plugin enable.
            step()
        }
        fun step() {
            authority.publish(MatchSnapshot(SessionId("isolated-game"), MatchGeneration(1), 0L, emptyList()), true, true)
            worker.ledger.publish(true, 0, java.time.Duration.ofSeconds(5))
            native.drain()
            if (opened) assertTrue(host.step() is RoomResult.Value, "External provider host step failed: " + host.lastFailure)
            clients.forEach { it.pollWire() }
        }
        fun until(label: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            do { step(); if (condition()) return; Thread.sleep(3) } while (System.nanoTime() < deadline)
            fail<Unit>("Timed out at external provider boundary: $label")
        }
        private fun frame(client: Client, type: Int): Frame {
            var frame: Frame? = null
            until("packet $type") { frame = client.take(type); frame != null }
            return requireNotNull(frame)
        }
        fun connect(name: String, fingerprint: String = UUID.randomUUID().toString()): Client {
            val previous = backend.transport.snapshot().orEmpty().map { it.ref }.toSet()
            val client = Client(port, ConnectionIdentity(name, fingerprint)).also { clients += it }
            client.send(ProtocolEntryBackend.packet(160) { writeUTF("com.corrodinggames.rts"); writeInt(4) })
            frame(client, 161)
            client.send(ProtocolEntryBackend.packet(110) {
                writeUTF("com.corrodinggames.rts"); writeInt(5); writeInt(176); writeInt(176)
                writeUTF(name); writeBoolean(false); writeUTF("PC"); writeUTF(fingerprint)
                writeInt(123); writeUTF("one"); writeUTF("two")
            })
            until("published real TCP connection identity") { backend.transport.snapshot().orEmpty().any { it.ref !in previous } }
            client.ref = backend.transport.snapshot().orEmpty().single { it.ref !in previous }.ref
            assertEquals(client.identity, backend.identity(client.ref))
            return client
        }
        fun question(client: Client): Question = DataInputStream(ByteArrayInputStream(frame(client, 117).bytes)).use { input ->
            assertEquals(1, input.readUnsignedByte())
            Question(input.readInt(), input.readUTF()).also { assertEquals(0, input.available()) }
        }
        fun noRedirect(client: Client, expectedIssued: Int = issued) {
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200)
            do {
                step()
                assertEquals(0, client.redirects, "Unauthenticated/failed interaction sent a redirect")
                assertEquals(expectedIssued, issued, "Unauthenticated/failed interaction issued a ticket")
                assertNull(sessions.account(client.ref))
                Thread.sleep(3)
            } while (System.nanoTime() < until)
        }
        fun redirectAndAdmit(client: Client): AuthenticatedAccount {
            val redirect = frame(client, 178)
            val address = DataInputStream(ByteArrayInputStream(redirect.bytes)).use { input ->
                assertEquals(0, input.readUnsignedByte()); assertEquals(3, input.readInt())
                assertFalse(input.readBoolean()); assertEquals(1, input.readInt())
                input.readUTF().also { assertEquals(0, input.available()) }
            }
            val account = requireNotNull(sessions.account(client.ref)) { "External provider did not bind a trusted account" }
            assertEquals("test-name-password", account.provider)
            assertEquals(client.identity.name, account.subject)
            assertFalse(address.contains(account.accountId), "Redirect exposed account identity instead of an opaque ticket")
            assertTrue(address.startsWith(endpoint.wireAddress() + "/"))
            val token = address.substringAfter('/')
            assertTrue(token.matches(Regex("[A-Za-z0-9_-]{43}")), "Expected worker-issued opaque ticket")
            val attempt = RegistrationAttempt(ConnectionId(UUID.randomUUID().toString()), token,
                client.identity.name, client.identity.clientFingerprint, "127.0.0.1")
            val ticket = gameAdmission.enqueue(attempt)
            assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
            assertTrue(ticket.validateAllow())
            assertNull(gameAdmission.beforeRegister(attempt.connection, token))
            assertTrue(gameAdmission.registeredSlot(attempt.connection, 2), "Fixture native slot proof must complete ticket admission")
            assertEquals(AuthenticatedPlayerAccount(account.accountId, account.provider, account.subject),
                gameAdmission.authenticatedAccount(attempt.connection))
            gameAdmission.closed(attempt.connection) // Fixture native close, not an official-engine observation.
            return account
        }
        fun disconnect(client: Client) {
            client.close()
            until("Entry socket disconnected") { backend.identity(client.ref) == null }
        }
        fun assertSqliteCreated() {
            assertTrue(Files.isRegularFile(database), "External provider did not create the explicitly isolated DB")
            val header = Files.newInputStream(database).use { it.readNBytes(16) }
            assertArrayEquals("SQLite format 3\u0000".toByteArray(UTF_8), header,
                "Account persistence did not use the provider-bundled native SQLite")
        }
        override fun close() {
            if (closed) return
            closed = true
            clients.forEach { it.close() }
            var cleanupFailure: Throwable? = null
            fun attempt(action: () -> Unit) {
                try { action() } catch (error: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
                }
            }
            attempt {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                var last: Exception? = null
                var confirmed = false
                do {
                    native.drain()
                    try { host.close(); confirmed = true; break }
                    catch (error: Exception) { last = error; Thread.sleep(5) }
                } while (System.nanoTime() < deadline)
                if (!confirmed) throw AssertionError("External provider host cleanup was not confirmed", last)
            }
            attempt { transfer.close(); sessions.close() }
            attempt { backend.close(RoomCleanupContext.NONE) }
            attempt { rpc.close() }
            attempt { worker.close() }
            attempt { assertTrue(native.finishClose(8_000), "External provider PluginIo workers did not drain") }
            cleanupFailure?.let { throw it }
        }
    }

    private fun register(f: Fixture, client: Client, password: String, exerciseWrongConfirmation: Boolean) {
        val first = f.question(client)
        assertTrue(first.text.contains("首次登录"), "New external-provider account did not enter password setup")
        client.answer(first, password)
        var confirmation = f.question(client)
        assertTrue(confirmation.text.contains("再次输入"))
        if (exerciseWrongConfirmation) {
            repeat(2) {
                client.answer(confirmation, "Mismatch1")
                confirmation = f.question(client)
                assertTrue(confirmation.text.contains("密码错误"))
                f.noRedirect(client)
            }
        }
        client.answer(confirmation, password)
    }

    @Test fun registrationConfirmationAndReloadedLoginUseTheActualExternalJar(@TempDir root: Path) {
        val name = "外部 Alice😀"
        val password = " Aa😀 "
        val first = Fixture(root).use { f ->
            f.open()
            val client = f.connect(name)
            register(f, client, password, exerciseWrongConfirmation = true)
            f.redirectAndAdmit(client).also { assertEquals(1, f.issued) }
        }
        Fixture(root).use { f ->
            f.open()
            val client = f.connect(name)
            val question = f.question(client)
            assertTrue(question.text.contains("请输入密码") && !question.text.contains("首次登录"),
                "Reloaded external provider did not observe its persisted account")
            client.answer(question, password)
            val relogged = f.redirectAndAdmit(client)
            assertEquals(first, relogged, "Re-login changed the stable provider account identity")
            assertEquals(1, f.issued)
            f.assertSqliteCreated()
        }
    }

    @Test fun wrongExistingPasswordNeverRedirectsAndExitClosesTheEntrySession(@TempDir root: Path) {
        Fixture(root).use { f ->
            f.open()
            val name = "ExistingUser"
            val password = "correct-password"
            val initial = f.connect(name)
            register(f, initial, password, exerciseWrongConfirmation = false)
            f.redirectAndAdmit(initial)
            f.disconnect(initial)
            val client = f.connect(name)
            client.answer(f.question(client), "wrong-password")
            val retry = f.question(client)
            assertEquals("密码错误, 请重新输入! 如需退出请输入 .退出/.esc 以退出", retry.text)
            f.noRedirect(client, expectedIssued = 1)
            client.answer(retry, ".退出")
            f.until("provider exit disconnect") { f.backend.identity(client.ref) == null }
            assertNull(f.sessions.account(client.ref))
            assertEquals(0, client.redirects)
            assertEquals(1, f.issued)
        }
    }

    @Test fun missingProvidedCapabilitiesOrExplicitConsumeGrantsFailClosed(@TempDir root: Path) {
        val missingServices = listOf(StandardRoomCapabilityContracts.AUTHENTICATION.id, StandardRoomCapabilityContracts.ENTRY_ROUTING.id)
        for ((index, capability) in missingServices.withIndex()) {
            Fixture(root.resolve("missing-service-$index"), missingService = capability).use { f ->
                assertTrue(f.host.open() is RoomResult.Rejected)
                assertTrue(f.host.enabledPluginIds().isEmpty())
                assertFalse(f.backend.isOpen, "Required provider absence left Entry admission open")
                assertEquals(0, f.issued)
                assertFalse(Files.exists(f.database))
            }
        }
        for ((index, capability) in requiredCapabilities.withIndex()) {
            Fixture(root.resolve("missing-grant-$index"), missingGrant = capability).use { f ->
                assertTrue(f.host.open() is RoomResult.Rejected)
                assertTrue(f.host.enabledPluginIds().isEmpty())
                assertFalse(f.backend.isOpen, "Missing explicit grant left Entry admission open")
                assertEquals(0, f.issued)
                assertFalse(Files.exists(f.database))
            }
        }
    }
}
