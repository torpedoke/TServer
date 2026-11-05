package tserver.headless.official115

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.Socket

/** Bounded packet-110 decoding; no client assertion becomes an authenticated identity. */
internal class Official115RegistrationCodec(private val packetType: Class<*>, private val connectionType: Class<*>) {
    private val type = packetType.getField("b")
    private val connection = packetType.getField("a")
    private val payload = packetType.getField("c")
    private val query = connectionType.getField("o")
    private val socket = connectionType.getField("d")
    private val closing = connectionType.getDeclaredField("a").apply { check(trySetAccessible()) }
    private val constructor = packetType.getConstructor(Int::class.javaPrimitiveType)

    fun type(packet: Any): Int = type.getInt(packet)
    fun connection(packet: Any): Any? = connection.get(packet)
    fun payload(packet: Any): ByteArray = (payload.get(packet) as? ByteArray) ?: error("Missing registration payload")
    fun metadata(raw: Any): Metadata {
        require(connectionType.isInstance(raw))
        val address = (socket.get(raw) as? Socket)?.inetAddress?.hostAddress
        return Metadata(query.get(raw) as? String, address)
    }
    fun live(raw: Any): Boolean = !closing.getBoolean(raw) && (socket.get(raw) as? Socket)?.isClosed != true
    fun copy(raw: Any, bytes: ByteArray): Any = constructor.newInstance(110).also {
        connection.set(it, raw)
        // Internal caller already owns this defensive copy; retain only one bounded payload.
        payload.set(it, bytes)
    }

    data class Metadata(val query: String?, val remoteAddress: String?)
    data class Decoded(val claimedName: String, val clientFingerprint: String?)
    companion object {
        // Official receive code also caps unregistered connections at 10000 bytes.
        const val MAX_PACKET_BYTES = 10000
        fun decode(bytes: ByteArray): Decoded {
            require(bytes.size in 1..MAX_PACKET_BYTES)
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readUTF() == "com.corrodinggames.rts")
                val version = input.readInt()
                require(version in 0..5) { "Unsupported registration schema" }
                input.readInt() // ORIGINAL engine still validates game version
                input.readInt()
                val name = input.readUTF()
                require(name.length <= 20)
                if (input.readBoolean()) input.readUTF() // password: never retained in published facts
                if (version >= 1) input.readUTF()
                val fingerprint = if (version >= 2) input.readUTF().also { require(it.length <= 256) } else null
                if (version >= 3) input.readInt() // ORIGINAL checksum branch is untouched
                if (version >= 4) input.readUTF()
                if (version >= 5) input.readUTF()
                require(input.available() == 0)
                return Decoded(name, fingerprint)
            }
        }
    }
}
