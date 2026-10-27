package tserver.storage.jdbc

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.io.*
import tserver.api.storage.*
import tserver.api.Registration
import tserver.api.application.*
import tserver.api.web.*
import tserver.runtime.io.*
import tserver.runtime.plugin.*
import tserver.runtime.storage.StorageDatabase
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class SqliteStorageBackendTest {
    @Test fun `actual application plugin jar uses only SDK to write native storage`(@TempDir root: Path) {
        val descriptor = fixture(root, main = WalletFixturePlugin::class.java)
        val catalog = PluginCatalog.scan(root.resolve("plugins"))
        val native = PluginNativeServices(SqliteStorageBackend(root.resolve("data")))
        try {
            native.prepare(catalog)
            val factory = ApplicationPluginServiceFactory { _, _, _ ->
                object : ApplicationPluginServices {
                    override val server = object : ServerView {
                        override fun snapshot() = ApplicationSnapshot(HostContext("test", 1), ApplicationState.READY, null)
                    }
                    override val web = object : PluginWeb {
                        override fun register(route: WebRoute, handler: WebHandler): Registration = error("not used")
                        override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration = error("not used")
                    }
                    override fun close() {}
                }
            }
            ApplicationPluginHost(root.resolve("plugins"), catalog, factory, native).use { host ->
                host.start()
                assertEquals(setOf("wallet-plugin"), host.enabledPluginIds())
                await { native.drain(); System.getProperty("tserver.test.storage.fixture") == "COMMITTED" }
            }
            Files.delete(descriptor.file)
        } finally {
            assertTrue(native.finishClose(1000))
            System.clearProperty("tserver.test.storage.fixture")
        }
    }
    @Test fun `transaction receipts survive restart and reject same key with different payload`(@TempDir root: Path) {
        val descriptor = fixture(root)
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = backend.prepare(descriptor)!!
            assertEquals(StorageWriteState.COMMITTED, database.write(MutationKey("m1"), listOf(insert(1, 3)), signal).state)
        }
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = backend.prepare(descriptor)!!
            assertEquals(StorageWriteState.ALREADY_COMMITTED, database.write(MutationKey("m1"), listOf(insert(1, 3)), signal).state)
            assertEquals(StorageWriteState.KEY_CONFLICT, database.write(MutationKey("m1"), listOf(insert(1, 9)), signal).state)
            assertEquals(3L, coins(database))
            assertEquals(CommitState.FOUND, database.findCommit(MutationKey("m1"), signal).state)
        }
    }

    @Test fun `failed batch rolls back all writes and receipt`(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = backend.prepare(fixture(root))!!
            val result = database.write(MutationKey("bad"), listOf(insert(1, 3), insert(1, 4)), signal)
            assertEquals(StorageWriteState.FAILED, result.state)
            assertEquals(CommitState.MISSING, database.findCommit(MutationKey("bad"), signal).state)
            assertEquals(0, database.read(QuerySpec("SELECT id FROM wallet"), signal).rows!!.rows.size)
        }
    }

    @Test fun `host receipt tables DDL multiple statements and oversized rows are inaccessible`(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = backend.prepare(fixture(root))!!
            listOf("SELECT * FROM __tserver_host_commits", "PRAGMA journal_mode", "SELECT 1; SELECT 2",
                "SELECT * FROM sqlite_master", "SELECT load_extension(?)").forEach {
                assertEquals(StorageFailure.INVALID_ARGUMENT, database.read(QuerySpec(it), signal).failure, it)
            }
            assertEquals(StorageFailure.INVALID_ARGUMENT, database.write(MutationKey("ddl"),
                listOf(SqlCommand("CREATE TABLE hacked(id INTEGER)")), signal).failure)
            database.write(MutationKey("rows"), listOf(insert(1, 3), insert(2, 4)), signal)
            assertEquals(StorageFailure.LIMIT_EXCEEDED, database.read(QuerySpec("SELECT * FROM wallet", maxRows = 1), signal).failure)
            assertEquals(StorageFailure.LIMIT_EXCEEDED, database.read(QuerySpec("SELECT * FROM wallet", maxBytes = 1), signal).failure)
        }
    }

    @Test fun `root lock and immutable applied migrations fail closed`(@TempDir root: Path) {
        val descriptor = fixture(root)
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            backend.prepare(descriptor)
            assertThrows(Exception::class.java) { SqliteStorageBackend(root.resolve("data")) }
        }
        val changed = fixture(root, "CREATE TABLE other(id INTEGER)")
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            assertThrows(IllegalArgumentException::class.java) { backend.prepare(changed) }
        }
    }

    @Test fun `backup includes latest WAL commits and can be checked independently`(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = backend.prepare(fixture(root))!!
            database.write(MutationKey("latest"), listOf(insert(1, 42)), signal)
            val backup = backend.backup("wallet-plugin", "acceptance")
            DriverManager.getConnection("jdbc:sqlite:$backup").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("PRAGMA integrity_check").use { assertTrue(it.next()); assertEquals("ok", it.getString(1)) }
                    statement.executeQuery("SELECT coins FROM wallet").use { assertTrue(it.next()); assertEquals(42, it.getInt(1)) }
                    statement.executeQuery("SELECT count(*) FROM __tserver_host_commits").use { assertTrue(it.next()); assertEquals(1, it.getInt(1)) }
                }
            }
        }
    }

    @Test fun `lost commit response is unknown and resolves through durable lookup`(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")) { after -> if (after) error("simulated lost response") }.use { backend ->
            val database = backend.prepare(fixture(root))!!
            assertEquals(StorageWriteState.UNKNOWN_COMMIT, database.write(MutationKey("lost"), listOf(insert(1, 7)), signal).state)
            assertEquals(CommitState.FOUND, database.findCommit(MutationKey("lost"), signal).state)
            assertEquals(StorageWriteState.ALREADY_COMMITTED, database.write(MutationKey("lost"), listOf(insert(1, 7)), signal).state)
            assertEquals(7L, coins(database))
        }
    }

    @Test fun `process death before and after commit preserves atomic business and receipt`(@TempDir root: Path) {
        val descriptor = fixture(root)
        for (phase in listOf("before", "after")) {
            val data = root.resolve(phase)
            val executable = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val process = ProcessBuilder(executable, "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
                StorageCrashProbe::class.java.name, data.toString(), descriptor.file.toString(), phase)
                .redirectErrorStream(true).redirectOutput(root.resolve("$phase.log").toFile()).start()
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), Files.readString(root.resolve("$phase.log")))
            SqliteStorageBackend(data).use { backend ->
                val database = backend.prepare(descriptor)!!
                val exists = phase == "after"
                assertEquals(if (exists) CommitState.FOUND else CommitState.MISSING, database.findCommit(MutationKey("crash"), signal).state)
                assertEquals(if (exists) 1 else 0, database.read(QuerySpec("SELECT id FROM wallet"), signal).rows!!.rows.size)
                assertEquals(if (exists) StorageWriteState.ALREADY_COMMITTED else StorageWriteState.COMMITTED,
                    database.write(MutationKey("crash"), listOf(insert(1, 3)), signal).state)
            }
        }
    }

    @Test fun `real database runs through leased native API and serial lane`(@TempDir root: Path) {
        val descriptor = fixture(root)
        val catalog = PluginCatalog.scan(root.resolve("plugins"))
        val native = PluginNativeServices(SqliteStorageBackend(root.resolve("data")))
        try {
            native.prepare(catalog)
            val owner = native.owner(true, { true })
            val target = (owner.targets.application() as CallbackTargetResult.Captured).target
            val storage = native.storage(descriptor, owner)
            val results = mutableListOf<StorageWriteResult>()
            val commands = listOf(insert(1, 9007199254740993))
            val tickets = (1..2).map { (storage.write(MutationKey("same"), commands, target.sink { results += it }) as IoSubmission.Accepted).ticket }
            await { tickets.all { it.snapshot().execution == TaskExecution.FINISHED } }
            native.drain()
            assertEquals(listOf(StorageWriteState.COMMITTED, StorageWriteState.ALREADY_COMMITTED), results.map { it.state })
            var read: StorageReadResult? = null
            val query = storage.read(QuerySpec("SELECT coins FROM wallet"), target.sink { read = it }) as IoSubmission.Accepted
            await { query.ticket.snapshot().execution == TaskExecution.FINISHED }; native.drain()
            assertEquals(9007199254740993L, ((read!!.rows!!.rows.single().single()) as SqlValue.Integer).value)
        } finally { assertTrue(native.finishClose(1000)) }
    }

    @Test fun `timeout after commit does not replay work and retains database until worker returns`(@TempDir root: Path) {
        var now = 0L
        val committed = CountDownLatch(1); val release = CountDownLatch(1)
        val backend = SqliteStorageBackend(root.resolve("data")) { after -> if (after) { committed.countDown(); release.await() } }
        val native = PluginNativeServices(backend, PluginIoRuntime(nanoTime = { now }))
        try {
            val descriptor = fixture(root); native.prepare(PluginCatalog.scan(root.resolve("plugins")))
            val owner = native.owner(true, { true })
            val target = (owner.targets.application() as CallbackTargetResult.Captured).target
            val storage = native.storage(descriptor, owner)
            val results = mutableListOf<StorageWriteResult>()
            storage.write(MutationKey("uncertain"), listOf(insert(1, 8)), target.sink { results += it }, IoOptions(timeoutMillis = 1))
            assertTrue(committed.await(2, TimeUnit.SECONDS))
            now = 2_000_000; native.drain()
            assertEquals(StorageWriteState.UNKNOWN_COMMIT, results.single().state)
            assertEquals(1, native.runtime.stats().running)
            release.countDown(); await { native.runtime.stats().outstanding == 0 }; native.drain()
            assertEquals(1, results.size)
            var receipt: CommitLookup? = null
            val lookup = storage.findCommit(MutationKey("uncertain"), target.sink { receipt = it }) as IoSubmission.Accepted
            await { lookup.ticket.snapshot().execution == TaskExecution.FINISHED }; native.drain()
            assertEquals(CommitState.FOUND, receipt!!.state)
        } finally { release.countDown(); assertTrue(native.finishClose(1000)) }
    }

    companion object {
        val signal = CancellationSignal { false }
        fun insert(id: Long, coins: Long) = SqlCommand("INSERT INTO wallet(id,coins) VALUES(?,?)",
            listOf(SqlValue.Integer(id), SqlValue.Integer(coins)))
        fun coins(database: StorageDatabase): Long =
            (database.read(QuerySpec("SELECT coins FROM wallet WHERE id = ?", listOf(SqlValue.Integer(1))), signal)
                .rows!!.rows.single().single() as SqlValue.Integer).value
        fun fixture(root: Path, schema: String = "CREATE TABLE wallet(id INTEGER PRIMARY KEY, coins INTEGER NOT NULL CHECK(coins>=0));",
                    main: Class<*>? = null): PluginDescriptor {
            val directory = Files.createDirectories(root.resolve("plugins"))
            val file = directory.resolve("wallet.jar")
            val bytes = schema.toByteArray(Charsets.UTF_8)
            val checksum = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            JarOutputStream(Files.newOutputStream(file)).use { jar ->
                mapOf("tserver-plugin.properties" to ("id=wallet-plugin\nname=Wallet\nversion=1\nauthor=Tests\napi-version=2\n" +
                    "main=${main?.name ?: "example.WalletPlugin"}\n" +
                    (if (main != null) "lifecycle=application\n" else "") +
                    "storage.namespace=wallet-plugin\nstorage.migrations=storage/migrations.properties\n"),
                    "storage/migrations.properties" to "version=1\n1.path=storage/001.sql\n1.sha256=$checksum\n",
                    "storage/001.sql" to schema).forEach { (path, content) ->
                    jar.putNextEntry(JarEntry(path)); jar.write(content.toByteArray(Charsets.UTF_8)); jar.closeEntry()
                }
                if (main != null) {
                    val directory = Path.of(main.classLoader.getResource(main.name.replace('.', '/') + ".class")!!.toURI()).parent
                    Files.list(directory).use { paths ->
                        paths.filter { it.fileName.toString().startsWith(main.simpleName) && it.toString().endsWith(".class") }
                            .forEach { path ->
                                jar.putNextEntry(JarEntry(main.name.substringBeforeLast('.').replace('.', '/') + "/" + path.fileName))
                                Files.copy(path, jar); jar.closeEntry()
                            }
                    }
                }
            }
            return PluginCatalog.scan(directory).descriptors.single()
        }
        private fun await(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!predicate() && System.nanoTime() < deadline) Thread.sleep(1)
            assertTrue(predicate())
        }
    }
}

object StorageCrashProbe {
    @JvmStatic fun main(args: Array<String>) {
        val descriptor = PluginCatalog.scan(Path.of(args[1]).parent).descriptors.single()
        SqliteStorageBackend(Path.of(args[0])) { after ->
            if (after == (args[2] == "after")) Runtime.getRuntime().halt(0)
        }.use { backend ->
            backend.prepare(descriptor)!!.write(MutationKey("crash"), listOf(SqliteStorageBackendTest.insert(1, 3)), SqliteStorageBackendTest.signal)
        }
        Runtime.getRuntime().halt(3)
    }
}
