package tserver.plugins.extraction.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import tserver.api.storage.MutationKey
import tserver.api.storage.RowExpectation
import tserver.api.storage.SqlCommand
import tserver.api.storage.SqlValue
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionStep

class CanonicalTransactionCodecTest {
    @Test
    fun `round trip is byte stable across all sql value types`() {
        val request = transaction(42)
        val encoded = CanonicalTransactionCodec.encode(request)
        val decoded = CanonicalTransactionCodec.decode(encoded)

        assertArrayEquals(encoded, CanonicalTransactionCodec.encode(decoded))
        assertEquals(request.key, decoded.key)
        assertEquals(request.steps.size, decoded.steps.size)
        assertEquals(RowExpectation.Between(1, 2), decoded.steps[0].expect)
        assertEquals(
            listOf(
                SqlValue.Text("text"),
                SqlValue.Integer(42),
                SqlValue.Real(1.5),
                SqlValue.Null,
            ),
            decoded.steps[0].command.bindings.take(4),
        )
        assertArrayEquals(byteArrayOf(1, 2, 3), (decoded.steps[0].command.bindings[4] as SqlValue.Blob).value)
        assertEquals(CanonicalTransactionCodec.fingerprint(request), CanonicalTransactionCodec.fingerprint(decoded))
    }

    @Test
    fun `fingerprint changes with a bound value`() {
        assertNotEquals(
            CanonicalTransactionCodec.fingerprint(transaction(42)),
            CanonicalTransactionCodec.fingerprint(transaction(43)),
        )
    }

    @Test
    fun `decoder rejects trailing data`() {
        val encoded = CanonicalTransactionCodec.encode(transaction(42)) + byteArrayOf(9)
        assertThrows(IllegalArgumentException::class.java) {
            CanonicalTransactionCodec.decode(encoded)
        }
    }

    private fun transaction(value: Long) = TransactionRequest(
        MutationKey("settlement.apply:test:1"),
        listOf(
            TransactionStep(
                SqlCommand(
                    "UPDATE accounts SET coins = ? WHERE account_id = ?",
                    listOf(
                        SqlValue.Text("text"),
                        SqlValue.Integer(value),
                        SqlValue.Real(1.5),
                        SqlValue.Null,
                        SqlValue.Blob(byteArrayOf(1, 2, 3)),
                    ),
                ),
                RowExpectation.Between(1, 2),
            ),
            TransactionStep(
                SqlCommand("UPDATE settlements SET state = ? WHERE match_key = ?"),
                RowExpectation.Exactly(1),
            ),
        ),
    )
}
