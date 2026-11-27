package tserver.plugins.extraction.identity

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DirectExpansionProbeTest {
    private val hash = "ab".repeat(32)
    private fun manifest(scope: String = "房间:7", status: String = "ready", revision: String = hash,
        size: Long = 128, mods: Int = 0, checksum: Long = 0): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out ->
            fun text(s: String) { val b=s.toByteArray(); out.writeInt(b.size); out.write(b) }
            out.writeInt(4); text("1.15"); text(scope); text(status); out.writeBoolean(false); out.writeLong(checksum)
            out.writeInt(mods); text("instance"); text("in_match"); out.writeInt(0); text(revision)
            text("地图🚀"); text("application/zip"); text("1.0"); out.writeLong(size); out.write(HexFormat.of().parseHex(hash))
        }
    }.toByteArray()

    private fun probe(serve: (Socket) -> Unit): String? = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
        val pool = Executors.newSingleThreadExecutor()
        try {
            val task = pool.submit { server.accept().use { s ->
                s.soTimeout=3000
                val data=DataInputStream(s.getInputStream())
                assertArrayEquals("TXJSMD4\n".toByteArray(),data.readNBytes(8)); assertEquals(0,data.readInt()); assertEquals(1,data.readInt()); serve(s)
            } }
            DirectExpansionProbe(server.localPort).digest("房间",7).also { task.get(4,TimeUnit.SECONDS) }
        } finally { pool.shutdownNow() }
    }

    @Test fun onlyMatchingCompleteManifestsAreReported() {
        fun answer(bytes: ByteArray, type: Int = 2, length: Int = bytes.size) = probe { socket ->
            DataOutputStream(socket.getOutputStream()).apply { writeInt(length); writeInt(type); write(bytes); flush() }
        }
        assertEquals(hash,answer(manifest()))
        for (invalid in listOf(manifest(scope="房间:6"),manifest(status="preparing"),manifest(revision="ab"),
                manifest(revision="cd".repeat(32)),manifest(size=0),manifest(size=1_073_741_825),manifest(mods=1),
                manifest(checksum=-1),manifest()+0.toByte(),manifest().dropLast(1).toByteArray())) assertNull(answer(invalid))
        assertNull(answer(byteArrayOf(),length=16_385)); assertNull(answer(byteArrayOf(),type=4,length=1))
    }

    @Test fun incompleteResponseDoesNotWaitForPeerToClose() {
        assertNull(probe { socket ->
            socket.getOutputStream().write(0) // partial frame, stall until the client closes it
            assertEquals(-1,socket.getInputStream().read())
        })
    }
}
