package tserver.runtime.io

import example.plugin.AsyncFixturePlugin
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.game.EnginePhase
import tserver.runtime.*
import tserver.runtime.command.SessionCommands
import tserver.runtime.plugin.*
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PluginIoHostIntegrationTest {
    @Test fun `actual plugin loader is retained until revoked background work ends`(@TempDir root: Path) {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        System.getProperties()["tserver.test.async.entered"] = entered
        System.getProperties()["tserver.test.async.release"] = release
        val native = PluginNativeServices()
        try {
            PluginTestJars.write(root, id = "async-fixture", main = AsyncFixturePlugin::class.java, api = PluginApiLevel.CURRENT.toString(),
                resources = mapOf("probe.txt" to "alive".toByteArray()))
            val catalog = PluginCatalog.scan(root)
            native.prepare(catalog)
            SessionCommands(GameSession(FakeGame().apply { phase = EnginePhase.LOBBY }.ports())).use { commands ->
                val host = PluginHost(root, commands, catalog = catalog, nativeServices = native)
                host.start()
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                assertThrows(PluginWorkDrainingException::class.java) { host.close() }
                assertTrue(host.enabledPluginIds().isEmpty())
                release.countDown()
                val deadline = System.nanoTime() + 3_000_000_000L
                while (native.runtime.stats().outstanding > 0 && System.nanoTime() < deadline) Thread.sleep(1)
                assertEquals("true", System.getProperty("tserver.test.async.loader"))
                assertNull(System.getProperty("tserver.test.async.callback"))
                host.close()
            }
        } finally {
            release.countDown(); assertTrue(native.finishClose(1000))
            listOf("entered", "release", "loader", "callback").forEach { System.getProperties().remove("tserver.test.async.$it") }
        }
    }
}
