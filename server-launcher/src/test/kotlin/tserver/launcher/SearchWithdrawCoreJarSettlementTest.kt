package tserver.launcher

import example.coree2e.CoreAdminCaller
import example.coree2e.CoreSettlementCaller
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.ServerView
import tserver.api.web.PluginWeb
import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.HostLifecycle
import tserver.game.LockstepSubmitter
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.RoomControl
import tserver.game.SessionId
import tserver.game.SimulationEpoch
import tserver.game.UnitActionSubmission
import tserver.game.UnitCountResult
import tserver.game.UnitGameplay
import tserver.game.UnitGameplayFailure
import tserver.game.UnitQueryResult
import tserver.plugins.extraction.core.SearchWithdrawCorePlugin
import tserver.runtime.GameSession
import tserver.runtime.command.SessionCommands
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.ApplicationPluginHost
import tserver.runtime.plugin.ApplicationPluginServiceFactory
import tserver.runtime.plugin.ApplicationPluginServices
import tserver.runtime.plugin.PluginAssets
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginDescriptor
import tserver.runtime.plugin.PluginHost
import tserver.storage.jdbc.SqliteStorageBackend
import tserver.web.registry.WebRouteRegistry
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

class SearchWithdrawCoreJarSettlementTest {
    @TempDir lateinit var root: Path

    @AfterEach fun clearProperties() {
        System.clearProperty("tserver.core.admin.done")
        System.clearProperty("tserver.core.admin.error")
        System.clearProperty("tserver.core.e2e.done")
        System.clearProperty("tserver.core.e2e.error")
        (0..6).forEach { System.clearProperty("tserver.core.e2e.step.$it") }
    }

    @Test fun `real core jar persists and replays multi-account settlement`() {
        val plugins = Files.createDirectories(root.resolve("plugins"))
        writeJars(plugins)
        val catalog = PluginCatalog.scan(plugins, enabledMods = setOf("tserver-search-withdraw"))
        assertEquals(setOf(CORE, ADMIN, ROOM), catalog.descriptors.map { it.id }.toSet())
        val native = PluginNativeServices(SqliteStorageBackend(root.resolve("storage")))
        val appHost = ApplicationPluginHost(plugins, catalog, Services(), native)
        val commands = SessionCommands(GameSession(fakePorts()))
        val roomHost = PluginHost(
            plugins,
            commands,
            catalog = catalog,
            requiredPlugins = setOf(ROOM),
            nativeServices = native,
        )
        var roomClosed = false
        var appClosed = false
        try {
            native.prepare(catalog)
            appHost.start()
            assertEquals(setOf(CORE, ADMIN), appHost.enabledPluginIds())
            drainUntil(native, "tserver.core.admin.done")
            assertNull(System.getProperty("tserver.core.admin.error"), System.getProperty("tserver.core.admin.error"))

            roomHost.start()
            assertEquals(setOf(ROOM), roomHost.enabledPluginIds())
            drainUntil(native, "tserver.core.e2e.done")
            assertTrue(System.getProperty("tserver.core.e2e.done") == "true", "service chain timed out")
            assertNull(System.getProperty("tserver.core.e2e.error"), System.getProperty("tserver.core.e2e.error"))
            assertEquals(listOf("OK", "OK", "PREPARED", "ALREADY_PREPARED", "APPLIED", "ALREADY_COMPLETE", "ALREADY_APPLIED"),
                (0..6).map { System.getProperty("tserver.core.e2e.step.$it") })

            roomHost.close()
            roomClosed = true
            appHost.close()
            appClosed = true
        } finally {
            if (!roomClosed) runCatching { roomHost.close() }
            if (!appClosed) runCatching { appHost.close() }
            runCatching { commands.close() }
            assertTrue(native.finishClose(5000))
        }

        DriverManager.getConnection("jdbc:sqlite:${root.resolve("storage/$CORE/plugin.sqlite")}").use { db ->
            fun rows(sql: String): List<List<String>> = db.createStatement().use { statement ->
                statement.executeQuery(sql).use { result ->
                    buildList {
                        while (result.next()) add((1..result.metaData.columnCount).map { result.getString(it) })
                    }
                }
            }
            assertEquals(listOf(listOf("a", "20", "7", "1", "1"), listOf("b", "20", "11", "0", "1")),
                rows("SELECT account_id,coins,pending,wins_in_rank,version FROM account_state_v2 ORDER BY account_id"))
            assertEquals(listOf(listOf("COMPLETE", "2", "1")), rows("SELECT state,member_count,completed_at > 0 FROM settlements"))
            assertEquals(listOf(listOf("a", "7"), listOf("b", "11")), rows("SELECT account_id,reward FROM settlement_members ORDER BY account_id"))
            assertEquals(listOf(listOf("a", "REWARD", "7"), listOf("a", "WIN", "1"), listOf("b", "REWARD", "11"), listOf("b", "WIN", "0")),
                rows("SELECT account_id,operation,amount FROM match_ledger ORDER BY account_id,operation"))
            assertEquals(listOf(listOf("COMMITTED", "2")), rows("SELECT state,member_count FROM settlement_attempts"))
            assertEquals(
                listOf(listOf("4")),
                rows("SELECT changed_rows FROM __tserver_host_commits WHERE key LIKE 'settlement.prepare:%'"),
            )
            assertEquals(
                listOf(listOf("2")),
                rows("SELECT changed_rows FROM __tserver_host_commits WHERE key LIKE 'settlement.attempt:%'"),
            )
            // Config guard, two account updates, four ledger inserts, settlement and attempt updates share one receipt.
            assertEquals(listOf(listOf("9")), rows("SELECT changed_rows FROM __tserver_host_commits WHERE key LIKE 'settlement.apply:%'"))
            db.createStatement().use { it.execute("PRAGMA foreign_keys=ON") }
            db.prepareStatement("INSERT INTO match_ledger(account_id,match_key,operation,participant_id,amount,parameter_digest,state,created_at) VALUES(?,?,?,?,?,?,?,?)").use { statement ->
                listOf("b", "match-1", "CHARGE", "participant-a").forEachIndexed { i, value -> statement.setString(i + 1, value) }
                statement.setLong(5, 1); statement.setString(6, "0".repeat(64)); statement.setString(7, "APPLIED"); statement.setLong(8, 1)
                val error = assertThrows(java.sql.SQLException::class.java) { statement.executeUpdate() }
                assertTrue(error.message.orEmpty().contains("FOREIGN KEY", ignoreCase = true))
            }
        }
    }

    private fun writeJars(directory: Path) {
        val project = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isDirectory(it.resolve("plugins/search-withdraw-core/src/main/resources")) }
        val resources = project.resolve("plugins/search-withdraw-core/src/main/resources")
        JarOutputStream(Files.newOutputStream(directory.resolve("core.jar"))).use { jar ->
            copyClasses(jar, SearchWithdrawCorePlugin::class.java, "tserver/plugins/extraction/core/", null)
            listOf("tserver-plugin.properties", "storage/migrations.properties", "storage/migrations/001_core.sql", "storage/migrations/002_auth_economy.sql").forEach { name ->
                entry(jar, name, Files.readAllBytes(resources.resolve(name)))
            }
        }
        JarOutputStream(Files.newOutputStream(directory.resolve("admin.jar"))).use { jar ->
            copyClasses(jar, CoreAdminCaller::class.java, "example/coree2e/", "CoreAdminCaller")
            entry(jar, "tserver-plugin.properties", """
                id=$ADMIN
                name=Core Admin Test Caller
                version=1
                author=Tests
                api-version=4
                lifecycle=application
                main=${CoreAdminCaller::class.java.name}
            """.trimIndent().toByteArray(Charsets.UTF_8))
        }
        JarOutputStream(Files.newOutputStream(directory.resolve("room.jar"))).use { jar ->
            copyClasses(jar, CoreSettlementCaller::class.java, "example/coree2e/", "CoreSettlementCaller")
            entry(jar, "tserver-plugin.properties", """
                id=$ROOM
                name=Core Settlement Test Caller
                version=1
                author=Tests
                api-version=4
                main=${CoreSettlementCaller::class.java.name}
            """.trimIndent().toByteArray(Charsets.UTF_8))
        }
    }

    private fun drainUntil(native: PluginNativeServices, property: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.getProperty(property) == null && System.nanoTime() < deadline) {
            native.drain()
            Thread.sleep(1)
        }
        assertTrue(System.getProperty(property) == "true", "$property timed out")
    }

    private fun fakePorts(): GamePorts {
        fun <T : Any> fake(type: Class<T>): T {
            val handler = java.lang.reflect.InvocationHandler { _, method, _ ->
                when {
                    method.name == "report" -> EngineReport(
                        EnginePhase.LOBBY,
                        SessionId("core-e2e"),
                        MatchGeneration(1),
                        null,
                        SimulationEpoch(0),
                    )
                    method.name == "snapshot" ->
                        MatchSnapshot(SessionId("core-e2e"), MatchGeneration(1), null, emptyList())
                    method.returnType == OperationResult::class.java -> OperationResult.Accepted
                    method.returnType == UnitQueryResult::class.java ->
                        UnitQueryResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
                    method.returnType == UnitCountResult::class.java ->
                        UnitCountResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
                    method.returnType == UnitActionSubmission::class.java ->
                        UnitActionSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)
                    method.returnType == Boolean::class.javaPrimitiveType -> false
                    method.returnType == Int::class.javaPrimitiveType -> 0
                    method.returnType == Long::class.javaPrimitiveType -> 0L
                    method.returnType == List::class.java -> emptyList<Any>()
                    else -> null
                }
            }
            return Proxy.newProxyInstance(type.classLoader, arrayOf(type), handler) as T
        }
        return GamePorts(
            fake(HostLifecycle::class.java),
            fake(MatchObservation::class.java),
            fake(LockstepSubmitter::class.java),
            fake(RoomControl::class.java),
            fake(UnitGameplay::class.java),
        )
    }

    private fun copyClasses(jar: JarOutputStream, type: Class<*>, prefix: String, stem: String?) {
        val location = Path.of(type.protectionDomain.codeSource.location.toURI())
        fun accepts(name: String) = name.startsWith(prefix) && name.endsWith(".class") &&
            (stem == null || name.substringAfterLast('/').startsWith(stem))
        if (Files.isDirectory(location)) {
            Files.walk(location.resolve(prefix)).use { paths ->
                paths.filter { Files.isRegularFile(it) }.forEach { path ->
                    val name = location.relativize(path).toString().replace('\\', '/')
                    if (accepts(name)) entry(jar, name, Files.readAllBytes(path))
                }
            }
        } else {
            JarFile(location.toFile()).use { source ->
                source.entries().asSequence().filter { accepts(it.name) }.forEach { item ->
                    entry(jar, item.name, source.getInputStream(item).use { it.readBytes() })
                }
            }
        }
    }

    private fun entry(jar: JarOutputStream, name: String, bytes: ByteArray) {
        jar.putNextEntry(JarEntry(name)); jar.write(bytes); jar.closeEntry()
    }

    private class Services : ApplicationPluginServiceFactory {
        private val registry = WebRouteRegistry()
        override fun create(descriptor: PluginDescriptor, assets: PluginAssets, active: () -> Boolean): ApplicationPluginServices {
            val lease = registry.owner(descriptor.id)
            return object : ApplicationPluginServices {
                override val web: PluginWeb = lease
                override val server: ServerView = object : ServerView {
                    override fun snapshot() = ApplicationSnapshot(HostContext("core-e2e", 1), ApplicationState.READY, null)
                }
                override fun close() = lease.close()
            }
        }
    }

    private companion object {
        const val CORE = "tserver-search-withdraw-core"
        const val ADMIN = "tserver-search-withdraw-admin"
        const val ROOM = "tserver-search-withdraw"
    }
}
