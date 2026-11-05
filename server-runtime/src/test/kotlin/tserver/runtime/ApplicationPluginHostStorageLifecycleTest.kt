package tserver.runtime

import example.plugin.StorageLifecycleFixturePlugin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.Registration
import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ApplicationState
import tserver.api.application.HostContext
import tserver.api.application.ServerView
import tserver.api.io.CancellationSignal
import tserver.api.storage.CommitLookup
import tserver.api.storage.CommitState
import tserver.api.storage.MutationKey
import tserver.api.storage.QuerySpec
import tserver.api.storage.SqlCommand
import tserver.api.storage.SqlRows
import tserver.api.storage.SqlValue
import tserver.runtime.storage.StorageDatabase
import tserver.api.storage.StorageFailure
import tserver.api.storage.StorageReadResult
import tserver.api.storage.StorageWriteResult
import tserver.api.storage.StorageWriteState
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionResult
import tserver.api.web.PluginWeb
import tserver.api.web.WebAccess
import tserver.api.web.WebHandler
import tserver.api.web.WebRoute
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.ApplicationPluginHost
import tserver.runtime.plugin.ApplicationPluginServiceFactory
import tserver.runtime.plugin.ApplicationPluginServices
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginDescriptor
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.StorageImportGrant
import tserver.runtime.storage.StorageBackend
import java.nio.file.Path

class ApplicationPluginHostStorageLifecycleTest {
    @TempDir lateinit var root: Path

    @AfterEach
    fun clearProperties() {
        System.clearProperty(StorageLifecycleFixturePlugin.FAIL)
        System.clearProperty(StorageLifecycleFixturePlugin.DISABLE_ORDER)
        listOf(CORE, WEB).forEach { id ->
            listOf("enable-submission", "enable-result", "disable-submission").forEach { kind ->
                System.clearProperty(StorageLifecycleFixturePlugin.property(id, kind))
            }
        }
    }

    @Test
    fun `core storage is available during onEnable and failure keeps importer gated`() {
        val catalog = sharedCatalog()
        val backend = RecordingBackend()
        val native = PluginNativeServices(backend)
        val factory = RecordingFactory()
        try {
            native.prepare(catalog)
            System.setProperty(StorageLifecycleFixturePlugin.FAIL, "true")

            ApplicationPluginHost(root, catalog, factory, native).use { host ->
                host.start()
                assertTrue(host.enabledPluginIds().isEmpty())
                assertEquals("ACCEPTED", System.getProperty(StorageLifecycleFixturePlugin.property(CORE, "enable-submission")))
                assertFalse(native.ready(catalog.descriptors.single { it.id == CORE }))
                assertFalse(native.ready(catalog.descriptors.single { it.id == WEB }))
                assertTrue(WEB !in factory.created)
            }
        } finally {
            assertTrue(native.finishClose(1000))
        }
    }

    @Test
    fun `closing enabled core revokes importer and leaves database for host close`() {
        val catalog = sharedCatalog()
        val backend = RecordingBackend()
        val native = PluginNativeServices(backend)
        val factory = RecordingFactory()
        try {
            native.prepare(catalog)
            ApplicationPluginHost(root, catalog, factory, native).use { host ->
                host.start()
                assertEquals(setOf(CORE, WEB), host.enabledPluginIds())
                assertEquals("ACCEPTED", System.getProperty(StorageLifecycleFixturePlugin.property(CORE, "enable-submission")))
                assertEquals("ACCEPTED", System.getProperty(StorageLifecycleFixturePlugin.property(WEB, "enable-submission")))
                await {
                    native.drain()
                    System.getProperty(StorageLifecycleFixturePlugin.property(CORE, "enable-result")) == "COMMITTED"
                }

                host.close()

                assertEquals(
                    "OWNER_CLOSED",
                    System.getProperty(StorageLifecycleFixturePlugin.property(WEB, "disable-submission")),
                )
                assertEquals("$WEB,$CORE", System.getProperty(StorageLifecycleFixturePlugin.DISABLE_ORDER))
                assertFalse(native.ready(catalog.descriptors.single { it.id == WEB }))
                assertEquals(0, backend.closeCount)
            }
        } finally {
            assertTrue(native.finishClose(1000))
        }
        assertEquals(1, backend.closeCount)
    }

    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!predicate() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue(predicate())
    }

    private fun sharedCatalog(): PluginCatalog {
        PluginTestJars.write(
            root,
            file = "core.jar",
            id = CORE,
            main = StorageLifecycleFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            namespace = CORE,
            migrations = "storage/migrations.properties",
        )
        PluginTestJars.write(
            root,
            file = "web.jar",
            id = WEB,
            main = StorageLifecycleFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )
        return PluginCatalog.scan(
            root,
            storageImports = mapOf(
                WEB to StorageImportGrant(CORE, PluginLifecycle.APPLICATION),
            ),
        )
    }

    private class RecordingBackend : StorageBackend {
        var closeCount = 0
        private val database = FakeDatabase()

        override fun prepare(descriptor: PluginDescriptor): StorageDatabase? =
            if (descriptor.storageNamespace == null) null else database

        override fun close() {
            closeCount += 1
        }
    }

    private class FakeDatabase : StorageDatabase {
        override val lane = "shared"

        override fun read(query: QuerySpec, signal: CancellationSignal): StorageReadResult =
            StorageReadResult(SqlRows(listOf("value"), listOf(listOf(SqlValue.Integer(1)))))

        override fun write(
            key: MutationKey,
            commands: List<SqlCommand>,
            signal: CancellationSignal,
        ): StorageWriteResult = StorageWriteResult(StorageWriteState.COMMITTED)

        override fun transact(request: TransactionRequest, signal: CancellationSignal): TransactionResult =
            TransactionResult.Failed(StorageFailure.EXECUTION_FAILED)

        override fun findCommit(key: MutationKey, signal: CancellationSignal): CommitLookup =
            CommitLookup(CommitState.MISSING)
    }

    private class RecordingFactory : ApplicationPluginServiceFactory {
        val created = mutableSetOf<String>()

        override fun create(
            descriptor: PluginDescriptor,
            assets: tserver.runtime.plugin.PluginAssets,
            active: () -> Boolean,
        ): ApplicationPluginServices = object : ApplicationPluginServices {
            override val web = object : PluginWeb {
                override fun register(route: WebRoute, handler: WebHandler): Registration = Registration { }
                override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration = Registration { }
            }
            override val server = object : ServerView {
                override fun snapshot() = ApplicationSnapshot(
                    HostContext("test", 1),
                    ApplicationState.READY,
                    null,
                )
            }

            init {
                check(active()) { "测试服务创建时租约必须有效" }
                created += descriptor.id
            }

            override fun close() = Unit
        }
    }

    private companion object {
        const val CORE = StorageLifecycleFixturePlugin.CORE
        const val WEB = StorageLifecycleFixturePlugin.WEB
    }
}
