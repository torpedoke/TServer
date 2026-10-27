package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Official115ChecksumAdmissionTest {
    @Test
    fun `only matching owner name and ip can bypass a checksum mismatch`() {
        val owner = Any()
        val connection = Any()
        Official115ChecksumAdmission.install(owner, Official115ChecksumAdmissionPolicy { actual, name, ip ->
            actual === connection &&
            name == "Alice" && ip == "192.168.1.20"
        })
        try {
            assertTrue(Official115ChecksumAdmission.allow(owner, connection, "Alice", "192.168.1.20", 1, 2))
            assertFalse(Official115ChecksumAdmission.allow(owner, connection, "Alice", "192.168.1.21", 1, 2))
            assertFalse(Official115ChecksumAdmission.allow(owner, connection, "Bob", "192.168.1.20", 1, 2))
            assertFalse(Official115ChecksumAdmission.allow(Any(), connection, "Alice", "192.168.1.20", 1, 2))
            // 相等始终放行，且不需要 Presence。
            assertTrue(Official115ChecksumAdmission.allow(Any(), connection, "Bob", null, 7, 7))
        } finally {
            Official115ChecksumAdmission.clear(owner)
        }
        assertFalse(Official115ChecksumAdmission.allow(owner, connection, "Alice", "192.168.1.20", 1, 2))
    }
}
