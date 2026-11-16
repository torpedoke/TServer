package tserver.launcher.modsync

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.RoomFailure
import tserver.room.RoomResult
import tserver.runtime.room.RoomAdmissionLedger

class DirectModSyncV3ProtocolTest {
    private val room = DirectSyncRoom("scope", "ready", "176", false, 123, emptyList(), "instance", "match", 1)
    private val leases = object : DirectModSyncProtocol.LeaseAuthority {
        override fun reserve(scope: String, token: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> = fail("Unexpected reservation")
        override fun renew(scope: String, token: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> = fail("Unexpected renewal")
        override fun release(scope: String, token: String): RoomResult<Unit> = fail("Unexpected release")
    }

    @Test fun `v3 manifest appends incarnation phase and capabilities while preserving non lobby fact`() {
        exchange(request(1)) { input ->
            val length = input.readInt()
            assertTrue(length < 1024)
            assertEquals(2, input.readInt()); assertEquals(3, input.readInt())
            assertEquals("176", input.string()); assertEquals("scope", input.string()); assertEquals("ready", input.string())
            assertFalse(input.readBoolean()); assertEquals(123L, input.readLong()); assertEquals(0, input.readInt())
            assertEquals("instance", input.string()); assertEquals("match", input.string()); assertEquals(1, input.readInt())
            assertEquals(-1, input.read())
        }
    }

    @Test fun `resume grant uses independent secret and exact bounded payload`() {
        val authority = DirectModSyncProtocol.ResumeAuthority { scope, proof ->
            assertEquals("scope", scope); assertEquals("ab".repeat(32), proof)
            RoomResult.Value(DirectModSyncProtocol.ResumeGrant("instance", "cd".repeat(32)))
        }
        exchange(issue(), authority) { input ->
            assertEquals(4 + "instance".length + 32, input.readInt()); assertEquals(12, input.readInt())
            assertEquals("instance", input.string()); assertArrayEquals(ByteArray(32) { 0xcd.toByte() }, input.readNBytes(32))
            assertEquals(-1, input.read())
        }
        assertFalse(DirectModSyncProtocol.ResumeGrant("instance", "cd".repeat(32)).toString().contains("cdcd"))
    }

    @Test fun `unsupported unready and rejected proof are explicit errors`() {
        exchange(issue()) { assertError(it, "RESUME_UNSUPPORTED") }
        listOf(RoomFailure.NOT_READY to "NOT_READY", RoomFailure.NOT_FOUND to "RESUME_INVALID", RoomFailure.UNSUPPORTED to "RESUME_UNSUPPORTED").forEach { (reason, code) ->
            exchange(issue(), DirectModSyncProtocol.ResumeAuthority { _, _ -> RoomResult.Rejected(reason) }) { assertError(it, code) }
        }
    }

    @Test fun `malformed resume frames cannot reach the authority`() {
        val authority = DirectModSyncProtocol.ResumeAuthority { _, _ -> fail("Malformed proof reached authority") }
        listOf(frame(Int.MAX_VALUE, 11), frame(37, 11) { writeInt(1); writeByte(0xff); write(ByteArray(32)) },
            frame(37, 11) { writeInt(1); writeByte(10); write(ByteArray(32)) },
            frame(37, 11) { writeInt(512); writeByte(97); write(ByteArray(32)) }).forEach { bytes ->
            exchange(bytes, authority) { input ->
                input.readInt(); assertEquals(4, input.readInt()); assertEquals("BAD_REQUEST", input.string())
            }
        }
    }

    private fun issue() = frame(4 + 5 + 32, 11) { writeInt(5); writeBytes("scope"); write(ByteArray(32) { 0xab.toByte() }) }
    private fun request(kind: Int) = frame(0, kind)
    private fun frame(length: Int, kind: Int, body: DataOutputStream.() -> Unit = {}) = ByteArrayOutputStream().also {
        DataOutputStream(it).use { out -> out.writeInt(length); out.writeInt(kind); out.body() }
    }.toByteArray()
    private fun DataInputStream.string() = readNBytes(readInt()).toString(Charsets.UTF_8)
    private fun assertError(input: DataInputStream, expected: String) {
        input.readInt(); assertEquals(4, input.readInt()); assertEquals(expected, input.string()); assertEquals(-1, input.read())
    }
    private fun exchange(bytes: ByteArray, authority: DirectModSyncProtocol.ResumeAuthority? = null, check: (DataInputStream) -> Unit) {
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            val task = executor.submit { server.accept().use { DirectModSyncProtocol.serveV3(it, { room }, leases, authority) } }
            try {
                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { socket ->
                    socket.soTimeout = 5000
                    socket.getOutputStream().apply { write(bytes); flush() }
                    check(DataInputStream(socket.getInputStream()))
                }
                task.get(5, TimeUnit.SECONDS)
            } finally { executor.shutdownNow() }
        }
    }
}
