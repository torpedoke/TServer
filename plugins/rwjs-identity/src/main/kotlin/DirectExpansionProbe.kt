package tserver.plugins.extraction.identity

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.util.HexFormat

/** Read one bounded GET_MANIFEST frame from this room's local Direct port, never fetching the archive. */
internal class DirectExpansionProbe(port: Int) : ExpansionProbe {
    private val address = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port)

    override fun digest(sessionId: String, generation: Long): String? = try {
        val deadline = System.nanoTime() + 1_000_000_000L
        SocketChannel.open().use { channel -> Selector.open().use { selector ->
            channel.configureBlocking(false)
            val key = channel.register(selector, 0)
            fun remaining(): Long {
                val nanos = deadline - System.nanoTime()
                if (nanos <= 0 || Thread.currentThread().isInterrupted) throw SocketTimeoutException()
                return nanos
            }
            fun await(op: Int) {
                key.interestOps(op)
                selector.select((remaining() + 999_999) / 1_000_000)
                selector.selectedKeys().clear()
            }
            fun read(size: Int): ByteBuffer {
                val buf = ByteBuffer.allocate(size)
                while (buf.hasRemaining()) {
                    remaining()
                    when (channel.read(buf)) { -1 -> throw java.io.EOFException(); 0 -> await(SelectionKey.OP_READ) }
                }
                return buf.flip()
            }
            if (!channel.connect(address)) while (!channel.finishConnect()) await(SelectionKey.OP_CONNECT)
            val request = ByteBuffer.allocate(16).put("TXJSMD4\n".toByteArray(Charsets.US_ASCII)).putInt(0).putInt(1).flip()
            while (request.hasRemaining()) { remaining(); if (channel.write(request) == 0) await(SelectionKey.OP_WRITE) }
            val header = read(8)
            val length = header.int
            require(header.int == 2 && length in 1..16_384)
            val digest = parseManifest(read(length), "$sessionId:$generation")
            remaining()
            digest
        } }
    } catch (_: Exception) { null }

    private fun parseManifest(frame: ByteBuffer, scope: String): String? {
        fun field(): String {
            val size = frame.int
            require(size in 0..frame.remaining())
            val slice = frame.slice(frame.position(), size)
            frame.position(frame.position() + size)
            return Charsets.UTF_8.newDecoder().decode(slice).toString()
        }
        if (frame.int != 4) return null
        field() // game version
        if (field() != scope || field() != "ready") return null
        frame.get() // lobby flag; in-match snapshots are valid too
        if (frame.long == -1L || frame.int != 0) return null
        field(); field(); frame.int // instance, phase, capabilities
        val revision = field()
        if (revision.length != 64) return null // ordinary rooms advertise an empty revision
        field(); field(); field() // archive name, media type, version
        if (frame.long !in 1L..1_073_741_824L || frame.remaining() != 32) return null
        val hash = ByteArray(32).also(frame::get)
        return revision.takeIf { it == HexFormat.of().formatHex(hash) }
    }
}
