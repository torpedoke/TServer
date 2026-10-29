package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Properties

/** 同 room 侧：宿主只接受 `api-version=1` 与 `lifecycle=application`。 */
class WebPluginDescriptorTest {
    @Test
    fun `descriptor matches the host plugin contract`() {
        val text = checkNotNull(javaClass.getResourceAsStream("/tserver-plugin.properties")).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        val properties = Properties().apply { load(text.reader()) }
        assertEquals("1", properties.getProperty("api-version"))
        assertEquals("tserver-search-withdraw-web", properties.getProperty("id"))
        assertEquals("application", properties.getProperty("lifecycle"))
        assertEquals("sw", properties.getProperty("web-path"))
        assertEquals("tserver.plugins.extraction.web.ExtractionWebPlugin", properties.getProperty("main"))
    }
}
