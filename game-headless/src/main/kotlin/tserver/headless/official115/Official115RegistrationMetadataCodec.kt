package tserver.headless.official115

import java.io.ByteArrayInputStream
import java.io.DataInputStream

/** Official packet 110 metadata, not an account or proof of authentication. */
object Official115RegistrationMetadataCodec {
    // The official receiver also caps unregistered packets at 10000 bytes.
    const val MAX_PACKET_BYTES = 10000
    data class Decoded(val claimedName: String, val clientFingerprint: String?)

    fun decode(bytes: ByteArray): Decoded {
        require(bytes.size in 1..MAX_PACKET_BYTES) { "Invalid registration size" }
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            require(input.readUTF() == "com.corrodinggames.rts") { "Invalid registration identifier" }
            val version = input.readInt()
            require(version in 0..5) { "Unsupported registration schema" }
            input.readInt() // Game version; engine admission still validates compatibility.
            input.readInt() // Build version.
            val name = input.readUTF()
            require(name.length <= 20 && validUnicode(name)) { "Invalid registration name" }
            val hasPassword = input.readUnsignedByte()
            require(hasPassword in 0..1) { "Invalid registration password marker" }
            if (hasPassword == 1) input.readUTF() // Server password hash: never published or used for Entry auth.
            if (version >= 1) input.readUTF() // Platform/package, NOT an AI or authentication flag.
            val fingerprint = if (version >= 2) input.readUTF().also {
                require(it.length <= 256 && validUnicode(it)) { "Invalid registration fingerprint" }
            } else null
            if (version >= 3) input.readInt() // Unit checksum.
            if (version >= 4) input.readUTF() // Challenge response.
            if (version >= 5) input.readUTF() // Additional challenge response.
            require(input.available() == 0) { "Trailing registration data" }
            return Decoded(name, fingerprint)
        }
    }

    private fun validUnicode(text: String): Boolean = text.indices.none { index ->
        val char = text[index]
        Character.isHighSurrogate(char) && (index + 1 == text.length || !Character.isLowSurrogate(text[index + 1])) ||
            Character.isLowSurrogate(char) && (index == 0 || !Character.isHighSurrogate(text[index - 1]))
    }
}
