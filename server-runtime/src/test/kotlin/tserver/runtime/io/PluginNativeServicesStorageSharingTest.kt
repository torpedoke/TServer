package tserver.runtime.io

import example.plugin.ApplicationFixturePlugin
import example.plugin.FixturePlugin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.application.PluginState
import tserver.api.io.CancellationSignal
import tserver.api.io.IoFailure
import tserver.api.storage.CommitLookup
import tserver.api.storage.MutationKey
import tserver.api.storage.QuerySpec
import tserver.api.storage.SqlCommand
import tserver.runtime.storage.StorageDatabase
import tserver.api.storage.StorageReadResult
import tserver.api.storage.StorageWriteResult
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionResult
import tserver.api.service.PluginServiceRegistry
import tserver.runtime.PluginTestJars
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginDescriptor
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.StorageImportGrant
import tserver.runtime.storage.StorageBackend
import java.nio.file.Path

class PluginNativeServicesStorageSharingTest {
    @TempDir lateinit var root: Path

    @Test
    fun `shared storage prepares each owner once and exposes it to both importers`() {
        val catalog = sharedCatalog()
        val backend = RecordingBackend()
        val native = PluginNativeServices(backend)
        try {
            native.prepare(catalog)

            assertEquals(listOf(CORE), backend.prepared)
            val owner = catalog.descriptors.single { it.id == CORE }
            native.beginEnable(owner)
            native.enableSucceeded(owner)
            assertTrue(catalog.descriptors.all(native::ready))
        } finally {
            assertTrue(native.finishClose(1000))
        }
    }

    @Test
    fun `owner prepare failure is propagated to both importers`() {
        val catalog = sharedCatalog()
        val backend = RecordingBackend(failId = CORE)
        val native = PluginNativeServices(backend)
        try {
            native.prepare(catalog)

            assertEquals(listOf(CORE), backend.prepared)
            assertTrue(catalog.descriptors.none(native::ready))
            val failed = catalog.diagnostics.snapshot()
                .filter { it.state == PluginState.FAILED }
                .associateBy { it.id }
            assertEquals(setOf(CORE, ROOM, WEB), failed.keys)
            assertTrue(failed.values.all { it.code == "STORAGE_PREPARE_FAILED" })
        } finally {
            assertTrue(native.finishClose(1000))
        }
    }

    @Test
    fun `closing a room lease does not close the shared backend`() {
        val catalog = sharedCatalog()
        val backend = RecordingBackend()
        val native = PluginNativeServices(backend)
        try {
            native.prepare(catalog)
            val owner = catalog.descriptors.single { it.id == CORE }
            native.beginEnable(owner)
            native.enableSucceeded(owner)
            val room = catalog.descriptors.single { it.id == ROOM }
            val roomOwner = native.owner(false, { true }) { IoScope("room") }
            assertFalse(native.storage(room, roomOwner) === tserver.api.storage.PluginStorage.Unsupported)

            roomOwner.close()

            assertEquals(0, backend.closeCount)
            assertTrue(native.ready(owner))
            val web = catalog.descriptors.single { it.id == WEB }
            val applicationOwner = native.owner(true, { true })
            assertFalse(native.storage(web, applicationOwner) === tserver.api.storage.PluginStorage.Unsupported)
        } finally {
            assertTrue(native.finishClose(1000))
        }
    }

    @Test
    fun `owner can access storage while enabling and owner close revokes importer leases`() {
        val catalog = sharedCatalog()
        val backend = RecordingBackend()
        val native = PluginNativeServices(backend)
        try {
            native.prepare(catalog)
            val owner = catalog.descriptors.single { it.id == CORE }
            val web = catalog.descriptors.single { it.id == WEB }
            assertTrue(native.ready(owner))
            assertFalse(native.ready(web))
            val gatedLease = native.owner(true, { true })
            val gatedTarget = (gatedLease.targets.application() as tserver.api.io.CallbackTargetResult.Captured).target
            assertEquals(
                IoFailure.OWNER_CLOSED,
                (native.storage(web, gatedLease).write(
                    MutationKey("before-owner"),
                    listOf(SqlCommand("UPDATE probe SET value = 0")),
                    gatedTarget.sink { },
                ) as tserver.api.io.IoSubmission.Rejected).reason,
            )

            native.beginEnable(owner)
            val ownerLease = native.owner(true, { true })
            val ownerTarget = (ownerLease.targets.application() as tserver.api.io.CallbackTargetResult.Captured).target
            val ownerWrite = native.storage(owner, ownerLease).write(
                MutationKey("owner-enable"),
                listOf(SqlCommand("UPDATE probe SET value = 1")),
                ownerTarget.sink { },
            ) as tserver.api.io.IoSubmission.Accepted
            ownerWrite.ticket.cancel()
            assertFalse(native.ready(web))

            native.enableSucceeded(owner)
            assertTrue(native.ready(web))
            val webLease = native.owner(true, { true })
            val webTarget = (webLease.targets.application() as tserver.api.io.CallbackTargetResult.Captured).target
            val storage = native.storage(web, webLease)
            val webSubmission = storage.write(
                MutationKey("web-enabled"),
                listOf(SqlCommand("UPDATE probe SET value = 2")),
                webTarget.sink { },
            ) as tserver.api.io.IoSubmission.Accepted
            webSubmission.ticket.cancel()

            native.beginClose(owner)

            assertFalse(native.ready(web))
            assertEquals(
                IoFailure.OWNER_CLOSED,
                (storage.findCommit(MutationKey("after-owner-close"), webTarget.sink { }) as tserver.api.io.IoSubmission.Rejected).reason,
            )
            assertEquals(0, backend.closeCount)
        } finally {
            assertTrue(native.finishClose(1000))
        }
    }

    @Test
    fun `generic service registry publication is revoked by lease close`() {
        val descriptor = sharedCatalog().descriptors.first { it.id == WEB }
        val native = PluginNativeServices()
        val owner = native.owner(false, { true })
        val registry = native.services(descriptor, owner) { true }
        val serviceId = tserver.api.service.PluginServiceId("$WEB.echo", 1)
        val publication = registry.publish(serviceId) { _, context -> context.complete(tserver.api.io.IoValue.Null) }
        assertNotNull(registry.find(serviceId))
        owner.close()
        assertNull(registry.find(serviceId))
        publication.close()
        assertTrue(native.finishClose(1000))
    }


    @Test
    fun `generic services reuse owner registry and revoke publications`() {
        val descriptors = sharedCatalog().descriptors.associateBy { it.id }
        val native = PluginNativeServices()
        val owner = native.owner(true, { true })
        try {
            val provider = descriptors.getValue(WEB)
            val registry = native.services(provider, owner) { true }
            val serviceId = tserver.api.service.PluginServiceId("$WEB.echo", 1)
            val publication = registry.publish(serviceId) { _, context -> context.complete(tserver.api.io.IoValue.Null) }

            assertNotNull(native.services(provider, owner) { true }.find(serviceId))
            assertNotNull(registry.find(serviceId))
            owner.close()
            assertNull(registry.find(serviceId))
            publication.close()
        } finally {
            owner.close()
            assertTrue(native.finishClose(1000))
        }
    }

    private fun sharedCatalog(): PluginCatalog {
        val plugins = root.resolve("plugins")
        PluginTestJars.write(
            plugins,
            file = "core.jar",
            id = CORE,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            namespace = CORE,
            migrations = "storage/migrations.properties",
        )
        PluginTestJars.write(
            plugins,
            file = "room.jar",
            id = ROOM,
            main = FixturePlugin::class.java,
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )
        PluginTestJars.write(
            plugins,
            file = "web.jar",
            id = WEB,
            main = ApplicationFixturePlugin::class.java,
            lifecycle = "application",
            api = PluginApiLevel.CURRENT.toString(),
            storageImport = CORE,
        )
        return PluginCatalog.scan(
            plugins,
            storageImports = mapOf(
                ROOM to StorageImportGrant(CORE, PluginLifecycle.ROOM),
                WEB to StorageImportGrant(CORE, PluginLifecycle.APPLICATION),
            ),
        )
    }

    private class RecordingBackend(private val failId: String? = null) : StorageBackend {
        val prepared = mutableListOf<String>()
        var closeCount = 0

        override fun prepare(descriptor: PluginDescriptor): StorageDatabase? {
            if (descriptor.storageNamespace == null) return null
            prepared += descriptor.id
            if (descriptor.id == failId) error("测试 owner 迁移失败")
            return FakeDatabase("shared")
        }

        override fun close() {
            closeCount += 1
        }
    }

    private class FakeDatabase(override val lane: String) : StorageDatabase {
        override fun read(query: QuerySpec, signal: CancellationSignal): StorageReadResult =
            error("测试不执行读取")

        override fun write(
            key: MutationKey,
            commands: List<SqlCommand>,
            signal: CancellationSignal,
        ): StorageWriteResult = error("测试不执行写入")

        override fun transact(request: TransactionRequest, signal: CancellationSignal): TransactionResult =
            error("测试不执行事务")

        override fun findCommit(key: MutationKey, signal: CancellationSignal): CommitLookup =
            error("测试不查询回执")
    }

    private companion object {
        const val CORE = "tserver-search-withdraw-core"
        const val ROOM = "tserver-search-withdraw"
        const val WEB = "tserver-search-withdraw-web"
        const val ADMIN = "tserver-search-withdraw-admin"
    }
}
