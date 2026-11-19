package tserver.launcher.bootstrap

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WebConfigurationTest {
    @Test
    fun `missing root keeps web disabled without creating files`() {
        val configuration = WebConfiguration.load(null)
        assertFalse(configuration.enabled)
        assertEquals("127.0.0.1", configuration.bindAddress)
        assertEquals(5124, configuration.port)
        assertEquals(setOf("server.read", "room.manage"), configuration.grantsFor("tserver-admin"))
        assertTrue(configuration.toString().contains("未设置"))
    }

    @Test
    fun `new file is written in utf8 and stays disabled by default`(@TempDir root: Path) {
        val configuration = WebConfiguration.load(root, emptyMap())
        assertFalse(configuration.enabled)
        val file = root.resolve("config/web.properties")
        val text = Files.readString(file, Charsets.UTF_8)
        assertTrue(text.contains("web.enabled=false"))
        assertTrue(text.contains("web.bind=127.0.0.1"))
        assertTrue(text.contains("web.port=5124"))
        assertTrue(text.contains("web.plugin_grants.tserver-admin=server.read,room.manage"))
    }

    @Test
    fun `enabled requires a long token without whitespace`(@TempDir root: Path) {
        write(root, "web.enabled=true\nweb.token=short\n")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WebConfiguration.load(root, emptyMap())
        }
        assertFalse(failure.message.orEmpty().contains("short"))

        write(root, "web.enabled=true\nweb.token=0123456789abcdef\n")
        assertEquals("0123456789abcdef", WebConfiguration.load(root, emptyMap()).serverConfig().token)

        write(root, "web.enabled=true\nweb.token=0123456789 abcdef\n")
        assertThrows(IllegalArgumentException::class.java) { WebConfiguration.load(root, emptyMap()) }
    }

    @Test
    fun `environment token overrides the file and is not echoed`(@TempDir root: Path) {
        write(root, "web.enabled=true\nweb.token=file-token-0123456789\n")
        val configuration = WebConfiguration.load(root, mapOf(WebConfiguration.ENV_TOKEN to "env-token-0123456789"))
        assertEquals("env-token-0123456789", configuration.serverConfig().token)
        assertFalse(configuration.toString().contains("env-token"))
        assertFalse(configuration.toString().contains("file-token"))

        // 环境变量显式清空时，启用状态下必须失败，而不是回落到文件 token。
        write(root, "web.enabled=true\nweb.token=file-token-0123456789\n")
        assertThrows(IllegalArgumentException::class.java) {
            WebConfiguration.load(root, mapOf(WebConfiguration.ENV_TOKEN to ""))
        }
    }

    @Test
    fun `port zero is allowed for isolated experiments`(@TempDir root: Path) {
        write(root, "web.enabled=true\nweb.port=0\nweb.token=0123456789abcdef\n")
        assertEquals(0, WebConfiguration.load(root, emptyMap()).port)
    }

    @Test
    fun `invalid values fail with the key name and never the token`(@TempDir root: Path) {
        // 0..65535 是合法范围（0 用于独立实验），这里只放真正越界或非数字的值。
        listOf("65536", "-1", "abc", "", "51 24", "1e3").forEach { value ->
            write(root, "web.port=$value\n")
            val failure = assertThrows(IllegalArgumentException::class.java) { WebConfiguration.load(root, emptyMap()) }
            assertTrue(failure.message.orEmpty().contains("web.port"))
        }

        write(root, "web.enabled=yes\n")
        assertThrows(IllegalArgumentException::class.java) { WebConfiguration.load(root, emptyMap()) }

        write(root, "web.enabled=true\nweb.token=0123456789abcdef\nweb.plugin_grants.demo=server.write\n")
        val failure = assertThrows(IllegalArgumentException::class.java) { WebConfiguration.load(root, emptyMap()) }
        assertTrue(failure.message.orEmpty().contains("web.plugin_grants.demo"))

        write(root, "web.enabled=true\nweb.token=0123456789abcdef\nweb.plugin_grants.Bad_ID=server.read\n")
        assertThrows(IllegalArgumentException::class.java) { WebConfiguration.load(root, emptyMap()) }
    }

    @Test
    fun `plugin grants default to admin and can be narrowed or revoked`(@TempDir root: Path) {
        write(root, "web.enabled=true\nweb.token=0123456789abcdef\n" +
            "web.plugin_grants.demo=server.read\nweb.plugin_grants.tserver-admin=\n")
        val configuration = WebConfiguration.load(root, emptyMap())
        assertEquals(setOf("server.read"), configuration.grantsFor("demo"))
        // 显式空值撤销默认授权，而不是回落到默认两项。
        assertEquals(emptySet<String>(), configuration.grantsFor("tserver-admin"))
        assertEquals(emptySet<String>(), configuration.grantsFor("unknown"))
    }

    private fun write(root: Path, text: String) {
        val file = root.resolve("config/web.properties")
        Files.createDirectories(file.parent)
        Files.writeString(file, text, Charsets.UTF_8)
    }
}
