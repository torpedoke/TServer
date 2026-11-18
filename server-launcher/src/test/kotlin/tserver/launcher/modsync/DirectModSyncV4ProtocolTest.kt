package tserver.launcher.modsync

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.room.*
import tserver.runtime.room.RoomAdmissionLedger

class DirectModSyncV4ProtocolTest {
    @TempDir lateinit var root: Path
    private val token = "ab".repeat(32)
    private fun ledger() = RoomAdmissionLedger(RoomRef(ServerRef(ClusterId("local"), ServerId("test")), RoomInstanceId("room")),
        CompatibilityKey("official", "176"), RedirectEndpoint("127.0.0.1", 5123), 2, accepting = true, mode = AdmissionMode.OPEN)
    private fun artifact(): DirectContentArtifact {
        val file = root.resolve("opaque.zip"); Files.write(file, byteArrayOf(1, 2, 3, 4))
        val hash = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }
        return DirectContentArtifact(hash, "Example content", "application/example", "1.0.0", SyncArtifact("Example content", 4, hash, file))
    }

    @Test fun `v4 manifest has exact bounded appended content fields and old protocol rejects it`() {
        val content = artifact()
        val room = DirectSyncRoom("scope", "ready", "176", true, 123, emptyList(), "instance", "lobby", 3, content)
        exchange(room, frame(1)) { input ->
            input.readInt(); assertEquals(2, input.readInt()); assertEquals(4, input.readInt())
            assertEquals("176", input.string()); assertEquals("scope", input.string()); assertEquals("ready", input.string())
            assertTrue(input.readBoolean()); assertEquals(123, input.readLong()); assertEquals(0, input.readInt())
            assertEquals("instance", input.string()); assertEquals("lobby", input.string()); assertEquals(3, input.readInt())
            assertEquals(content.revision, input.string()); assertEquals(content.name, input.string())
            assertEquals(content.mediaType, input.string()); assertEquals("1.0.0", input.string()); assertEquals(4, input.readLong())
            assertEquals(content.file.sha256, input.readNBytes(32).hex()); assertEquals(-1, input.read())
        }
        exchange(room, frame(1), version = 3) { input -> input.readInt(); assertEquals(4, input.readInt()); assertEquals("UPGRADE_REQUIRED", input.string()) }
    }

    @Test fun `only current content hash is addressable and range offset streams exact bytes`() {
        val content = artifact()
        val room = DirectSyncRoom("scope", "ready", "176", true, 123, emptyList(), content = content)
        exchange(room, frame(3) { write(content.file.sha256.bytes()); writeLong(2) }) { input ->
            assertEquals(50, input.readInt()); assertEquals(5, input.readInt()); assertEquals(4, input.readLong()); assertEquals(2, input.readLong())
            assertEquals(content.file.sha256, input.readNBytes(32).hex()); assertArrayEquals(byteArrayOf(3, 4), input.readAllBytes())
        }
        exchange(room, frame(3) { write(ByteArray(32)); writeLong(0) }) { input -> input.readInt(); assertEquals(4, input.readInt()); assertEquals("NOT_FOUND", input.string()) }
    }

    @Test fun `ordinary server advertises an empty revision and accepts a v4 reservation without a package`() {
        val ledger = ledger()
        ModSyncService(ModSyncConfiguration(httpEnabled = false), 5123, root).use { service ->
            service.attachAdmission(ledger)
            service.observe("scope", true, emptyList(), 123, "176")
            val expected = frame(2) {
                writeInt(4)
                string("176")
                string("scope")
                string("ready")
                writeBoolean(true)
                writeLong(123)
                writeInt(0)
                string("")
                string("unavailable")
                writeInt(0)
                string("")
            }
            exchange(frame(1), service::serveDirectV4) { assertArrayEquals(expected, it.readAllBytes()) }
            val reserve = frame(6) { string("scope"); write(token.bytes()); string("") }
            exchange(reserve, service::serveDirectV4) { input ->
                input.readInt()
                assertEquals(7, input.readInt())
                assertEquals("scope", input.string())
            }
            val connection = ConnectionId("ordinary-player")
            val gate = tserver.runtime.room.LedgerRegistrationAdmission(ledger)
            assertNull(gate.beforeRegister(connection, "txjsmd4_$token"))
            assertTrue(gate.registeredSlot(connection, 0))

            val check = frame(14) { string("scope"); write(token.bytes()); write(ByteArray(16)) }
            exchange(check, service::serveDirectV4) { input ->
                input.readInt()
                assertEquals(4, input.readInt())
                assertEquals("RESUME_UNSUPPORTED", input.string())
            }
        }
    }

    @Test fun `resume status requires a UTF8 scope`() {
        val room = DirectSyncRoom("scope", "ready", "176", true, 123, emptyList())
        val check = frame(14) { writeInt(1); writeByte(0xff); write(ByteArray(32 + 16)) }
        exchange(room, check) { input ->
            input.readInt()
            assertEquals(4, input.readInt())
            assertEquals("BAD_REQUEST", input.string())
        }
    }

    @Test fun `reserve and ready pass revision while check resume binds nonce and does not allocate`() {
        val content = artifact()
        val room = DirectSyncRoom("scope", "ready", "176", true, 123, emptyList(), content = content)
        val ledger = ledger().also { it.publishSyncScope("scope") }
        val leases = object : DirectModSyncProtocol.LeaseAuthority {
            override fun reserve(scope: String, token: String) = ledger.reserveSync(scope, token)
            override fun reserveContent(scope: String, token: String, revision: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> {
                assertEquals(content.revision, revision); return ledger.reserveSync(scope, token, 4, revision)
            }
            override fun contentReady(scope: String, token: String, revision: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> {
                assertEquals(content.revision, revision); return ledger.renewSync(scope, token)
            }
            override fun renew(scope: String, token: String) = ledger.renewSync(scope, token)
            override fun release(scope: String, token: String) = ledger.releaseSync(scope, token)
        }
        val proof = { frame(6) { string("scope"); write(token.bytes()); string(content.revision) } }
        exchange(room, proof(), leases = leases) { it.readInt(); assertEquals(7, it.readInt()) }
        exchange(room, frame(13) { string("scope"); write(token.bytes()); string(content.revision) }, leases = leases) { it.readInt(); assertEquals(7, it.readInt()) }
        val before = ledger.capacitySnapshot()
        val nonce = "cd".repeat(16)
        val resume = object : DirectModSyncProtocol.ResumeAuthority {
            override fun issue(scope: String, admittedSyncToken: String): RoomResult<DirectModSyncProtocol.ResumeGrant> = RoomResult.Rejected(RoomFailure.UNSUPPORTED)
            override fun check(scope: String, secret: String, attemptNonce: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> {
                assertEquals("scope", scope); assertEquals(token, secret); assertEquals(nonce, attemptNonce)
                return RoomResult.Value(RoomAdmissionLedger.SyncLeaseSnapshot(scope, 5000, ReservationState.ADMITTED, before, 1))
            }
        }
        exchange(room, frame(14) { string("scope"); write(token.bytes()); write(nonce.bytes()) }, leases = leases, resume = resume) {
            it.readInt(); assertEquals(7, it.readInt()); assertEquals("scope", it.string()); it.readLong(); it.readLong(); assertEquals("admitted", it.string())
        }
        assertEquals(before, ledger.capacitySnapshot())
    }

    private fun frame(kind: Int, body: DataOutputStream.() -> Unit = {}): ByteArray {
        val data = ByteArrayOutputStream().also { DataOutputStream(it).use(body) }.toByteArray()
        return ByteArrayOutputStream().also { DataOutputStream(it).use { out -> out.writeInt(data.size); out.writeInt(kind); out.write(data) } }.toByteArray()
    }
    private fun exchange(room: DirectSyncRoom, request: ByteArray, version: Int = 4,
        leases: DirectModSyncProtocol.LeaseAuthority? = null, resume: DirectModSyncProtocol.ResumeAuthority? = null,
        inspect: (DataInputStream) -> Unit) {
        val authority = leases ?: object : DirectModSyncProtocol.LeaseAuthority {
            override fun reserve(scope: String, token: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> = fail("Unexpected reserve")
            override fun renew(scope: String, token: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> = fail("Unexpected renew")
            override fun release(scope: String, token: String): RoomResult<Unit> = fail("Unexpected release")
        }
        exchange(request, { socket ->
            if (version == 4) DirectModSyncProtocol.serveV4(socket, { room }, authority, resume)
            else DirectModSyncProtocol.serveV3(socket, { room }, authority, resume)
        }, inspect)
    }
    private fun exchange(request: ByteArray, serve: (Socket) -> Unit, inspect: (DataInputStream) -> Unit) {
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val pool = Executors.newSingleThreadExecutor()
            val task = pool.submit { server.accept().use(serve) }
            try { Socket(InetAddress.getLoopbackAddress(), server.localPort).use { socket ->
                socket.soTimeout = 5000; socket.getOutputStream().apply { write(request); flush() }; inspect(DataInputStream(socket.getInputStream()))
            }; task.get(5, TimeUnit.SECONDS) } finally { pool.shutdownNow() }
        }
    }
    private fun DataInputStream.string() = readNBytes(readInt()).toString(Charsets.UTF_8)
    private fun DataOutputStream.string(value: String) { val data = value.toByteArray(Charsets.UTF_8); writeInt(data.size); write(data) }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private fun String.bytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
