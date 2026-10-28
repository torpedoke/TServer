package tserver.api.storage

import tserver.api.io.*
import java.util.Collections

sealed interface SqlValue {
    data object Null : SqlValue
    data class Text(val value: String) : SqlValue
    data class Integer(val value: Long) : SqlValue
    data class Real(val value: Double) : SqlValue
    class Blob(value: ByteArray) : SqlValue {
        private val data = value.copyOf()
        val size: Int get() = data.size
        val value: ByteArray get() = data.copyOf()
    }
}
data class SqlCommand(val sql: String, val bindings: List<SqlValue> = emptyList())
data class QuerySpec(val sql: String, val bindings: List<SqlValue> = emptyList(), val maxRows: Int = 1000,
                     val maxBytes: Int = 65536)
class SqlRows(columns: List<String>, rows: List<List<SqlValue>>) {
    val columns: List<String> = Collections.unmodifiableList(columns.toList())
    val rows: List<List<SqlValue>> = Collections.unmodifiableList(rows.map { Collections.unmodifiableList(it.toList()) })
}
data class MutationKey(val value: String)
data class CommitReceipt(val key: String, val fingerprint: String, val changedRows: Long)
enum class StorageFailure { UNAVAILABLE, INVALID_ARGUMENT, LIMIT_EXCEEDED, EXECUTION_FAILED, CANCELLED, OUTCOME_UNKNOWN }
data class StorageReadResult(val rows: SqlRows? = null, val failure: StorageFailure? = null)
enum class StorageWriteState { COMMITTED, ALREADY_COMMITTED, KEY_CONFLICT, UNKNOWN_COMMIT, FAILED }
data class StorageWriteResult(val state: StorageWriteState, val receipt: CommitReceipt? = null,
                              val failure: StorageFailure? = null)
enum class CommitState { FOUND, MISSING, UNKNOWN }
data class CommitLookup(val state: CommitState, val receipt: CommitReceipt? = null)

sealed interface RowExpectation {
    data class Exactly(val count: Long) : RowExpectation
    data class Between(val min: Long, val max: Long) : RowExpectation
}
data class TransactionStep(val command: SqlCommand, val expect: RowExpectation? = null)
data class TransactionRequest(val key: MutationKey, val steps: List<TransactionStep>)
sealed interface TransactionResult {
    data class Committed(val receipt: CommitReceipt) : TransactionResult
    data class AlreadyCommitted(val receipt: CommitReceipt) : TransactionResult
    data class KeyConflict(val receipt: CommitReceipt) : TransactionResult
    data class PreconditionFailed(val stepIndex: Int, val actualRows: Long) : TransactionResult
    data class Failed(val reason: StorageFailure) : TransactionResult
    data object OutcomeUnknown : TransactionResult
}

/**
 * 数据库归宿主，命名空间与迁移来自插件描述符；只开放绑定参数的 SELECT 和短 DML 批事务。
 * 同一 key/相同批次跨重启去重；同键不同参数返回 KEY_CONFLICT。不涉及游戏动作的原子性。
 * 回调只能落到本租约捕获的目标；超时不推断回滚，也不自动重试。
 */
interface PluginStorage {
    fun read(query: QuerySpec, sink: CompletionSink<StorageReadResult>, options: IoOptions = IoOptions()): IoSubmission
    fun write(key: MutationKey, commands: List<SqlCommand>, sink: CompletionSink<StorageWriteResult>,
              options: IoOptions = IoOptions()): IoSubmission
    /**
     * 与 write/transact 共用同一 namespace 串行 lane。回调成功返回 MISSING 时，
     * 此前已受理的该 lane 任务均不会在之后提交；可据此用原 key/原请求安全重交。
     * UNKNOWN、回调丢失或租约失效不构成 barrier，调用方不得据此重放。
     */
    fun findCommit(key: MutationKey, sink: CompletionSink<CommitLookup>, options: IoOptions = IoOptions()): IoSubmission
    /** 条件不符则全部回滚；回调丢失或结果未知时须使用原 key 查询持久回执。 */
    fun transact(request: TransactionRequest, sink: CompletionSink<TransactionResult>,
                 options: IoOptions = IoOptions()): IoSubmission
    object Unsupported : PluginStorage {
        override fun read(query: QuerySpec, sink: CompletionSink<StorageReadResult>, options: IoOptions) = unavailable()
        override fun write(key: MutationKey, commands: List<SqlCommand>, sink: CompletionSink<StorageWriteResult>, options: IoOptions) = unavailable()
        override fun findCommit(key: MutationKey, sink: CompletionSink<CommitLookup>, options: IoOptions) = unavailable()
        override fun transact(request: TransactionRequest, sink: CompletionSink<TransactionResult>, options: IoOptions) = unavailable()
        private fun unavailable() = IoSubmission.Rejected(IoFailure.UNAVAILABLE)
    }
}
