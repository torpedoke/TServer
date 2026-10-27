package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Properties

/**
 * 宿主 `PluginCatalog` 只接受 `api-version=1`，写错版本会让整个插件在真实服务端被拒绝加载，
 * 而单元测试不会经过描述符解析，所以这里单独固定描述符。
 */
class RoomPluginDescriptorTest {
    @Test
    fun `descriptor matches the host plugin contract`() {
        val text = checkNotNull(javaClass.getResourceAsStream("/tserver-plugin.properties")).use {
            it.readBytes().toString(Charsets.UTF_8)
        }
        val properties = Properties().apply { load(text.reader()) }
        assertEquals("1", properties.getProperty("api-version"))
        assertEquals("tserver-search-withdraw", properties.getProperty("id"))
        assertEquals("tserver.plugins.extraction.room.ExtractionRoomPlugin", properties.getProperty("main"))
        assertEquals("direct,broadcast", properties.getProperty("message-access"))
    }
}
