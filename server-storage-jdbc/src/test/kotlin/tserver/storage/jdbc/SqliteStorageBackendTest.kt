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
    @Test fun `conditional transaction rolls back all writes and does not create a receipt`(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val db = backend.prepare(fixture(root))!!
            val request = TransactionRequest(MutationKey("conditional"), listOf(
                TransactionStep(insert(1, 3), RowExpectation.Exactly(1)),
                TransactionStep(SqlCommand("UPDATE wallet SET coins = ? WHERE id = ?",
                    listOf(SqlValue.Integer(9), SqlValue.Integer(2))), RowExpectation.Exactly(1)),
            ))
            assertEquals(TransactionResult.PreconditionFailed(1, 0), db.transact(request, signal))
            assertEquals(CommitState.MISSING, db.findCommit(request.key, signal).state)
            assertTrue(db.read(QuerySpec("SELECT id FROM wallet"), signal).rows!!.rows.isEmpty())
        }
    }

    @Test fun `database constraints are reported as deterministic invalid arguments`(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val db = backend.prepare(fixture(root))!!
            val request = TransactionRequest(
                MutationKey("constraint"),
                listOf(TransactionStep(insert(1, -1), RowExpectation.Exactly(1))),
            )

            assertEquals(
                TransactionResult.Failed(StorageFailure.INVALID_ARGUMENT),
                db.transact(request, signal),
            )
            assertEquals(CommitState.MISSING, db.findCommit(request.key, signal).state)
            assertEquals(
                StorageWriteState.FAILED,
                db.write(MutationKey("constraint-write"), listOf(insert(1, -1)), signal).state,
            )
        }
    }

    @Test
    fun `settlement review guard cannot overwrite a persisted attempt in sqlite`(@TempDir root: Path) {
        val schema = """
            CREATE TABLE settlements(
                match_key TEXT PRIMARY KEY NOT NULL,
                state TEXT NOT NULL,
                reason TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            );
            CREATE TABLE settlement_attempts(match_key TEXT NOT NULL);
        """.trimIndent()
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val db = backend.prepare(fixture(root, schema))!!
            val seed = TransactionRequest(
                MutationKey("seed-settlement-attempt"),
                listOf(
                    TransactionStep(
                        SqlCommand(
                            "INSERT INTO settlements(match_key,state,reason,updated_at) VALUES(?,?,?,?)",
                            listOf(
                                SqlValue.Text("match-1"),
                                SqlValue.Text("PREPARED"),
                                SqlValue.Text(""),
                                SqlValue.Integer(1),
                            ),
                        ),
                        RowExpectation.Exactly(1),
                    ),
                    TransactionStep(
                        SqlCommand(
                            "INSERT INTO settlement_attempts(match_key) VALUES(?)",
                            listOf(SqlValue.Text("match-1")),
                        ),
                        RowExpectation.Exactly(1),
                    ),
                ),
            )
            assertInstanceOf(TransactionResult.Committed::class.java, db.transact(seed, signal))

            val review = TransactionRequest(
                MutationKey("review-with-attempt"),
                listOf(
                    TransactionStep(
                        SqlCommand(
                            """
                            UPDATE settlements
                            SET state = ?, reason = ?, updated_at = unixepoch()
                            WHERE match_key = ? AND state IN (?, ?)
                              AND NOT EXISTS (
                                SELECT 1
                                FROM settlement_attempts a
                                WHERE a.match_key = ?
                              )
                            """.trimIndent(),
                            listOf(
                                SqlValue.Text("REVIEW"),
                                SqlValue.Text("REVIEW_REQUIRED: persisted attempt exists"),
                                SqlValue.Text("match-1"),
                                SqlValue.Text("PREPARED"),
                                SqlValue.Text("REVIEW"),
                                SqlValue.Text("match-1"),
                            ),
                        ),
                        RowExpectation.Exactly(1),
                    ),
                ),
            )

            assertEquals(
                TransactionResult.PreconditionFailed(stepIndex = 0, actualRows = 0),
                db.transact(review, signal),
            )
            val row = db.read(
                QuerySpec("SELECT state,reason FROM settlements WHERE match_key = ?", listOf(SqlValue.Text("match-1"))),
                signal,
            ).rows!!.rows.single()
            assertEquals(SqlValue.Text("PREPARED"), row[0])
            assertEquals(SqlValue.Text(""), row[1])
        }
    }

    @Test fun `transaction receipts survive restart and distinguish assertions and legacy writes`(@TempDir root: Path) {
        val descriptor = fixture(root)
        val request = TransactionRequest(MutationKey("tx"), listOf(TransactionStep(insert(1, 7), RowExpectation.Exactly(1))))
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val db = backend.prepare(descriptor)!!
            assertInstanceOf(TransactionResult.Committed::class.java, db.transact(request, signal))
            assertEquals(StorageWriteState.KEY_CONFLICT, db.write(request.key, listOf(insert(1, 7)), signal).state)
        }
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val db = backend.prepare(descriptor)!!
            assertInstanceOf(TransactionResult.AlreadyCommitted::class.java, db.transact(request, signal))
            val changed = request.copy(steps = listOf(TransactionStep(insert(1, 7), RowExpectation.Between(0, 1))))
            assertInstanceOf(TransactionResult.KeyConflict::class.java, db.transact(changed, signal))
            assertEquals(7L, coins(db))
        }
    }

    @Test fun `concurrent conditional transactions cannot both spend the same balance`(@TempDir root: Path) {
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val db = backend.prepare(fixture(root))!!
            db.write(MutationKey("initial"), listOf(insert(1, 10)), signal)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                val start = CountDownLatch(1)
                val futures = (1..2).map { n -> pool.submit<TransactionResult> {
                    start.await()
                    db.transact(TransactionRequest(MutationKey("spend-$n"), listOf(TransactionStep(
                        SqlCommand("UPDATE wallet SET coins = ? WHERE id = ? AND coins = ?",
                            listOf(SqlValue.Integer(4), SqlValue.Integer(1), SqlValue.Integer(10))),
                        RowExpectation.Exactly(1)))), signal)
                } }
                start.countDown()
                val results = futures.map { it.get(5, TimeUnit.SECONDS) }
                assertEquals(1, results.count { it is TransactionResult.Committed })
                assertEquals(1, results.count { it == TransactionResult.PreconditionFailed(0, 0) })
                assertEquals(4L, coins(db))
            } finally { pool.shutdownNow() }
        }
    }

    @Test fun `leased transaction returns conditional failure across native wire`(@TempDir root: Path) {
        val descriptor = fixture(root)
        val native = PluginNativeServices(SqliteStorageBackend(root.resolve("data")))
        try {
            native.prepare(PluginCatalog.scan(root.resolve("plugins")))
            val owner = native.owner(true, { true })
            val target = (owner.targets.application() as CallbackTargetResult.Captured).target
            var result: TransactionResult? = null
            val request = TransactionRequest(MutationKey("api"), listOf(
                TransactionStep(SqlCommand("UPDATE wallet SET coins = ? WHERE id = ?",
                    listOf(SqlValue.Integer(4), SqlValue.Integer(1))), RowExpectation.Exactly(1))))
            val submitted = native.storage(descriptor, owner).transact(request, target.sink { result = it }) as IoSubmission.Accepted
            awaitCallback(native) { result != null }
            assertEquals(TransactionResult.PreconditionFailed(0, 0), result)
        } finally { assertTrue(native.finishClose(1000)) }
    }

    @Test fun `transaction result loss after commit resolves using durable receipt`(@TempDir root: Path) {
        val descriptor = fixture(root)
        val native = PluginNativeServices(SqliteStorageBackend(root.resolve("data")))
        try {
            native.prepare(PluginCatalog.scan(root.resolve("plugins")))
            val owner = native.owner(true, { true })
            val target = (owner.targets.application() as CallbackTargetResult.Captured).target
            val storage = native.storage(descriptor, owner)
            var result: TransactionResult? = null
            val request = TransactionRequest(MutationKey("lost-result"), listOf(TransactionStep(insert(1, 5))))
            val submitted = storage.transact(request, target.sink { result = it }, IoOptions(maxResultBytes = 1)) as IoSubmission.Accepted
            awaitCallback(native) { result != null }
            assertEquals(TransactionResult.OutcomeUnknown, result)
            var lookup: CommitLookup? = null
            val check = storage.findCommit(request.key, target.sink { lookup = it }) as IoSubmission.Accepted
            awaitCallback(native) { lookup != null }
            assertEquals(CommitState.FOUND, lookup?.state)
        } finally { assertTrue(native.finishClose(1000)) }
    }

    @Test fun `write result loss after commit resolves using durable receipt`(@TempDir root: Path) {
        val descriptor = fixture(root)
        val native = PluginNativeServices(SqliteStorageBackend(root.resolve("data")))
        try {
            native.prepare(PluginCatalog.scan(root.resolve("plugins")))
            val owner = native.owner(true, { true })
            val target = (owner.targets.application() as CallbackTargetResult.Captured).target
            val storage = native.storage(descriptor, owner)
            var result: StorageWriteResult? = null
            val key = MutationKey("lost-write-result")
            val submitted = storage.write(
                key,
                listOf(insert(1, 5)),
                target.sink { result = it },
                IoOptions(maxResultBytes = 1),
            ) as IoSubmission.Accepted
            await { submitted.ticket.snapshot().execution == TaskExecution.FINISHED }
            awaitCallback(native) { result != null }
            assertEquals(StorageWriteState.UNKNOWN_COMMIT, result?.state)
            var lookup: CommitLookup? = null
            val check = storage.findCommit(key, target.sink { lookup = it }) as IoSubmission.Accepted
            await { check.ticket.snapshot().execution == TaskExecution.FINISHED }
            awaitCallback(native) { lookup != null }
            assertEquals(CommitState.FOUND, lookup?.state)
        } finally { assertTrue(native.finishClose(1000)) }
    }

    @Test fun `transaction commit boundary exceptions resolve via durable receipt`(@TempDir root: Path) {
        val descriptor = fixture(root)
        val request = TransactionRequest(MutationKey("boundary"), listOf(TransactionStep(insert(1, 6), RowExpectation.Exactly(1))))
        for (throwAfter in listOf(false, true)) {
            SqliteStorageBackend(root.resolve("boundary-$throwAfter")) { after ->
                if (after == throwAfter) error("injected commit boundary failure")
            }.use { backend ->
                val db = backend.prepare(descriptor)!!
                assertEquals(TransactionResult.OutcomeUnknown, db.transact(request, signal))
                assertEquals(if (throwAfter) CommitState.FOUND else CommitState.MISSING, db.findCommit(request.key, signal).state)
                assertEquals(if (throwAfter) 1 else 0, db.read(QuerySpec("SELECT id FROM wallet"), signal).rows!!.rows.size)
            }
        }
    }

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

    @Test fun `failed write rollback closes the connection and recovers as unknown`(@TempDir root: Path) {
        val descriptor = fixture(root)
        val data = root.resolve("data")
        SqliteStorageBackend(data, rollbackBoundary = { error("injected rollback failure") }).use { backend ->
            val database = backend.prepare(descriptor)!!
            val result = database.write(
                MutationKey("rollback-failure"),
                listOf(insert(1, 3), insert(1, 4)),
                signal,
            )
            assertEquals(StorageWriteState.UNKNOWN_COMMIT, result.state)
            assertEquals(StorageFailure.OUTCOME_UNKNOWN, result.failure)
            assertEquals(CommitState.UNKNOWN, database.findCommit(MutationKey("rollback-failure"), signal).state)
        }
        SqliteStorageBackend(data).use { backend ->
            val database = backend.prepare(descriptor)!!
            assertEquals(CommitState.MISSING, database.findCommit(MutationKey("rollback-failure"), signal).state)
            assertTrue(database.read(QuerySpec("SELECT id FROM wallet"), signal).rows!!.rows.isEmpty())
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

    @Test fun `migration loader ignores line comments outside quoted DDL`(@TempDir root: Path) {
        val descriptor = fixture(
            root,
            "-- wallet table\nCREATE TABLE wallet(id INTEGER PRIMARY KEY, coins INTEGER NOT NULL); -- end\n",
        )
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            val database = backend.prepare(descriptor)!!
            assertEquals(StorageWriteState.COMMITTED, database.write(MutationKey("wallet"), listOf(insert(1, 4)), signal).state)
        }
    }

    @Test fun `migration loader rejects create table as select`(@TempDir root: Path) {
        val descriptor = fixture(root, "CREATE TABLE copied AS SELECT 1 AS id")
        SqliteStorageBackend(root.resolve("data")).use { backend ->
            assertThrows(IllegalArgumentException::class.java) { backend.prepare(descriptor) }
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

    @Test fun `conditional transaction survives process death at commit boundary`(@TempDir root: Path) {
        val descriptor = fixture(root)
        val request = TransactionRequest(MutationKey("crash"), listOf(TransactionStep(insert(1, 3), RowExpectation.Exactly(1))))
        for (phase in listOf("before", "after")) {
            val data = root.resolve("tx-$phase")
            val executable = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val log = root.resolve("tx-$phase.log")
            val process = ProcessBuilder(executable, "-Dfile.encoding=UTF-8", "-cp", System.getProperty("java.class.path"),
                StorageCrashProbe::class.java.name, data.toString(), descriptor.file.toString(), phase, "transaction")
                .redirectErrorStream(true).redirectOutput(log.toFile()).start()
            assertTrue(process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue(), Files.readString(log))
            SqliteStorageBackend(data).use { backend ->
                val db = backend.prepare(descriptor)!!
                assertEquals(if (phase == "after") CommitState.FOUND else CommitState.MISSING, db.findCommit(request.key, signal).state)
                assertEquals(if (phase == "after") 1 else 0, db.read(QuerySpec("SELECT id FROM wallet"), signal).rows!!.rows.size)
                val result = db.transact(request, signal)
                if (phase == "after") assertInstanceOf(TransactionResult.AlreadyCommitted::class.java, result)
                else assertInstanceOf(TransactionResult.Committed::class.java, result)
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
            awaitCallback(native) { results.size == tickets.size }
            assertEquals(listOf(StorageWriteState.COMMITTED, StorageWriteState.ALREADY_COMMITTED), results.map { it.state })
            var read: StorageReadResult? = null
            val query = storage.read(QuerySpec("SELECT coins FROM wallet"), target.sink { read = it }) as IoSubmission.Accepted
            awaitCallback(native) { read != null }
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
            awaitCallback(native) { receipt != null }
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
                mapOf("tserver-plugin.properties" to ("id=wallet-plugin\nname=Wallet\nversion=1\nauthor=Tests\n" +
                    "api-version=${tserver.api.PluginApiLevel.CURRENT}\n" +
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
        // drain is budgeted: a busy host can exhaust one round before delivering any ready callback.
        private fun awaitCallback(native: PluginNativeServices, predicate: () -> Boolean) =
            await { native.drain(); predicate() }
    }
}

object StorageCrashProbe {
    @JvmStatic fun main(args: Array<String>) {
        val descriptor = PluginCatalog.scan(Path.of(args[1]).parent).descriptors.single()
        SqliteStorageBackend(Path.of(args[0])) { after ->
            if (after == (args[2] == "after")) Runtime.getRuntime().halt(0)
        }.use { backend ->
            val db = backend.prepare(descriptor)!!
            if (args.getOrNull(3) == "transaction") db.transact(TransactionRequest(MutationKey("crash"),
                listOf(TransactionStep(SqliteStorageBackendTest.insert(1, 3), RowExpectation.Exactly(1)))), SqliteStorageBackendTest.signal)
            else db.write(MutationKey("crash"), listOf(SqliteStorageBackendTest.insert(1, 3)), SqliteStorageBackendTest.signal)
        }
        Runtime.getRuntime().halt(3)
    }
}
