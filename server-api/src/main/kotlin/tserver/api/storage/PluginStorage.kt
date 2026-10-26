package tserver.api.storage

import tserver.api.io.CallbackTarget
import tserver.api.io.CompletionSink
import tserver.api.io.TaskTicket
import java.util.Collections

/**
 * 绑定插件 namespace 的存储能力。插件不能传 JDBC URL、凭据、绝对路径或连接。
 * 首版只提供查询、短事务和持久提交回执。
 */
interface PluginStorage {
    val dialect: DatabaseDialect
    fun status(): StorageStatus

    fun query(
        spec: QuerySpec,
        options: StorageOptions,
        completion: CompletionSink<StorageReadResult<SqlRows>>,
    ): StorageSubmission

    fun write(
        key: MutationKey,
        options: StorageOptions,
        completion: CompletionSink<StorageWriteResult>,
        work: TransactionWork,
    ): StorageSubmission

    fun findCommit(
        key: MutationKey,
        options: StorageOptions,
        completion: CompletionSink<StorageReadResult<CommitLookup>>,
    ): StorageSubmission

    object Unsupported : PluginStorage {
        override val dialect: DatabaseDialect = DatabaseDialect.UNSUPPORTED
        override fun status(): StorageStatus = StorageStatus.UNSUPPORTED

        override fun query(
            spec: QuerySpec,
            options: StorageOptions,
            completion: CompletionSink<StorageReadResult<SqlRows>>,
        ): StorageSubmission = StorageSubmission.Rejected(StorageFailure.UNSUPPORTED)

        override fun write(
            key: MutationKey,
            options: StorageOptions,
            completion: CompletionSink<StorageWriteResult>,
            work: TransactionWork,
        ): StorageSubmission = StorageSubmission.Rejected(StorageFailure.UNSUPPORTED)

        override fun findCommit(
            key: MutationKey,
            options: StorageOptions,
            completion: CompletionSink<StorageReadResult<CommitLookup>>,
        ): StorageSubmission = StorageSubmission.Rejected(StorageFailure.UNSUPPORTED)
    }
}

enum class DatabaseDialect { UNSUPPORTED, SQLITE, POSTGRESQL }

enum class StorageStatus {
    UNSUPPORTED,
    MIGRATION_PENDING,
    MIGRATING,
    READY,
    MIGRATION_FAILED,
    UNAVAILABLE,
    CLOSING,
    CLOSED,
}

sealed interface StorageSubmission {
    data class Accepted(val ticket: TaskTicket) : StorageSubmission
    data class Rejected(val reason: StorageFailure) : StorageSubmission
}

enum class StorageFailure {
    UNSUPPORTED,
    INVALID_ARGUMENT,
    QUEUE_FULL,
    RATE_LIMITED,
    RESULT_BUDGET_EXCEEDED,
    RESULT_LIMIT_EXCEEDED,
    OWNER_CLOSED,
    TARGET_STALE,
    CANCELLED_BEFORE_START,
    TIMED_OUT,
    SERVICE_CLOSED,
    NOT_READY,
    KEY_CONFLICT,
    UNAVAILABLE,
    BUSY,
    DISK_FULL,
    READ_ONLY,
    CORRUPT,
    ROLLED_BACK,
    UNKNOWN_COMMIT,
    EXECUTION_FAILED,
}

sealed interface SqlValue {
    data object Null : SqlValue
    data class Text(val value: String) : SqlValue
    data class Integer(val value: Long) : SqlValue
    data class Real(val value: Double) : SqlValue {
        init { require(value.isFinite()) { "SQL 浮点数必须有限" } }
    }

    class Bytes(bytes: ByteArray) : SqlValue {
        private val content = bytes.copyOf()
        val size: Int get() = content.size
        fun copyBytes(): ByteArray = content.copyOf()

        override fun equals(other: Any?): Boolean = other is Bytes && content.contentEquals(other.content)
        override fun hashCode(): Int = content.contentHashCode()
    }
}

data class SqlCommand(val template: String, val values: List<SqlValue>) {
    init {
        require(template.isNotBlank() && template.length <= MAX_SQL_LENGTH) { "SQL 模板无效" }
        require(values.size <= MAX_BIND_VALUES) { "SQL 参数过多" }
    }
}

data class QuerySpec(
    val template: String,
    val values: List<SqlValue>,
    val maxRows: Int,
) {
    init {
        require(template.isNotBlank() && template.length <= MAX_SQL_LENGTH) { "查询模板无效" }
        require(maxRows in 1..MAX_QUERY_ROWS) { "查询行数上限无效" }
        require(values.size <= MAX_BIND_VALUES) { "查询参数过多" }
    }
}

/** 宿主复制的有限行结果；不暴露 ResultSet、连接或延迟迭代器。 */
class SqlRows(columns: List<String>, rows: List<SqlRow>) {
    val columns: List<String> = Collections.unmodifiableList(ArrayList(columns))
    val rows: List<SqlRow> = Collections.unmodifiableList(rows.map { row ->
        require(row.values.size == this.columns.size) { "SQL 行列数不一致" }
        SqlRow(row.values, this.columns)
    })

    init {
        require(this.columns.size <= MAX_COLUMNS) { "SQL 结果列过多" }
        require(this.columns.all { it.isNotBlank() }) { "SQL 列名不能为空" }
        require(this.columns.map { it.lowercase() }.distinct().size == this.columns.size) { "SQL 列名不能重复" }
        require(this.rows.size <= MAX_QUERY_ROWS) { "SQL 结果行过多" }
    }

    fun columnIndex(name: String): Int =
        columns.indexOfFirst { it.equals(name, ignoreCase = true) }
}

class SqlRow internal constructor(
    values: List<SqlValue>,
    private val columns: List<String> = emptyList(),
) {
    val values: List<SqlValue> = Collections.unmodifiableList(ArrayList(values))

    fun value(index: Int): SqlValue = values[index]

    fun value(column: String): SqlValue {
        val index = columns.indexOfFirst { it.equals(column, ignoreCase = true) }
        require(index >= 0) { "SQL 结果没有列：$column" }
        return values[index]
    }
}

data class MutationKey(val id: String, val payloadDigest: String) {
    init {
        require(id.matches(ID_PATTERN)) { "mutation id 无效" }
        require(payloadDigest.matches(SHA256_PATTERN)) { "payloadDigest 必须是 SHA-256 十六进制" }
    }

    companion object {
        private val ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
        private val SHA256_PATTERN = Regex("[0-9a-fA-F]{64}")
    }
}

fun interface TransactionWork {
    fun execute(tx: DbTransaction)
}

interface DbTransaction {
    fun execute(statement: SqlCommand): AffectedRows
    fun query(spec: QuerySpec): SqlRows
}

@JvmInline
value class AffectedRows(val value: Long) {
    init { require(value >= 0) { "受影响行数不能为负" } }
}

data class StorageOptions(
    val responseTimeoutMillis: Long,
    val maxResultBytes: Int,
) {
    init {
        require(responseTimeoutMillis in 1..MAX_RESPONSE_TIMEOUT_MILLIS) { "存储响应期限无效" }
        require(maxResultBytes in 1..MAX_RESULT_BYTES) { "存储结果预算无效" }
    }
}

data class CommitReceipt(
    val dataSourceId: String,
    val namespace: String,
    val mutationId: String,
    val payloadDigest: String,
    val commitId: String,
) {
    init {
        require(dataSourceId.isNotBlank()) { "dataSourceId 不能为空" }
        require(namespace.matches(Regex("[a-z][a-z0-9_.-]{0,63}"))) { "namespace 无效" }
        require(MutationKey(mutationId, payloadDigest).id == mutationId) { "回执 mutation key 无效" }
        require(commitId.isNotBlank() && commitId.length <= 128) { "commitId 无效" }
    }
}

sealed interface CommitLookup {
    data class Found(val receipt: CommitReceipt) : CommitLookup
    data class KeyConflict(val existingDigest: String) : CommitLookup
    data class Unresolved(val key: MutationKey) : CommitLookup
}

sealed interface StorageReadResult<out T : Any> {
    data class Value<T : Any>(val value: T) : StorageReadResult<T>
    data class Failed(val reason: StorageFailure, val diagnosticId: String? = null) : StorageReadResult<Nothing>
    data object CancelledBeforeStart : StorageReadResult<Nothing>
    data object TimedOut : StorageReadResult<Nothing>
}

sealed interface StorageWriteResult {
    data class Committed(val receipt: CommitReceipt) : StorageWriteResult
    data class AlreadyCommitted(val receipt: CommitReceipt) : StorageWriteResult
    data class Rejected(val reason: StorageFailure) : StorageWriteResult
    data class RolledBack(val reason: StorageFailure) : StorageWriteResult
    data object CancelledBeforeStart : StorageWriteResult
    data class UnknownCommit(val key: MutationKey) : StorageWriteResult
}

const val MAX_BIND_VALUES = 128
const val MAX_QUERY_ROWS = 10_000
const val MAX_COLUMNS = 128
const val MAX_SQL_LENGTH = 32 * 1024
const val MAX_RESPONSE_TIMEOUT_MILLIS = 60_000L
const val MAX_RESULT_BYTES = 4 * 1024 * 1024
