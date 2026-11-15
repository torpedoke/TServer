package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

class Official115RegistrationMetadataCodecTest {
    private fun packet(schema: Int, name: String = " 中文😀 ", fingerprint: String = "untrusted", password: Boolean = false,
        passwordHash: String = "server-password-hash", extraChallenge: String = "challenge-two"): ByteArray =
        ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use {
            it.writeUTF("com.corrodinggames.rts"); it.writeInt(schema); it.writeInt(176); it.writeInt(176)
            it.writeUTF(name); it.writeBoolean(password)
            if (password) it.writeUTF(passwordHash)
            if (schema >= 1) it.writeUTF("AI")
            if (schema >= 2) it.writeUTF(fingerprint)
            if (schema >= 3) it.writeInt(123)
            if (schema >= 4) it.writeUTF("challenge-one")
            if (schema >= 5) it.writeUTF(extraChallenge)
        } }.toByteArray()

    @Test fun `official schemas preserve claimed names and ignore server passwords and AI platform claims`() {
        for (schema in 0..5) for (password in listOf(false, true)) {
            val decoded = Official115RegistrationMetadataCodec.decode(packet(schema, password = password))
            assertEquals(" 中文😀 ", decoded.claimedName)
            assertEquals(if (schema >= 2) "untrusted" else null, decoded.clientFingerprint)
            assertFalse(decoded.toString().contains("server-password-hash"))
            assertFalse(decoded.toString().contains("AI"))
        }
    }

    @Test fun `all truncations oversized payloads schemas names and trailing bytes fail closed`() {
        val valid = packet(5, password = true)
        for (length in valid.indices) {
            assertThrows(Exception::class.java) { Official115RegistrationMetadataCodec.decode(valid.copyOf(length)) }
        }
        for (invalid in listOf(ByteArray(10001), packet(-1), packet(6), packet(5, name = "a".repeat(21)),
            packet(5, fingerprint = "x".repeat(257)), packet(5, name = "\uD800"),
            packet(5, fingerprint = "\uDC00"), valid + byteArrayOf(1))) {
            assertThrows(IllegalArgumentException::class.java) { Official115RegistrationMetadataCodec.decode(invalid) }
        }
    }

    @Test fun `modified UTF wire encoding accepts supplementary characters and rejects malformed data`() {
        val bytes = packet(0, name = "😀".repeat(10))
        assertEquals("😀".repeat(10), Official115RegistrationMetadataCodec.decode(bytes).claimedName)
        // The first UTF string begins after its two-byte length prefix.
        bytes[2] = 0xff.toByte()
        assertThrows(java.io.UTFDataFormatException::class.java) { Official115RegistrationMetadataCodec.decode(bytes) }
    }

    @Test fun `optional password has a canonical boolean marker not an AI flag`() {
        val bytes = packet(0)
        bytes[bytes.lastIndex] = 2
        assertThrows(IllegalArgumentException::class.java) { Official115RegistrationMetadataCodec.decode(bytes) }
    }

    @Test fun `every schema rejects every truncated prefix and trailing data`() {
        for (schema in 0..5) for (password in listOf(false, true)) {
            val valid = packet(schema, password = password)
            for (length in valid.indices) {
                assertThrows(Exception::class.java) { Official115RegistrationMetadataCodec.decode(valid.copyOf(length)) }
            }
            assertThrows(IllegalArgumentException::class.java) {
                Official115RegistrationMetadataCodec.decode(valid + byteArrayOf(0))
            }
        }
    }

    @Test fun `packet and fingerprint limits accept the boundary and reject overflow`() {
        val base = packet(5)
        val limit = Official115RegistrationMetadataCodec.MAX_PACKET_BYTES
        val exact = packet(5, extraChallenge = "x".repeat(limit - base.size + "challenge-two".length))
        assertEquals(limit, exact.size)
        assertEquals(" 中文😀 ", Official115RegistrationMetadataCodec.decode(exact).claimedName)
        assertThrows(IllegalArgumentException::class.java) { Official115RegistrationMetadataCodec.decode(exact + byteArrayOf(0)) }
        assertEquals("x".repeat(256), Official115RegistrationMetadataCodec.decode(packet(5, fingerprint = "x".repeat(256))).clientFingerprint)
    }

    @Test fun `password values never enter decoded metadata and noncanonical markers fail`() {
        for (schema in 0..5) {
            val absent = Official115RegistrationMetadataCodec.decode(packet(schema))
            val present = Official115RegistrationMetadataCodec.decode(packet(schema, password = true, passwordHash = "private-server-password"))
            val different = Official115RegistrationMetadataCodec.decode(packet(schema, password = true, passwordHash = "another-private-password"))
            assertEquals(absent, present)
            assertEquals(present, different)
            assertFalse(present.toString().contains("private"))
            assertEquals(setOf("claimedName", "clientFingerprint"), present.javaClass.declaredFields.map { it.name }.toSet())
            for (marker in listOf(2, 127, 255)) {
                val bytes = packet(schema)
                bytes[packet(0).lastIndex] = marker.toByte()
                assertThrows(IllegalArgumentException::class.java) { Official115RegistrationMetadataCodec.decode(bytes) }
            }
        }
    }

    @Test fun `unpaired surrogates and malformed password encoding fail without exposing passwords`() {
        for (name in listOf("\uD800x", "x\uDC00", "\uDC00\uD800")) {
            assertThrows(IllegalArgumentException::class.java) { Official115RegistrationMetadataCodec.decode(packet(5, name = name)) }
            assertThrows(IllegalArgumentException::class.java) { Official115RegistrationMetadataCodec.decode(packet(5, fingerprint = name)) }
        }
        val malformedPassword = packet(5, password = true, passwordHash = "private-server-password")
        // Skip identifier/header/name, password marker and password UTF length prefix.
        malformedPassword[packet(0).lastIndex + 3] = 0xff.toByte()
        val failure = assertThrows(java.io.UTFDataFormatException::class.java) {
            Official115RegistrationMetadataCodec.decode(malformedPassword)
        }
        assertFalse(failure.toString().contains("private-server-password"))
    }
}
