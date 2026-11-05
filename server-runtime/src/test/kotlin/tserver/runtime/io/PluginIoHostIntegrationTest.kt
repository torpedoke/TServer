package tserver.runtime.io

import example.plugin.AsyncFixturePlugin
import example.plugin.SchedulerCloseFixturePlugin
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
    @Test fun `scheduled callback retains actual plugin loader until a later host close`(@TempDir root: Path) {
        val key = "tserver.test.scheduler-close."
        val closeAttempt = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val loader = java.util.concurrent.atomic.AtomicReference<java.net.URLClassLoader?>()
        val timer = java.util.concurrent.atomic.AtomicReference<tserver.api.schedule.ScheduledTicket?>()
        val native = PluginNativeServices(runtime = PluginIoRuntime(nanoTime = { 0L }))
        val commands = SessionCommands(GameSession(FakeGame().apply { phase = EnginePhase.LOBBY }.ports()))
        var host: PluginHost? = null
        val properties = System.getProperties()
        val suffixes = listOf("close", "loader", "timer", "returned", "alive", "entries", "disabled", "failure")
        try {
            PluginTestJars.write(root, id = "scheduler-close-fixture", main = SchedulerCloseFixturePlugin::class.java,
                resources = mapOf("scheduler-close-probe.txt" to "alive".toByteArray(Charsets.UTF_8)))
            val catalog = PluginCatalog.scan(root)
            native.prepare(catalog)
            val runningHost = PluginHost(root, commands, catalog = catalog, nativeServices = native)
            host = runningHost
            properties[key + "loader"] = loader
            properties[key + "timer"] = timer
            properties[key + "close"] = Runnable {
                try { runningHost.close() }
                catch (error: Throwable) { closeAttempt.set(error) }
            }
            runningHost.start()
            assertEquals(setOf("scheduler-close-fixture"), runningHost.enabledPluginIds())

            assertEquals(1, native.runtime.drain())
            assertEquals("true", properties[key + "returned"], "callback returned after its reentrant close attempt")
            assertNull(properties[key + "failure"])
            assertInstanceOf(PluginWorkDrainingException::class.java, closeAttempt.get())
            assertEquals("true", properties[key + "alive"], "the plugin must resolve resources after the deferred close")
            assertEquals(1, properties[key + "entries"])
            assertEquals(1, properties[key + "disabled"])
            assertTrue(runningHost.enabledPluginIds().isEmpty())
            assertEquals(tserver.api.schedule.ScheduledTaskState.CANCELLED, requireNotNull(timer.get()).snapshot().state)
            assertNotNull(requireNotNull(loader.get()).getResourceAsStream("scheduler-close-probe.txt")?.use { it.readAllBytes() })
            assertEquals(0, native.runtime.stats().owners, "callback finally must release the drained IO owner")

            runningHost.close()
            assertNull(requireNotNull(loader.get()).getResourceAsStream("scheduler-close-probe.txt"),
                "the later close must finally close the same isolated loader")
            assertEquals(1, properties[key + "disabled"], "onDisable is not repeated during draining retry")
            assertEquals(0, native.runtime.drain())
            assertEquals(1, properties[key + "entries"])
        } finally {
            try { host?.close() }
            finally {
                try { commands.close() }
                finally {
                    try { assertTrue(native.finishClose(5_000)) }
                    finally { suffixes.forEach { properties.remove(key + it) } }
                }
            }
        }
    }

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

/** Packaged alone by PluginTestJars; this fixture only links public SDK and JDK classes. */
