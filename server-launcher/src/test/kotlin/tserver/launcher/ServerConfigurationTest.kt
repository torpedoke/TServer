package tserver.launcher

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ServerConfigurationTest {
    @Test
    fun `missing root keeps the official default port`() {
        val configuration = ServerConfiguration.load(null)
        assertEquals(5123, configuration.listenPort)
        assertTrue(configuration.allowControllerReturn)
        assertEquals(emptySet<String>(), configuration.disabledPlugins)
    }

    @Test
    fun `new config file is created in utf8 with the default port`(@TempDir root: Path) {
        val configuration = ServerConfiguration.load(root)
        assertEquals(5123, configuration.listenPort)
        val file = root.resolve("config/server.properties")
        val text = Files.readString(file, Charsets.UTF_8)
        assertTrue(text.contains("server.port=5123"))
        assertTrue(text.contains("修改后重启生效"))
    }

    @Test
    fun `legacy config without server port falls back to 5123`(@TempDir root: Path) {
        write(root, "room.allow_controller_return=false\nplugins.disabled=demo-plugin\n")
        val configuration = ServerConfiguration.load(root)
        assertEquals(5123, configuration.listenPort)
        assertEquals(false, configuration.allowControllerReturn)
        assertEquals(setOf("demo-plugin"), configuration.disabledPlugins)
    }

    @Test
    fun `explicit server port is parsed strictly`(@TempDir root: Path) {
        write(root, "server.port=6010\n")
        assertEquals(6010, ServerConfiguration.load(root).listenPort)

        // 前后空白允许；数值本身仍要落在 1..65535。
        write(root, "server.port= 65535 \n")
        assertEquals(65535, ServerConfiguration.load(root).listenPort)

        write(root, "server.port=1\n")
        assertEquals(1, ServerConfiguration.load(root).listenPort)
    }

    @Test
    fun `invalid server port values are rejected`(@TempDir root: Path) {
        listOf("0", "65536", "-1", "abc", "", "51 23", "5123.0", "1e3").forEach { value ->
            write(root, "server.port=$value\n")
            assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
        }
    }

    @Test
    fun `mods are disabled by default and explicit ids are parsed strictly`(@TempDir root: Path) {
        write(root, "server.port=5123\n")
        assertEquals(emptySet<String>(), ServerConfiguration.load(root).enabledMods)

        write(root, "mods.enabled=alpha, beta-2,alpha\n")
        assertEquals(setOf("alpha", "beta-2"), ServerConfiguration.load(root).enabledMods)

        write(root, "mods.enabled=../alpha\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
    }

    @Test
    fun `auto open defaults to true for legacy configs`(@TempDir root: Path) {
        write(root, "server.port=5123\n")
        assertTrue(ServerConfiguration.load(root).autoOpen)
        // 完全没有配置键时同样保持自动开房。
        assertTrue(ServerConfiguration.load(null).autoOpen)
    }

    @Test
    fun `auto open can be disabled explicitly`(@TempDir root: Path) {
        write(root, "room.auto_open=false\n")
        assertEquals(false, ServerConfiguration.load(root).autoOpen)

        write(root, "room.auto_open=true\n")
        assertTrue(ServerConfiguration.load(root).autoOpen)

        write(root, "room.auto_open=no\n")
        assertThrows(IllegalArgumentException::class.java) { ServerConfiguration.load(root) }
    }

    private fun write(root: Path, text: String) {
        val file = root.resolve("config/server.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, text, Charsets.UTF_8)
    }
}
