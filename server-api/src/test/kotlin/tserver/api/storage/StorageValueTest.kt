package tserver.api.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.io.CallbackTarget
import tserver.api.io.HostCallback

class StorageValueTest {
    private val sink = object : CallbackTarget {}.sink<StorageWriteResult> {}

    @Test
    fun `sql rows and bytes are copied and column lookup ignores case`() {
        val bytes = byteArrayOf(1, 2)
        val value = SqlValue.Bytes(bytes)
        bytes[0] = 9
        assertEquals(listOf<Byte>(1, 2), value.copyBytes().toList())

        val row = SqlRow(listOf(SqlValue.Text("alice"), value))
        val rows = SqlRows(listOf("name", "blob"), listOf(row))
        assertEquals(0, rows.columnIndex("name"))
        assertEquals(0, rows.columnIndex("NAME"))
        assertNotSame(value.copyBytes(), value.copyBytes())
    }

    @Test
    fun `invalid keys bounds and result shapes are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            MutationKey("bad key", "a".repeat(64))
        }
        assertThrows(IllegalArgumentException::class.java) {
            MutationKey("valid", "not-a-digest")
        }
        assertThrows(IllegalArgumentException::class.java) {
            QuerySpec("SELECT 1", emptyList(), 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SqlRows(listOf("a", "a"), emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SqlRows(listOf("a"), listOf(SqlRow(emptyList())))
        }
    }

    @Test
    fun `unsupported storage rejects every operation`() {
        val storage = PluginStorage.Unsupported
        assertEquals(StorageStatus.UNSUPPORTED, storage.status())
        assertTrue(
            storage.write(
                MutationKey("m1", "a".repeat(64)),
                StorageOptions(1_000, 1024),
                sink,
            ) {} is StorageSubmission.Rejected,
        )
    }
}
