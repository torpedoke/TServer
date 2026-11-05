package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.runtime.command.SessionCommands
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginHost
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

class FrozenPluginApiRejectionTest {
    @Test fun `real API 5 jar is rejected before initialization without recompilation`(@TempDir directory: Path) {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/compat/api5-policy-plugin.jar")).use { it.readBytes() }
        assertEquals("9a607347f591f12a8d24e96f6384a13de7732dbd9a583d80d289e1ccf0f0c865",
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
        Files.write(directory.resolve("api5-policy-plugin.jar"), bytes)
        System.clearProperty("tserver.test.api5.initialized")
        System.clearProperty("tserver.test.api5.enabled")
        val catalog = PluginCatalog.scan(directory)
        assertTrue(catalog.descriptors.isEmpty())
        val diagnostic = catalog.diagnostics.snapshot().single()
        assertEquals("API_MISMATCH", diagnostic.code)
        assertTrue(diagnostic.detail.contains("仅支持当前开发基线 ${tserver.api.PluginApiLevel.CURRENT}"))
        assertTrue(diagnostic.detail.contains("5"))
        val session = GameSession(FakeGame().ports())
        SessionMessages(SessionMessageTransport(session)).use { messages ->
            SessionCommands(session, messages).use { commands ->
                PluginHost(directory, commands, catalog = catalog).use { host ->
                    host.start()
                    assertTrue(host.enabledPluginIds().isEmpty())
                }
            }
        }
        assertNull(System.getProperty("tserver.test.api5.initialized"))
        assertNull(System.getProperty("tserver.test.api5.enabled"))
    }
    @Test fun `previously supported plugin jars are now rejected with an actionable rebuild diagnostic`(@TempDir directory: Path) {
        val fixtures = listOf(
            6 to "api6-deadline-plugin.jar",
            7 to "api7-admission-intent-plugin.jar",
            9 to "api9-lobby-writer.jar",
            10 to "api10-execution-plugin.jar",
        )
        for ((version, file) in fixtures) {
            val plugins = Files.createDirectory(directory.resolve("api-" + version))
            requireNotNull(javaClass.getResourceAsStream("/compat/" + file)).use {
                Files.copy(it, plugins.resolve(file))
            }
            val catalog = PluginCatalog.scan(plugins)
            assertTrue(catalog.descriptors.isEmpty(), "Old bytecode must not reach activation")
            val diagnostic = catalog.diagnostics.snapshot().single()
            assertEquals("API_MISMATCH", diagnostic.code)
            assertTrue(diagnostic.detail.contains("插件 API " + version))
            assertTrue(diagnostic.detail.contains("仅支持当前开发基线 " + tserver.api.PluginApiLevel.CURRENT))
            assertTrue(diagnostic.detail.contains("重新编译"))
        }
    }

}
