package tserver.storage.jdbc

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoSubmission
import tserver.api.io.TaskDelivery
import tserver.api.storage.QuerySpec
import tserver.api.storage.SqlValue
import tserver.api.storage.StorageWriteResult
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.io.IoScope
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.StorageImportGrant
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class SqliteStorageSharingTest {
    @Test
    fun `room and web use one database after the room lease closes`(@TempDir root: Path) {
        val catalog = sharedCatalog(root)
        val room = catalog.descriptors.single { it.id == ROOM }
        val web = catalog.descriptors.single { it.id == WEB }
        val native = PluginNativeServices(SqliteStorageBackend(root.resolve("data")))
        try {
            native.prepare(catalog)
            val owner = catalog.descriptors.single { it.id == CORE }
            native.beginEnable(owner)
            native.enableSucceeded(owner)
            assertTrue(catalog.descriptors.all(native::ready))

            val roomOwner = native.owner(false, { true }) { IoScope("room") }
            val roomTarget = (roomOwner.targets.currentRoom() as CallbackTargetResult.Captured).target
            var roomResult: StorageWriteResult? = null
            val roomWrite = native.storage(room, roomOwner).write(
                tserver.api.storage.MutationKey("shared-room"),
                listOf(SqliteStorageBackendTest.insert(1, 7)),
                roomTarget.sink { roomResult = it },
            ) as IoSubmission.Accepted
            // Worker completion is not callback delivery. A budgeted drain may yield before
            // dispatch on a busy host, so pump host boundaries until the callback actually runs.
            await { native.drain(); roomWrite.ticket.snapshot().delivery == TaskDelivery.EXECUTED }
            assertTrue(roomResult?.state == tserver.api.storage.StorageWriteState.COMMITTED)
            roomOwner.close()

            val webOwner = native.owner(true, { true })
            val webTarget = (webOwner.targets.application() as CallbackTargetResult.Captured).target
            var row: SqlValue? = null
            val webRead = native.storage(web, webOwner).read(
                QuerySpec("SELECT coins FROM wallet WHERE id = ?", listOf(SqlValue.Integer(1))),
                webTarget.sink { result -> row = result.rows?.rows?.single()?.single() },
            ) as IoSubmission.Accepted
            await { native.drain(); webRead.ticket.snapshot().delivery == TaskDelivery.EXECUTED }
            assertEquals(SqlValue.Integer(7), row)
        } finally {
            assertTrue(native.finishClose(1000))
        }
    }

    @Test
    fun `sqlite prepare accepts one owner and returns no database for importers`(@TempDir root: Path) {
        val catalog = sharedCatalog(root)
        val owner = catalog.descriptors.single { it.id == CORE }
        val importer = catalog.descriptors.single { it.id == ROOM }
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            assertNull(backend.prepare(importer))
            assertThrows(IllegalArgumentException::class.java) {
                backend.prepare(owner.copy(storageNamespace = "other-namespace"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                backend.prepare(owner.copy(storageImport = CORE))
            }
            val database = backend.prepare(owner)
            assertTrue(database != null)
            assertThrows(IllegalStateException::class.java) { backend.prepare(owner) }
        }
    }

    private fun sharedCatalog(root: Path): PluginCatalog {
        val plugins = Files.createDirectories(root.resolve("plugins"))
        writeOwner(plugins)
        writeImporter(plugins, "room.jar", ROOM, "room")
        writeImporter(plugins, "web.jar", WEB, "application")
        return PluginCatalog.scan(
            plugins,
            storageImports = mapOf(
                ROOM to StorageImportGrant(CORE, PluginLifecycle.ROOM),
                WEB to StorageImportGrant(CORE, PluginLifecycle.APPLICATION),
            ),
        )
    }

    private fun writeOwner(directory: Path) {
        val schema = "CREATE TABLE wallet(id INTEGER PRIMARY KEY, coins INTEGER NOT NULL);".toByteArray(Charsets.UTF_8)
        val checksum = MessageDigest.getInstance("SHA-256").digest(schema).joinToString("") { "%02x".format(it) }
        writeJar(
            directory.resolve("core.jar"),
            mapOf(
                "tserver-plugin.properties" to (
                    "id=$CORE\nname=Core\nversion=1\nauthor=Tests\napi-version=${tserver.api.PluginApiLevel.CURRENT}\n" +
                        "main=example.MissingCore\nlifecycle=application\n" +
                        "storage.namespace=$CORE\nstorage.migrations=storage/migrations.properties\n"
                    ).toByteArray(Charsets.UTF_8),
                "storage/migrations.properties" to (
                    "version=1\n1.path=storage/001.sql\n1.sha256=$checksum\n"
                    ).toByteArray(Charsets.UTF_8),
                "storage/001.sql" to schema,
            ),
        )
    }

    private fun writeImporter(directory: Path, file: String, id: String, lifecycle: String) {
        writeJar(
            directory.resolve(file),
            mapOf(
                "tserver-plugin.properties" to (
                    "id=$id\nname=Importer\nversion=1\nauthor=Tests\napi-version=${tserver.api.PluginApiLevel.CURRENT}\n" +
                        "main=example.MissingImporter\nlifecycle=$lifecycle\nstorage.import=$CORE\n"
                    ).toByteArray(Charsets.UTF_8),
            ),
        )
    }

    private fun writeJar(file: Path, entries: Map<String, ByteArray>) {
        JarOutputStream(Files.newOutputStream(file)).use { jar ->
            entries.forEach { (name, bytes) ->
                jar.putNextEntry(JarEntry(name))
                jar.write(bytes)
                jar.closeEntry()
            }
        }
    }

    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!predicate() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue(predicate())
    }

    private companion object {
        const val CORE = "tserver-search-withdraw-core"
        const val ROOM = "tserver-search-withdraw"
        const val WEB = "tserver-search-withdraw-web"
    }
}
