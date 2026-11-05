package tserver.storage.jdbc

import tserver.api.io.CancellationSignal
import tserver.api.storage.*
import tserver.runtime.plugin.PluginDescriptor
import tserver.runtime.storage.StorageBackend
import tserver.runtime.storage.StorageDatabase
import org.sqlite.ProgressHandler
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.sql.*
import java.util.Properties
import java.util.jar.JarFile

/** 每命名空间一库一条 DB lane；数据根 OS 锁跨整个应用生命周期持有。 */
class SqliteStorageBackend(
    directory: Path,
    private val rollbackBoundary: () -> Unit = {},
    private val commitBoundary: (Boolean) -> Unit = {},
) : StorageBackend {
    private val root: Path
    private val lockChannel: FileChannel
    private val rootLock: java.nio.channels.FileLock
    private val databases = linkedMapOf<String, Database>()
    private var closed = false
    init {
        val absolute = directory.toAbsolutePath().normalize()
        require(!absolute.toString().startsWith("\\\\") && '?' !in absolute.toString()) { "存储仅支持本地数据目录" }
        Files.createDirectories(absolute)
        require(!Files.isSymbolicLink(absolute)) { "存储根不能为符号链接" }
        root = absolute.toRealPath()
        require(Files.getFileStore(root).type().lowercase() !in setOf("nfs", "nfs4", "cifs", "smbfs")) { "不支持网络文件系统" }
        val lockFile = root.resolve("worker.lock")
        require(!Files.isSymbolicLink(lockFile))
        lockChannel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)
        try { rootLock = lockChannel.tryLock() ?: error("数据根已被另一个 worker 使用") }
        catch (error: Throwable) { lockChannel.close(); throw error }
        try { Class.forName("org.sqlite.JDBC") }
        catch (error: Throwable) { rootLock.release(); lockChannel.close(); throw error }
    }

    @Synchronized override fun prepare(descriptor: PluginDescriptor): StorageDatabase? {
        check(!closed)
        val namespace = descriptor.storageNamespace ?: return null
        require(descriptor.storageImport == null) { "存储 import 插件不能执行迁移" }
        require(namespace == descriptor.id && namespace.matches(Regex("[a-z][a-z0-9_-]{0,63}")))
        check(namespace !in databases) { "存储 owner 已准备：$namespace" }
        val folder = root.resolve(namespace)
        Files.createDirectories(folder)
        require(folder.toRealPath().parent == root && !Files.isSymbolicLink(folder)) { "存储目录越界" }
        val file = folder.resolve("plugin.sqlite")
        require(!Files.isSymbolicLink(file) && (!Files.exists(file) || file.toRealPath().parent == folder.toRealPath()))
        val migrations = readMigrations(descriptor)
        val database = Database(file)
        try {
            database.migrate(migrations)
            databases[namespace] = database
            return database
        } catch (error: Throwable) { database.close(); throw error }
    }

    /** 维护入口：底层数据库自身串行化；VACUUM INTO 产生完整快照，绝不复制活跃 WAL 主文件。 */
    @Synchronized fun backup(namespace: String, name: String): Path {
        check(!closed)
        require(name.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
        val database = databases[namespace] ?: error("未知存储命名空间")
        val directory = root.resolve("backups")
        Files.createDirectories(directory)
        require(directory.toRealPath().parent == root && !Files.isSymbolicLink(directory))
        val target = directory.resolve("$namespace-$name.sqlite")
        check(!Files.exists(target, LinkOption.NOFOLLOW_LINKS))
        database.backup(target)
        return target
    }

    @Synchronized override fun close() {
        if (closed) return
        // 只在所有 DB worker 已退出后由 launcher 调用。
        databases.values.forEach { it.close() }
        databases.clear()
        rootLock.release()
        lockChannel.close()
        closed = true
    }

    private data class Migration(val version: Int, val checksum: String, val statements: List<String>)
    private fun readMigrations(descriptor: PluginDescriptor): List<Migration> = JarFile(descriptor.file.toFile()).use { jar ->
        fun read(path: String, max: Int): ByteArray {
            require(path.matches(Regex("[A-Za-z0-9_./-]+")) && path.split('/').none { it == ".." || it.isEmpty() })
            val entry = jar.getJarEntry(path) ?: error("迁移资源不存在")
            require(entry.size in 0..max)
            return jar.getInputStream(entry).use { it.readNBytes(max + 1) }.also { require(it.size <= max) }
        }
        val manifest = Properties().apply { read(descriptor.storageMigrations!!, 65536).inputStream().reader(UTF_8).use(::load) }
        val version = manifest.getProperty("version")?.toIntOrNull() ?: error("迁移版本缺失")
        require(version in 1..100)
        val expected = buildSet { add("version"); (1..version).forEach { add("$it.path"); add("$it.sha256") } }
        require(manifest.stringPropertyNames() == expected) { "迁移清单键无效或版本有缺口" }
        (1..version).map { index ->
            val bytes = read(manifest.getProperty("$index.path"), 1024*1024)
            val checksum = sha(bytes)
            require(checksum == manifest.getProperty("$index.sha256")) { "迁移 checksum 不匹配" }
            val script = UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()
            require(UTF_8.newEncoder().canEncode(script) && !script.contains("__tserver_host_", true))
            // 首版只接受简单 schema DDL，不支持 trigger/procedure；字符串中含分号须拆为参数化业务写入。
            val statements = migrationStatements(script)
            require(statements.isNotEmpty() && statements.size <= 100)
            statements.forEach {
                val schema = it.matches(Regex("(?is)(CREATE\\s+(TABLE|UNIQUE\\s+INDEX|INDEX)|ALTER\\s+TABLE)\\s+.+"))
                val backfill = it.matches(Regex("(?is)INSERT\\s+INTO\\s+[A-Za-z0-9_]+\\s*\\(.*\\)\\s*SELECT\\s+.+\\s+FROM\\s+.+"))
                require((schema || backfill) &&
                    !Regex("(?is)--|/\\*|\\b(ATTACH|DETACH|PRAGMA|TRIGGER|VACUUM)\\b").containsMatchIn(it) &&
                    !(schema && Regex("(?is)\\bSELECT\\b").containsMatchIn(it))) {
                    "迁移只允许受限 schema DDL 或 INSERT SELECT 回填"
                }
            }
            Migration(index, checksum, statements)
        }
    }

    /**
     * 迁移资源允许 `--` 行注释，但注释不能进入语句白名单。引号内内容保持原样，
     * 因而语法错误不会因提前截断而变成另一条可接受语句。块注释继续直接拒绝。
     */
    private fun migrationStatements(script: String): List<String> {
        val statements = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var index = 0
        while (index < script.length) {
            val char = script[index]
            when {
                quote != null -> {
                    current.append(char)
                    if (char == quote) quote = null
                }
                char == '\'' || char == '"' -> {
                    quote = char
                    current.append(char)
                }
                char == '/' && script.getOrNull(index + 1) == '*' -> error("迁移不允许块注释")
                char == '-' && script.getOrNull(index + 1) == '-' -> {
                    while (index < script.length && script[index] != '\n') index++
                    current.append('\n')
                }
                char == ';' -> {
                    current.toString().trim().takeIf(String::isNotEmpty)?.let(statements::add)
                    current.clear()
                }
                else -> current.append(char)
            }
            index++
        }
        require(quote == null) { "迁移 SQL 引号未闭合" }
        current.toString().trim().takeIf(String::isNotEmpty)?.let(statements::add)
        return statements
    }

    private inner class Database(private val file: Path) : StorageDatabase, AutoCloseable {
        override val lane = file.toString()
        private val connection = DriverManager.getConnection("jdbc:sqlite:$file")
        init {
            try {
                val db = (connection as org.sqlite.SQLiteConnection).database
                db.limit(org.sqlite.SQLiteLimits.SQLITE_LIMIT_LENGTH.id, 4*1024*1024)
                db.limit(org.sqlite.SQLiteLimits.SQLITE_LIMIT_SQL_LENGTH.id, 65536)
                db.limit(org.sqlite.SQLiteLimits.SQLITE_LIMIT_COLUMN.id, 128)
                db.limit(org.sqlite.SQLiteLimits.SQLITE_LIMIT_EXPR_DEPTH.id, 100)
                db.limit(org.sqlite.SQLiteLimits.SQLITE_LIMIT_VARIABLE_NUMBER.id, 1024)
                connection.createStatement().use { statement ->
                    fun value(sql: String) = statement.executeQuery(sql).use { it.next(); it.getString(1) }
                    check(value("PRAGMA journal_mode=WAL").equals("wal", true))
                    statement.execute("PRAGMA synchronous=FULL")
                    statement.execute("PRAGMA foreign_keys=ON")
                    statement.execute("PRAGMA busy_timeout=3000")
                    check(value("PRAGMA synchronous") == "2" && value("PRAGMA foreign_keys") == "1")
                    check(value("PRAGMA busy_timeout") == "3000")
                    statement.execute("CREATE TABLE IF NOT EXISTS __tserver_host_schema(version INTEGER PRIMARY KEY, checksum TEXT NOT NULL)")
                    statement.execute("CREATE TABLE IF NOT EXISTS __tserver_host_commits(key TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, changed_rows INTEGER NOT NULL)")
                }
            } catch (error: Throwable) { connection.close(); throw error }
        }
        @Synchronized fun migrate(migrations: List<Migration>) {
            val history = connection.createStatement().use { statement ->
                statement.executeQuery("SELECT version,checksum FROM __tserver_host_schema ORDER BY version").use { rs ->
                    buildMap<Int, String> { while (rs.next()) put(rs.getInt(1), rs.getString(2)) }
                }
            }
            require(history.keys == (1..history.size).toSet() && history.size <= migrations.size) { "schema 版本缺口或回退" }
            migrations.forEach { migration ->
                val old = history[migration.version]
                if (old != null) require(old == migration.checksum) { "已应用迁移 checksum 已改变" }
                else {
                    connection.autoCommit = false
                    try {
                        migration.statements.forEach { sql -> connection.createStatement().use { it.execute(sql) } }
                        connection.prepareStatement("INSERT INTO __tserver_host_schema VALUES(?,?)").use {
                            it.setInt(1, migration.version); it.setString(2, migration.checksum); it.executeUpdate()
                        }
                        connection.commit()
                    } finally {
                        connection.rollback()
                        connection.autoCommit = true
                    }
                }
            }
        }

        private fun validate(sql: String, query: Boolean) {
            require(sql.toByteArray(UTF_8).size <= 65536 && UTF_8.newEncoder().canEncode(sql))
            require(!Regex("(?i)__tserver_host_|sqlite_|;|--|/\\*|['\"`\\[\\]]|\\b(ATTACH|DETACH|PRAGMA|LOAD_EXTENSION)\\b").containsMatchIn(sql)) {
                "SQL 不在允许的单语句子集中；值必须使用绑定参数"
            }
            val expression = if (query) "(?is)\\s*SELECT\\s+.+" else "(?is)\\s*(INSERT\\s+INTO|UPDATE|DELETE\\s+FROM)\\s+.+"
            require(sql.matches(Regex(expression))) { "运行期只允许 SELECT/DML" }
        }
        private fun bind(statement: PreparedStatement, values: List<SqlValue>) {
            require(values.size <= 1024)
            values.forEachIndexed { index, value -> when (value) {
                SqlValue.Null -> statement.setNull(index + 1, Types.NULL)
                is SqlValue.Text -> { require(UTF_8.newEncoder().canEncode(value.value)); statement.setString(index + 1, value.value) }
                is SqlValue.Integer -> statement.setLong(index + 1, value.value)
                is SqlValue.Real -> { require(value.value.isFinite()); statement.setDouble(index + 1, value.value) }
                is SqlValue.Blob -> statement.setBytes(index + 1, value.value)
            } }
        }
        private fun progress(signal: CancellationSignal) {
            ProgressHandler.setHandler(connection, 1000, object : ProgressHandler() {
                override fun progress() = if (signal.isCancellationRequested()) 1 else 0
            })
        }
        @Synchronized override fun read(query: QuerySpec, signal: CancellationSignal): StorageReadResult = try {
            validate(query.sql, true)
            require(query.maxRows in 1..10000 && query.maxBytes in 1..4*1024*1024)
            progress(signal)
            connection.prepareStatement(query.sql).use { statement ->
                bind(statement, query.bindings)
                statement.executeQuery().use { rs ->
                    val columns = (1..rs.metaData.columnCount).map { rs.metaData.getColumnLabel(it) }
                    require(columns.size <= 128)
                    var bytes = columns.sumOf { it.toByteArray(UTF_8).size.toLong() }
                    if (bytes > query.maxBytes) return StorageReadResult(failure = StorageFailure.LIMIT_EXCEEDED)
                    val rows = mutableListOf<List<SqlValue>>()
                    while (rs.next()) {
                        if (rows.size >= query.maxRows) return StorageReadResult(failure = StorageFailure.LIMIT_EXCEEDED)
                        if (signal.isCancellationRequested()) return StorageReadResult(failure = StorageFailure.CANCELLED)
                        rows += columns.indices.map { index ->
                            val value = rs.getObject(index + 1)
                            val cell = when (value) {
                                null -> SqlValue.Null
                                is ByteArray -> SqlValue.Blob(value).also { bytes += value.size }
                                is Float, is Double -> SqlValue.Real((value as Number).toDouble()).also { bytes += 8 }
                                is Number -> SqlValue.Integer(value.toLong()).also { bytes += 8 }
                                else -> SqlValue.Text(value.toString()).also { bytes += it.value.toByteArray(UTF_8).size }
                            }
                            if (bytes > query.maxBytes) return StorageReadResult(failure = StorageFailure.LIMIT_EXCEEDED)
                            cell
                        }
                    }
                    StorageReadResult(SqlRows(columns, rows))
                }
            }
        } catch (_: IllegalArgumentException) { StorageReadResult(failure = StorageFailure.INVALID_ARGUMENT) }
        catch (_: SQLException) { StorageReadResult(failure = if (signal.isCancellationRequested()) StorageFailure.CANCELLED else StorageFailure.EXECUTION_FAILED) }
        finally { if (!connection.isClosed) ProgressHandler.clearHandler(connection) }

        private fun lookup(key: MutationKey): CommitReceipt? {
            require(key.value.matches(Regex("[A-Za-z0-9_.:-]{1,256}")))
            return connection.prepareStatement("SELECT fingerprint,changed_rows FROM __tserver_host_commits WHERE key=?").use {
                it.setString(1, key.value)
                it.executeQuery().use { rs -> if (rs.next()) CommitReceipt(key.value, rs.getString(1), rs.getLong(2)) else null }
            }
        }
        @Synchronized override fun findCommit(key: MutationKey, signal: CancellationSignal): CommitLookup = try {
            if (signal.isCancellationRequested()) CommitLookup(CommitState.UNKNOWN)
            else lookup(key)?.let { CommitLookup(CommitState.FOUND, it) } ?: CommitLookup(CommitState.MISSING)
        } catch (_: Exception) { CommitLookup(CommitState.UNKNOWN) }

        @Synchronized override fun transact(request: TransactionRequest, signal: CancellationSignal): TransactionResult {
            var result: TransactionResult = TransactionResult.Failed(StorageFailure.EXECUTION_FAILED)
            var commitAttempted = false
            var transactionOpen = false
            try {
                require(request.key.value.matches(Regex("[A-Za-z0-9_.:-]{1,256}")))
                require(request.steps.size in 1..100)
                request.steps.forEach { step ->
                    validate(step.command.sql, false)
                    when (val expect = step.expect) {
                        is RowExpectation.Exactly -> require(expect.count >= 0)
                        is RowExpectation.Between -> require(expect.min >= 0 && expect.max >= expect.min)
                        null -> Unit
                    }
                }
                val fingerprint = transactionFingerprint(request.steps)
                progress(signal)
                connection.autoCommit = false
                transactionOpen = true
                val previous = lookup(request.key)
                if (previous != null) {
                    result = if (previous.fingerprint == fingerprint) TransactionResult.AlreadyCommitted(previous)
                        else TransactionResult.KeyConflict(previous)
                } else {
                    var changed = 0L
                    var failed: TransactionResult? = null
                    for ((index, step) in request.steps.withIndex()) {
                        if (signal.isCancellationRequested()) { failed = TransactionResult.Failed(StorageFailure.CANCELLED); break }
                        val rows = connection.prepareStatement(step.command.sql).use { statement ->
                            bind(statement, step.command.bindings)
                            statement.executeUpdate().toLong()
                        }
                        val valid = when (val expect = step.expect) {
                            is RowExpectation.Exactly -> rows == expect.count
                            is RowExpectation.Between -> rows in expect.min..expect.max
                            null -> true
                        }
                        if (!valid) { failed = TransactionResult.PreconditionFailed(index, rows); break }
                        changed = Math.addExact(changed, rows)
                    }
                    if (failed == null && signal.isCancellationRequested()) failed = TransactionResult.Failed(StorageFailure.CANCELLED)
                    if (failed != null) result = failed
                    else {
                        val receipt = CommitReceipt(request.key.value, fingerprint, changed)
                        connection.prepareStatement("INSERT INTO __tserver_host_commits VALUES(?,?,?)").use {
                            it.setString(1, request.key.value); it.setString(2, fingerprint); it.setLong(3, changed); it.executeUpdate()
                        }
                        if (signal.isCancellationRequested()) result = TransactionResult.Failed(StorageFailure.CANCELLED)
                        else {
                            commitAttempted = true
                            commitBoundary(false)
                            connection.commit()
                            commitBoundary(true)
                            result = TransactionResult.Committed(receipt)
                        }
                    }
                }
            } catch (_: IllegalArgumentException) {
                result = if (commitAttempted) TransactionResult.OutcomeUnknown else TransactionResult.Failed(StorageFailure.INVALID_ARGUMENT)
            } catch (error: SQLException) {
                result = if (commitAttempted) TransactionResult.OutcomeUnknown else TransactionResult.Failed(
                    when {
                        signal.isCancellationRequested() -> StorageFailure.CANCELLED
                        isConstraintViolation(error) -> StorageFailure.INVALID_ARGUMENT
                        else -> StorageFailure.EXECUTION_FAILED
                    },
                )
            } catch (_: Exception) {
                result = if (commitAttempted) TransactionResult.OutcomeUnknown else TransactionResult.Failed(
                    if (signal.isCancellationRequested()) StorageFailure.CANCELLED else StorageFailure.EXECUTION_FAILED)
            } finally {
                if (transactionOpen) {
                    var rolledBack = true
                    try {
                        rollbackBoundary()
                        connection.rollback()
                    } catch (_: Exception) {
                        rolledBack = false
                        result = TransactionResult.OutcomeUnknown
                        // 不能在回滚失败后切换 autoCommit：JDBC 可能因此提交剩余写入。
                        try { connection.close() } catch (_: Exception) { }
                    }
                    if (rolledBack) try { connection.autoCommit = true } catch (_: Exception) {
                        result = TransactionResult.OutcomeUnknown
                        try { connection.close() } catch (_: Exception) { }
                    }
                }
                if (!connection.isClosed) ProgressHandler.clearHandler(connection)
            }
            return result
        }

        @Synchronized override fun write(
            key: MutationKey,
            commands: List<SqlCommand>,
            signal: CancellationSignal,
        ): StorageWriteResult {
            var result = StorageWriteResult(StorageWriteState.FAILED, failure = StorageFailure.EXECUTION_FAILED)
            var commitAttempted = false
            var transactionOpen = false
            try {
                require(commands.size in 1..100)
                commands.forEach { validate(it.sql, false) }
                val fingerprint = fingerprint(commands)
                progress(signal)
                connection.autoCommit = false
                transactionOpen = true
                lookup(key)?.let { receipt ->
                    result = StorageWriteResult(
                        if (receipt.fingerprint == fingerprint) StorageWriteState.ALREADY_COMMITTED
                        else StorageWriteState.KEY_CONFLICT,
                        receipt,
                    )
                    return@let
                }
                if (result.state != StorageWriteState.ALREADY_COMMITTED &&
                    result.state != StorageWriteState.KEY_CONFLICT
                ) {
                    var changed = 0L
                    var failure: StorageFailure? = null
                    for (command in commands) {
                        if (signal.isCancellationRequested()) {
                            failure = StorageFailure.CANCELLED
                            break
                        }
                        connection.prepareStatement(command.sql).use {
                            bind(it, command.bindings)
                            changed = Math.addExact(changed, it.executeUpdate().toLong())
                        }
                    }
                    if (failure == null && signal.isCancellationRequested()) failure = StorageFailure.CANCELLED
                    if (failure != null) {
                        result = StorageWriteResult(StorageWriteState.FAILED, failure = failure)
                    } else {
                        val receipt = CommitReceipt(key.value, fingerprint, changed)
                        connection.prepareStatement("INSERT INTO __tserver_host_commits VALUES(?,?,?)").use {
                            it.setString(1, key.value)
                            it.setString(2, fingerprint)
                            it.setLong(3, changed)
                            it.executeUpdate()
                        }
                        if (signal.isCancellationRequested()) {
                            result = StorageWriteResult(StorageWriteState.FAILED, failure = StorageFailure.CANCELLED)
                        } else {
                            commitAttempted = true
                            commitBoundary(false)
                            connection.commit()
                            commitBoundary(true)
                            result = StorageWriteResult(StorageWriteState.COMMITTED, receipt)
                        }
                    }
                }
            } catch (_: IllegalArgumentException) {
                result = StorageWriteResult(
                    if (commitAttempted) StorageWriteState.UNKNOWN_COMMIT else StorageWriteState.FAILED,
                    failure = if (commitAttempted) StorageFailure.OUTCOME_UNKNOWN else StorageFailure.INVALID_ARGUMENT,
                )
            } catch (error: SQLException) {
                result = StorageWriteResult(
                    if (commitAttempted) StorageWriteState.UNKNOWN_COMMIT else StorageWriteState.FAILED,
                    failure = if (commitAttempted) StorageFailure.OUTCOME_UNKNOWN
                    else if (signal.isCancellationRequested()) StorageFailure.CANCELLED
                    else if (isConstraintViolation(error)) StorageFailure.INVALID_ARGUMENT
                    else StorageFailure.EXECUTION_FAILED,
                )
            } catch (_: Exception) {
                result = StorageWriteResult(
                    if (commitAttempted) StorageWriteState.UNKNOWN_COMMIT else StorageWriteState.FAILED,
                    failure = if (commitAttempted) StorageFailure.OUTCOME_UNKNOWN
                    else if (signal.isCancellationRequested()) StorageFailure.CANCELLED
                    else StorageFailure.EXECUTION_FAILED,
                )
            } finally {
                if (transactionOpen) {
                    var rolledBack = true
                    try {
                        rollbackBoundary()
                        connection.rollback()
                    } catch (_: Exception) {
                        rolledBack = false
                    }
                    if (rolledBack) {
                        try {
                            connection.autoCommit = true
                        } catch (_: Exception) {
                            rolledBack = false
                        }
                    }
                    if (!rolledBack) {
                        result = StorageWriteResult(
                            StorageWriteState.UNKNOWN_COMMIT,
                            failure = StorageFailure.OUTCOME_UNKNOWN,
                        )
                        try {
                            connection.close()
                        } catch (_: Exception) {
                            // The failed connection stays isolated; all future calls fail closed.
                        }
                    }
                }
                if (!connection.isClosed) ProgressHandler.clearHandler(connection)
            }
            return result
        }

        private fun isConstraintViolation(error: SQLException): Boolean =
            error is SQLIntegrityConstraintViolationException ||
                error.sqlState?.startsWith("23") == true ||
                (error is org.sqlite.SQLiteException && error.resultCode.name.startsWith("SQLITE_CONSTRAINT"))

        @Synchronized fun backup(target: Path) {
            val code = (connection as org.sqlite.SQLiteConnection).database.backup("main", target.toString(), null)
            check(code == 0) { "SQLite backup 未完成" }
        }
        @Synchronized override fun close() { connection.close() }
    }

    private fun fingerprint(commands: List<SqlCommand>): String {
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            fun field(value: ByteArray) { out.writeInt(value.size); out.write(value) }
            commands.forEach { command ->
                field(command.sql.toByteArray(UTF_8)); out.writeInt(command.bindings.size)
                command.bindings.forEach { value -> when (value) {
                    SqlValue.Null -> out.writeByte(0)
                    is SqlValue.Text -> { out.writeByte(1); field(value.value.toByteArray(UTF_8)) }
                    is SqlValue.Integer -> { out.writeByte(2); out.writeLong(value.value) }
                    is SqlValue.Real -> { out.writeByte(3); out.writeDouble(value.value) }
                    is SqlValue.Blob -> { out.writeByte(4); field(value.value) }
                } }
                require(bytes.size() <= 4*1024*1024)
            }
        }
        return sha(bytes.toByteArray())
    }
    private fun transactionFingerprint(steps: List<TransactionStep>): String {
        val bytes = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(bytes).use { out ->
            out.writeUTF("tserver.transaction.v1")
            out.writeUTF(fingerprint(steps.map { it.command }))
            out.writeInt(steps.size)
            steps.forEach { step -> when (val e = step.expect) {
                null -> out.writeByte(0)
                is RowExpectation.Exactly -> { out.writeByte(1); out.writeLong(e.count) }
                is RowExpectation.Between -> { out.writeByte(2); out.writeLong(e.min); out.writeLong(e.max) }
            } }
        }
        return sha(bytes.toByteArray())
    }
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
