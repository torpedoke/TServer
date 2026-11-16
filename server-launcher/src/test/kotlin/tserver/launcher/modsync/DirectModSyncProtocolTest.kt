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
import tserver.room.RoomFailure
import tserver.room.RoomResult
import tserver.runtime.room.RoomAdmissionLedger

class DirectModSyncProtocolTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `manifest uses exact client v1 wire fields including room scope and no presence`() {
        val mod = artifact()
        exchange(room(listOf(mod)), request(0, 1)) { input ->
            val length = input.readInt()
            assertTrue(length < 1024 * 1024)
            assertEquals(2, input.readInt())
            assertEquals(1, input.readInt())
            assertEquals("176", input.string())
            assertEquals("session:3", input.string())
            assertEquals("ready", input.string())
            assertTrue(input.readBoolean())
            assertEquals(-123L, input.readLong())
            assertEquals(1, input.readInt())
            assertEquals(mod.name, input.string())
            assertEquals(mod.size, input.readLong())
            assertArrayEquals(hashBytes(mod.sha256), input.readNBytes(32))
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun `file streams exact suffix for resume and EOF offset returns empty body`() {
        val mod = artifact()
        listOf(0L, 17L, mod.size).forEach { offset ->
            exchange(room(listOf(mod)), fileRequest(mod.sha256, offset)) { input ->
                assertEquals(48L + mod.size - offset, input.readInt().toLong())
                assertEquals(5, input.readInt())
                assertEquals(mod.size, input.readLong())
                assertEquals(offset, input.readLong())
                assertArrayEquals(hashBytes(mod.sha256), input.readNBytes(32))
                assertArrayEquals(Files.readAllBytes(mod.file).copyOfRange(offset.toInt(), mod.size.toInt()), input.readAllBytes())
            }
        }
    }

    @Test
    fun `errors never leak a file outside the current ready room`() {
        val mod = artifact()
        val cases = listOf(
            Triple(null, request(0, 1), "NO_ROOM"),
            Triple(room(listOf(mod)).copy(status = "preparing"), request(0, 1), "PREPARING"),
            Triple(room(listOf(mod)).copy(checksum = null), request(0, 1), "PREPARING"),
            Triple(room(listOf(mod)).copy(status = "error"), request(0, 1), "INTERNAL_ERROR"),
            Triple(room(emptyList()), fileRequest(mod.sha256, 0), "NOT_FOUND"),
            Triple(room(listOf(mod)), fileRequest(mod.sha256, -1), "BAD_REQUEST"),
            Triple(room(listOf(mod)), fileRequest(mod.sha256, mod.size + 1), "BAD_REQUEST"),
            Triple(room(listOf(mod)), request(Int.MAX_VALUE, 1), "BAD_REQUEST"),
            Triple(room(listOf(mod)), request(0, 99), "BAD_REQUEST"),
        )
        cases.forEach { (snapshot, bytes, expected) ->
            exchange(snapshot, bytes) { input ->
                assertTrue(input.readInt() <= 16 * 1024)
                assertEquals(4, input.readInt())
                assertEquals(expected, input.string())
                assertEquals(-1, input.read())
            }
        }
    }

    @Test
    fun `both versions expose manifest outside lobby but reject file requests`() {
        val mod = artifact()
        for (version in 1..2) {
            val playing = room(listOf(mod)).copy(lobby = false)
            exchange(playing, request(0, 1), version) { input ->
                input.readInt()
                assertEquals(2, input.readInt())
                assertEquals(version, input.readInt())
                assertEquals("176", input.string())
                assertEquals("session:3", input.string())
                assertEquals("ready", input.string())
                assertFalse(input.readBoolean())
                assertEquals(-123L, input.readLong())
                assertEquals(1, input.readInt())
                assertEquals(mod.name, input.string())
                assertEquals(mod.size, input.readLong())
                assertArrayEquals(hashBytes(mod.sha256), input.readNBytes(32))
                assertEquals(-1, input.read())
            }
            exchange(playing, fileRequest(mod.sha256, 17), version) { input ->
                input.readInt()
                assertEquals(4, input.readInt())
                assertEquals("NOT_LOBBY", input.string())
            }
            listOf(playing.copy(status = "preparing") to "PREPARING", playing.copy(status = "error") to "INTERNAL_ERROR").forEach { (snapshot, expected) ->
                exchange(snapshot, request(0, 1), version) { input ->
                    input.readInt()
                    assertEquals(4, input.readInt())
                    assertEquals(expected, input.string())
                }
            }
        }
    }

    private fun artifact(): SyncArtifact {
        val bytes = ByteArray(128 * 1024) { (it * 13).toByte() }
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val file = directory.resolve("$hash.rwmod")
        Files.write(file, bytes)
        return SyncArtifact("中文模组", bytes.size.toLong(), hash, file)
    }
    private fun room(mods: List<SyncArtifact>) = DirectSyncRoom("session:3", "ready", "176", true, -123, mods)
    private fun request(length: Int, kind: Int, payload: DataOutputStream.() -> Unit = {}) = ByteArrayOutputStream().also {
        DataOutputStream(it).use { out -> out.writeInt(length); out.writeInt(kind); out.payload() }
    }.toByteArray()
    private fun fileRequest(hash: String, offset: Long) = request(40, 3) { write(hashBytes(hash)); writeLong(offset) }
    private fun hashBytes(hash: String) = ByteArray(32) { hash.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun DataInputStream.string(): String = readNBytes(readInt()).toString(Charsets.UTF_8)
    private fun exchange(room: DirectSyncRoom?, request: ByteArray, version: Int = 1, check: (DataInputStream) -> Unit) {
        ServerSocket(0, 8, InetAddress.getLoopbackAddress()).use { server ->
            val executor = Executors.newSingleThreadExecutor()
            val served = executor.submit { server.accept().use { socket ->
                if (version == 1) DirectModSyncProtocol.serve(socket) { room }
                else DirectModSyncProtocol.serveV2(socket, { room }, object : DirectModSyncProtocol.LeaseAuthority {
                    override fun reserve(scope: String, token: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> = RoomResult.Rejected(RoomFailure.NOT_READY)
                    override fun renew(scope: String, token: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> = RoomResult.Rejected(RoomFailure.NOT_READY)
                    override fun release(scope: String, token: String): RoomResult<Unit> = RoomResult.Rejected(RoomFailure.NOT_READY)
                })
            } }
            try {
                Socket(InetAddress.getLoopbackAddress(), server.localPort).use { socket ->
                    socket.soTimeout = 5_000
                    socket.getOutputStream().write(request)
                    check(DataInputStream(socket.getInputStream()))
                }
                served.get(5, TimeUnit.SECONDS)
            } finally { executor.shutdownNow() }
        }
    }
}
