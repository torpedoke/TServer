package tserver.web.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.web.WebInputException
import tserver.api.web.WebInputFailure
import tserver.api.web.WebJson
import java.math.BigDecimal

class WebJsonCodecTest {
    private val codec = WebJsonCodec()

    private fun parse(text: String): WebJson = codec.parse(text.toByteArray(Charsets.UTF_8))

    private fun encode(value: WebJson, maxBytes: Int = 64 * 1024): String =
        codec.encode(value, maxBytes).toString(Charsets.UTF_8)

    private fun assertInvalidJson(text: String) {
        val error = assertThrows(WebInputException::class.java) { parse(text) }
        assertEquals(WebInputFailure.INVALID_JSON, error.reason)
    }

    @Test
    fun `round trips nested values in declaration order`() {
        val text = """{"a":1,"b":[true,null,"x"],"c":{"d":-2.5}}"""
        assertEquals(text, encode(parse(text)))
    }

    @Test
    fun `empty body is invalid json`() {
        assertInvalidJson("   ")
    }

    @Test
    fun `duplicate keys are rejected`() {
        assertInvalidJson("""{"a":1,"a":2}""")
        assertInvalidJson("""{"a":{"b":1,"b":2}}""")
    }

    @Test
    fun `trailing content is rejected`() {
        assertInvalidJson("""{"a":1} {"b":2}""")
        assertInvalidJson("""1 2""")
    }

    @Test
    fun `strict mode rejects lenient syntax`() {
        assertInvalidJson("{'a':1}")
        assertInvalidJson("{a:1}")
        assertInvalidJson("[1,]")
        assertInvalidJson("NaN")
        assertInvalidJson("01")
        assertInvalidJson("Infinity")
    }

    @Test
    fun `depth and node budgets are enforced`() {
        val shallow = WebJsonCodec(maxDepth = 3)
        // 根容器是第 1 层，最内层标量算第 4 层，超过 maxDepth=3。
        val error = assertThrows(WebInputException::class.java) {
            shallow.parse("[[[1]]]".toByteArray(Charsets.UTF_8))
        }
        assertEquals(WebInputFailure.INVALID_JSON, error.reason)
        assertEquals("""[[1]]""", shallow.encode(shallow.parse("[[1]]".toByteArray()), 1024).toString(Charsets.UTF_8))

        val small = WebJsonCodec(maxNodes = 4)
        assertThrows(WebInputException::class.java) { small.parse("[1,2,3,4]".toByteArray()) }
        small.parse("[1,2,3]".toByteArray())
    }

    @Test
    fun `invalid utf8 and unpaired surrogates are rejected`() {
        val invalidUtf8 = byteArrayOf(0x7B, 0x22, 0x61, 0x22, 0x3A, 0x22, 0xC3.toByte(), 0x28, 0x22, 0x7D)
        val utf8Error = assertThrows(WebInputException::class.java) { codec.parse(invalidUtf8) }
        assertEquals(WebInputFailure.INVALID_UTF8, utf8Error.reason)

        assertInvalidJson("\"\\ud800\"")
        assertInvalidJson("""{"\udc00":1}""")
    }

    @Test
    fun `extreme exponents are rejected instead of expanding`() {
        assertInvalidJson("1e1000000000")
        assertInvalidJson("1e-1000000000")
    }

    @Test
    fun `response budget is enforced while encoding`() {
        val value = WebJson.String("x".repeat(64))
        assertThrows(WebResponseEncodingException::class.java) { codec.encode(value, 8) }
        assertEquals(66, codec.encode(value, 1024).size)
    }

    @Test
    fun `response depth and node budgets are enforced`() {
        val deep = WebJson.Array(listOf(WebJson.Array(listOf(WebJson.Array(listOf(WebJson.Null))))))
        val shallow = WebJsonCodec(maxDepth = 2)
        assertThrows(WebResponseEncodingException::class.java) { shallow.encode(deep, 1024) }

        val nodes = WebJsonCodec(maxNodes = 2)
        assertThrows(WebResponseEncodingException::class.java) {
            nodes.encode(WebJson.Array(listOf(WebJson.Null, WebJson.Null, WebJson.Null)), 1024)
        }
    }

    @Test
    fun `numbers use plain tostring and never expand exponents`() {
        assertEquals("1E+3", encode(WebJson.Number(BigDecimal("1E+3"))))
        assertEquals("1E-100", encode(WebJson.Number(BigDecimal("1E-100"))))
        // 超出指数预算时直接拒绝，不会尝试构造巨大的十进制字符串。
        assertThrows(WebResponseEncodingException::class.java) {
            codec.encode(WebJson.Number(BigDecimal("1E-100000")), 1024)
        }
    }

    @Test
    fun `response strings with unpaired surrogates are rejected`() {
        val broken = WebJson.String(String(charArrayOf('\uD800')))
        assertThrows(WebResponseEncodingException::class.java) { codec.encode(broken, 1024) }
    }

    @Test
    fun `response encoding failures are not reported as input errors`() {
        val broken = WebJson.Object(linkedMapOf("bad" to WebJson.String(String(charArrayOf('\uDC00')))))
        // 必须是编码错误（映射 500），不能是 WebInputException（映射 400）。
        assertThrows(WebResponseEncodingException::class.java) { codec.encode(broken, 1024) }
    }

    @Test
    fun `bounded writer keeps surrogate pairs across write calls`() {
        val emoji = "\uD83D\uDE00"
        val writer = BoundedUtf8Writer(16)
        writer.write(charArrayOf('\uD83D'), 0, 1)
        writer.write(charArrayOf('\uDE00'), 0, 1)
        writer.flush()
        assertArrayEquals(emoji.toByteArray(Charsets.UTF_8), writer.toByteArray())
        assertEquals(4, writer.toByteArray().size)
    }

    @Test
    fun `bounded writer counts utf8 bytes for the budget`() {
        val writer = BoundedUtf8Writer(3)
        assertThrows(WebResponseEncodingException::class.java) {
            writer.write(charArrayOf('\uD83D', '\uDE00'), 0, 2)
        }
    }

    @Test
    fun `bounded writer rejects a genuinely lone surrogate`() {
        val writer = BoundedUtf8Writer(16)
        assertThrows(WebResponseEncodingException::class.java) {
            writer.write(charArrayOf('\uD800', 'a'), 0, 2)
        }
    }

    @Test
    fun `null is preserved as a json value`() {
        assertEquals("null", encode(WebJson.Null))
        assertEquals("""{"a":null}""", encode(parse("""{"a":null}""")))
    }
}
