package tserver.api.web

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WebValuesTest {
    @Test
    fun `response headers cannot be mutated through retained input collections`() {
        val values = mutableListOf("one")
        val headers = mutableMapOf("X-Probe" to values)
        val response = WebResponse(headers = headers)
        values += "two"
        headers.clear()
        assertEquals(listOf("one"), response.headers["X-Probe"])
        assertThrows(UnsupportedOperationException::class.java) {
            (response.headers["X-Probe"] as MutableList<String>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (response.headers as MutableMap<String, List<String>>).clear()
        }
    }

    @Test
    fun `response rejects header splitting and invalid names`() {
        for (value in listOf("ok\r\nInjected: yes", "bad\u0085value")) {
            assertThrows(IllegalArgumentException::class.java) {
                WebResponse(headers = mapOf("X-Probe" to listOf(value)))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WebResponse(headers = mapOf("Bad Header" to listOf("value")))
        }
    }

    @Test
    fun `response cannot override transport headers or duplicate names by case`() {
        for (name in listOf("Content-Length", "tRaNsFeR-EnCoDiNg", "Connection", "Content-Type")) {
            assertThrows(IllegalArgumentException::class.java) {
                WebResponse(headers = mapOf(name to listOf("value")))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WebResponse(headers = linkedMapOf("X-Probe" to listOf("one"), "x-probe" to listOf("two")))
        }
    }

    @Test
    fun `json containers own immutable copies of their input`() {
        val items = mutableListOf<WebJson>(WebJson.String("initial"))
        val array = WebJson.Array(items)
        val fields = mutableMapOf<String, WebJson>("items" to array)
        val json = WebJson.Object(fields)
        items.clear()
        fields.clear()
        assertEquals("initial", ((json.fields["items"] as WebJson.Array).values.single() as WebJson.String).value)
        assertThrows(UnsupportedOperationException::class.java) {
            (array.values as MutableList<WebJson>).clear()
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (json.fields as MutableMap<String, WebJson>).clear()
        }
    }
}
