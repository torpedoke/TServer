package tserver.plugins.admin

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.application.ApplicationPlugin
import java.util.Properties

class AdminPanelDescriptorTest {
    private fun descriptor(): Properties {
        val stream = javaClass.classLoader.getResourceAsStream("tserver-plugin.properties")
        assertNotNull(stream, "缺少 tserver-plugin.properties")
        return Properties().also { properties ->
            stream!!.reader(Charsets.UTF_8).use { reader -> properties.load(reader) }
        }
    }

    @Test
    fun `descriptor declares application lifecycle and server access`() {
        val properties = descriptor()

        assertEquals("tserver-admin", properties.getProperty("id"))
        assertEquals("TServer Admin", properties.getProperty("name"))
        assertEquals(tserver.api.PluginApiLevel.CURRENT.toString(), properties.getProperty("api-version"))
        assertEquals("application", properties.getProperty("lifecycle"))
        assertEquals("admin", properties.getProperty("web-path"))
        assertEquals("tserver.plugins.admin.AdminPanelPlugin", properties.getProperty("main"))
        assertEquals(
            setOf("server.read", "room.manage"),
            properties.getProperty("server-access").split(",").map { it.trim() }.toSet(),
        )
    }

    @Test
    fun `entry point is an application plugin with a public no-arg constructor`() {
        val type = Class.forName("tserver.plugins.admin.AdminPanelPlugin")

        assertTrue(ApplicationPlugin::class.java.isAssignableFrom(type))
        assertNotNull(type.getConstructor())
    }

    @Test
    fun `panel page is bundled without external resources`() {
        val page = javaClass.classLoader.getResource("panel/index.html")
        assertNotNull(page, "缺少 panel/index.html")
        val html = page!!.readText(Charsets.UTF_8)

        assertTrue(html.contains("TServer 管理面板"))
        assertTrue(html.contains("app.js"))
        assertTrue(html.contains("panel.css"))
        assertFalse(html.contains("<script>("))
        assertFalse(html.contains("http://"))
        assertFalse(html.contains("https://"))

        val script = javaClass.classLoader.getResource("panel/app.js")
        assertNotNull(script, "缺少 panel/app.js")
        val javascript = script!!.readText(Charsets.UTF_8)
        assertTrue(javascript.contains("Idempotency-Key"))
        assertTrue(javascript.contains("textContent"))
        assertFalse(javascript.contains("innerHTML"))
        assertFalse(javascript.contains("localStorage"))
        assertTrue(javascript.contains("sessionStorage"))
    }

    @Test
    fun `panel page observes long operations and fences stale identities`() {
        val page = javaClass.classLoader.getResource("panel/index.html")
        assertNotNull(page, "缺少 panel/index.html")
        val sourceRoot = java.nio.file.Paths.get(page!!.toURI()).parent.parent.parent.parent.parent
        val javascript = java.nio.file.Files.readString(sourceRoot.resolve("web/main.ts"), Charsets.UTF_8)

        assertTrue(javascript.contains("OBSERVATION_GRACE_MS"))
        assertTrue(javascript.contains("已超出本次观察期"))
        assertTrue(javascript.contains("pollIntervalMs"))
        assertTrue(javascript.contains("StaleRequest"))
        assertTrue(javascript.contains("state.epoch"))
        assertTrue(javascript.contains("pollSeq"))
        assertFalse(javascript.contains("attempts < 20"))
    }
}
