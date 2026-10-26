package tserver.api.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IoValueTest {
    @Test
    fun `list and bytes copy caller-owned arrays`() {
        val bytes = byteArrayOf(1, 2, 3)
        val value = IoValue.Bytes.of(bytes)
        bytes[0] = 9
        val copy = value.copyBytes()
        copy[1] = 8
        assertEquals(listOf<Byte>(1, 2, 3), value.copyBytes().toList())

        val items = arrayListOf<IoValue>(IoValue.Int64(1))
        val list = IoValue.list(items)
        items += IoValue.Int64(2)
        assertEquals(1, list.values.size)
    }

    @Test
    fun `validation counts encoded bytes and nested nodes`() {
        val value = IoValue.obj(
            linkedMapOf(
                "name" to IoValue.Text("server"),
                "scores" to IoValue.list(listOf(IoValue.Int64(1), IoValue.Int64(2))),
            ),
        )
        val result = IoValue.validate(value)
        assertTrue(result is IoValueValidation.Valid)
        result as IoValueValidation.Valid
        assertEquals(5, result.nodes)
        assertTrue(result.encodedBytes > 0)
    }

    @Test
    fun `validation rejects over byte node and depth limits`() {
        assertEquals(
            IoValueValidation.Rejected(IoFailure.RESULT_BUDGET_EXCEEDED),
            IoValue.validate(IoValue.Text("abcd"), maxBytes = 2),
        )
        assertEquals(
            IoValueValidation.Rejected(IoFailure.RESULT_LIMIT_EXCEEDED),
            IoValue.validate(IoValue.list(listOf(IoValue.Null, IoValue.Null)), maxNodes = 1),
        )
        var nested: IoValue = IoValue.Null
        repeat(3) { nested = IoValue.list(listOf(nested)) }
        assertEquals(
            IoValueValidation.Rejected(IoFailure.RESULT_LIMIT_EXCEEDED),
            IoValue.validate(nested, maxDepth = 2),
        )
    }

    @Test
    fun `bytes compare by content and unsupported io rejects`() {
        assertEquals(IoValue.Bytes.of(byteArrayOf(1)), IoValue.Bytes.of(byteArrayOf(1)))
        assertNotSame(IoValue.Bytes.of(byteArrayOf(1)), IoValue.Bytes.of(byteArrayOf(1)))
        val target = object : CallbackTarget {}
        val rejected = PluginIo.Unsupported.post(target, IoValue.Null) {}
        assertTrue(rejected is CallbackSubmission.Rejected)
        assertFalse((rejected as CallbackSubmission.Rejected).reason != IoFailure.UNSUPPORTED)
    }
}
