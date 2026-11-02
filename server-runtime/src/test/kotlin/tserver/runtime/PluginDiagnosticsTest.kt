package tserver.runtime

import example.plugin.FixturePlugin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.application.PluginState
import tserver.game.EnginePhase
import tserver.runtime.command.*
import tserver.runtime.plugin.*
import java.nio.file.Files
import java.nio.file.Path

class PluginDiagnosticsTest {
    @Test fun `linkage and unsupported capability failures have stable diagnostics`(@TempDir root: Path) {
        PluginTestJars.write(root, id = "fixture", main = FixturePlugin::class.java)
        val descriptor = PluginCatalog.scan(root).descriptors.single()
        val diagnostics = PluginDiagnostics()
        diagnostics.failed(descriptor, NoSuchMethodError("secret implementation signature"))
        assertEquals("API_MISMATCH", diagnostics.snapshot().single().code)
        assertFalse(diagnostics.snapshot().single().detail.contains("secret"))
        diagnostics.failed(descriptor, tserver.api.UnsupportedCapabilityException(tserver.api.HostCapability.SERVICES))
        assertEquals("CAPABILITY_UNSUPPORTED", diagnostics.snapshot().single().code)
        assertTrue(diagnostics.snapshot().single().detail.contains("core.services"))
    }

    @Test fun `scan retains rejected and disabled jars without exposing exception text`(@TempDir root: Path) {
        PluginTestJars.write(root, "one.jar", id = "duplicate", main = FixturePlugin::class.java)
        PluginTestJars.write(root, "two.jar", id = "duplicate", main = FixturePlugin::class.java)
        PluginTestJars.write(root, "off.jar", id = "disabled", main = FixturePlugin::class.java)
        Files.writeString(root.resolve("bad.jar"), "secret-token")
        val catalog = PluginCatalog.scan(root, setOf("disabled"))
        assertTrue(catalog.descriptors.isEmpty())
        val health = catalog.diagnostics.snapshot()
        assertEquals(4, health.size)
        assertEquals(2, health.count { it.code == "DUPLICATE_ID" })
        assertEquals(PluginState.DISABLED, health.single { it.id == "disabled" }.state)
        assertFalse(health.toString().contains("secret-token"))
        assertThrows(UnsupportedOperationException::class.java) { (health as MutableList).clear() }
    }

    @Test fun `conflict includes both owners and required plugin blocks start`(@TempDir root: Path) {
        PluginTestJars.write(root, id = "fixture", main = FixturePlugin::class.java)
        val catalog = PluginCatalog.scan(root)
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        SessionCommands(GameSession(game.ports())).use { commands ->
            commands.registry.register("occupied", command("return") {
                permission = "test.return"
                execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
            })
            PluginHost(root, commands, catalog = catalog, requiredPlugins = setOf("fixture")).use { host ->
                assertThrows(IllegalStateException::class.java) { host.start() }
                val failure = catalog.diagnostics.snapshot().single()
                assertEquals("COMMAND_CONFLICT", failure.code)
                assertTrue(failure.detail.contains("occupied"))
                assertTrue(failure.detail.contains("fixture"))
                assertTrue(failure.detail.contains("return"))
                assertTrue(host.enabledPluginIds().isEmpty())
            }
        }
    }

    @Test fun `successful lifecycle reports enabled and closed`(@TempDir root: Path) {
        PluginTestJars.write(root, id = "fixture", main = FixturePlugin::class.java)
        val catalog = PluginCatalog.scan(root)
        SessionCommands(GameSession(FakeGame().ports())).use { commands ->
            val host = PluginHost(root, commands, catalog = catalog)
            host.start()
            assertEquals(PluginState.ENABLED, catalog.diagnostics.snapshot().single().state)
            host.close()
            assertEquals(PluginState.CLOSED, catalog.diagnostics.snapshot().single().state)
        }
    }
}
