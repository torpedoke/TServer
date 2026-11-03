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
import tserver.room.*
import tserver.runtime.room.RoomAdmissionLedger

class DirectModSyncLeaseProtocolTest {
    private val room = RoomRef(ServerRef(ClusterId("local"), ServerId("server")), RoomInstanceId("room"))
    private val ledger = RoomAdmissionLedger(room, CompatibilityKey("176", "content"), RedirectEndpoint("127.0.0.1", 5123),
        1, accepting = true, mode = AdmissionMode.OPEN).apply { publishSyncScope("scope") }
    private val authority = object : DirectModSyncProtocol.LeaseAuthority {
        override fun reserve(scope: String, token: String) = ledger.reserveSync(scope, token)
        override fun renew(scope: String, token: String) = ledger.renewSync(scope, token)
        override fun release(scope: String, token: String) = ledger.releaseSync(scope, token)
    }
    @Test fun `v2 manifest version lease response capacity errors and idempotent release match wire`() {
        exchange(request(1)) { input ->
            input.readInt(); assertEquals(2, input.readInt()); assertEquals(2, input.readInt())
        }
        repeat(2) {
            exchange(leaseRequest(6, 'a')) { input ->
                input.readInt(); assertEquals(7, input.readInt()); assertEquals("scope", input.string())
                val ttl = input.readLong(); assertTrue(ttl in 1..90_000)
                assertTrue(input.readLong() in 1..minOf(30_000, ttl / 3))
                assertEquals("reserved", input.string())
                assertEquals(1, input.readInt()); assertEquals(1, input.readInt()); assertEquals(1, input.readInt())
                assertEquals(-1, input.read())
            }
        }
        exchange(leaseRequest(6, 'b')) { input -> input.readInt(); assertEquals(4, input.readInt()); assertEquals("ROOM_FULL", input.string()) }
        exchange(leaseRequest(8, 'b')) { input -> input.readInt(); assertEquals(4, input.readInt()); assertEquals("LEASE_INVALID", input.string()) }
        repeat(2) { exchange(leaseRequest(9, 'a')) { input -> assertEquals(0, input.readInt()); assertEquals(10, input.readInt()); assertEquals(-1, input.read()) } }
        assertEquals(1, ledger.capacitySnapshot().available)
    }
    @Test fun `lease frame length is bounded before allocation and v1 does not accept a v2 reservation`() {
        exchange(ByteArrayOutputStream().also { DataOutputStream(it).apply { writeInt(Int.MAX_VALUE); writeInt(6) } }.toByteArray()) { input ->
            input.readInt(); assertEquals(4, input.readInt()); assertEquals("BAD_REQUEST", input.string())
        }
        exchange(leaseRequest(6, 'a'), v2 = false) { input -> input.readInt(); assertEquals(4, input.readInt()); assertEquals("BAD_REQUEST", input.string()) }
    }
    private fun request(kind: Int, body: ByteArray = byteArrayOf()) = ByteArrayOutputStream().also {
        DataOutputStream(it).apply { writeInt(body.size); writeInt(kind); write(body) }
    }.toByteArray()
    private fun leaseRequest(kind: Int, token: Char) = request(kind, ByteArrayOutputStream().also {
        DataOutputStream(it).apply { writeInt(5); write("scope".toByteArray()); write(ByteArray(32) { "$token$token".toInt(16).toByte() }) }
    }.toByteArray())
    private fun DataInputStream.string() = readNBytes(readInt()).toString(Charsets.UTF_8)
    private fun exchange(bytes: ByteArray, v2: Boolean = true, check: (DataInputStream) -> Unit) {
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val pool = Executors.newSingleThreadExecutor()
            val task = pool.submit { server.accept().use {
                val snapshot = { DirectSyncRoom("scope", "ready", "176", true, 123, emptyList()) }
                if (v2) DirectModSyncProtocol.serveV2(it, snapshot, authority) else DirectModSyncProtocol.serve(it, snapshot)
            } }
            try {
                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { socket ->
                    socket.soTimeout = 5_000; socket.getOutputStream().write(bytes); check(DataInputStream(socket.getInputStream()))
                }
                task.get(5, TimeUnit.SECONDS)
            } finally { pool.shutdownNow() }
        }
    }
}
