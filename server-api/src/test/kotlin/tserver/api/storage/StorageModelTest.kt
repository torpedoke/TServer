package tserver.api.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class StorageModelTest {
    @Test
    fun `empty result is valid and columns are case insensitive`() {
        val empty = SqlRows(listOf("player_id", "score"), emptyList())
        assertTrue(empty.rows.isEmpty())
        assertEquals(1, empty.columnIndex("SCORE"))

        val rows = SqlRows(
            listOf("player_id", "score"),
            listOf(SqlRow(listOf(SqlValue.Text("p1"), SqlValue.Integer(3)))),
        )
        assertEquals(SqlValue.Integer(3), rows.rows.single().value("SCORE"))
    }

    @Test
    fun `sql bytes are copied and receipts require canonical keys`() {
        val bytes = byteArrayOf(1, 2)
        val value = SqlValue.Bytes(bytes)
        bytes[0] = 9
        assertEquals(1, value.copyBytes()[0])
        assertNotSame(value.copyBytes(), value.copyBytes())

        val digest = "a".repeat(64)
        assertThrows(IllegalArgumentException::class.java) {
            CommitReceipt("source", "ranked", "match:1", digest, "")
        }
    }

    @Test
    fun `unsupported storage is explicit`() {
        assertEquals(StorageStatus.UNSUPPORTED, PluginStorage.Unsupported.status())
        assertEquals(DatabaseDialect.UNSUPPORTED, PluginStorage.Unsupported.dialect)
    }
}
