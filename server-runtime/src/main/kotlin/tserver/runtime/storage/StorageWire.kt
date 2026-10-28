package tserver.runtime.storage

import tserver.api.io.*
import tserver.api.storage.*

/** DB worker 的结果也走宿主可计量 DTO，JDBC 对象不会越过 worker 边界。 */
internal object StorageWire {
    private fun text(value: String?) = value?.let(IoValue::Text) ?: IoValue.Null
    private fun obj(vararg pairs: Pair<String, IoValue>) = IoValue.Record(pairs.toMap())
    private fun fields(value: IoValue) = (value as IoValue.Record).values
    private fun str(value: IoValue?) = (value as? IoValue.Text)?.value
    private fun receipt(value: CommitReceipt?): IoValue = value?.let {
        obj("key" to text(it.key), "hash" to text(it.fingerprint), "rows" to text(it.changedRows.toString()))
    } ?: IoValue.Null
    private fun receipt(value: IoValue?): CommitReceipt? = (value as? IoValue.Record)?.values?.let {
        CommitReceipt(str(it["key"])!!, str(it["hash"])!!, str(it["rows"])!!.toLong())
    }
    fun encode(value: StorageWriteResult): IoValue = obj("state" to text(value.state.name),
        "receipt" to receipt(value.receipt), "failure" to text(value.failure?.name))
    fun encode(value: CommitLookup): IoValue = obj("state" to text(value.state.name), "receipt" to receipt(value.receipt))
    fun encode(value: TransactionResult): IoValue = when (value) {
        is TransactionResult.Committed -> obj("state" to text("COMMITTED"), "receipt" to receipt(value.receipt))
        is TransactionResult.AlreadyCommitted -> obj("state" to text("ALREADY_COMMITTED"), "receipt" to receipt(value.receipt))
        is TransactionResult.KeyConflict -> obj("state" to text("KEY_CONFLICT"), "receipt" to receipt(value.receipt))
        is TransactionResult.PreconditionFailed -> obj("state" to text("PRECONDITION_FAILED"),
            "step" to text(value.stepIndex.toString()), "rows" to text(value.actualRows.toString()))
        is TransactionResult.Failed -> obj("state" to text("FAILED"), "failure" to text(value.reason.name))
        TransactionResult.OutcomeUnknown -> obj("state" to text("UNKNOWN"))
    }
    fun transaction(result: IoResult): TransactionResult {
        if (result !is IoResult.Completed) return when (result) {
            IoResult.CancelledBeforeStart -> TransactionResult.Failed(StorageFailure.CANCELLED)
            // 工作可能已提交而结果编码、交付或计量失败；不能推断没有副作用。
            else -> TransactionResult.OutcomeUnknown
        }
        val f = fields(result.value)
        return when (str(f["state"])) {
            "COMMITTED" -> TransactionResult.Committed(requireNotNull(receipt(f["receipt"])))
            "ALREADY_COMMITTED" -> TransactionResult.AlreadyCommitted(requireNotNull(receipt(f["receipt"])))
            "KEY_CONFLICT" -> TransactionResult.KeyConflict(requireNotNull(receipt(f["receipt"])))
            "PRECONDITION_FAILED" -> TransactionResult.PreconditionFailed(str(f["step"])!!.toInt(), str(f["rows"])!!.toLong())
            "FAILED" -> TransactionResult.Failed(StorageFailure.valueOf(str(f["failure"])!!))
            else -> TransactionResult.OutcomeUnknown
        }
    }
    fun encode(value: StorageReadResult): IoValue = obj("failure" to text(value.failure?.name),
        "columns" to IoValue.Array(value.rows?.columns.orEmpty().map(IoValue::Text)),
        "rows" to IoValue.Array(value.rows?.rows.orEmpty().map { row -> IoValue.Array(row.map { column -> when (column) {
            SqlValue.Null -> IoValue.Null
            is SqlValue.Text -> obj("text" to text(column.value))
            is SqlValue.Integer -> obj("integer" to text(column.value.toString()))
            is SqlValue.Real -> obj("real" to IoValue.Number(column.value))
            is SqlValue.Blob -> IoValue.Bytes(column.value)
        } }) }))
    private fun failure(result: IoResult): StorageFailure = when (result) {
        IoResult.CancelledBeforeStart -> StorageFailure.CANCELLED
        is IoResult.OutcomeUnknown -> StorageFailure.OUTCOME_UNKNOWN
        is IoResult.Failed -> if (result.reason == IoFailure.RESULT_TOO_LARGE) StorageFailure.LIMIT_EXCEEDED else StorageFailure.EXECUTION_FAILED
        else -> StorageFailure.EXECUTION_FAILED
    }
    fun write(result: IoResult): StorageWriteResult {
        if (result !is IoResult.Completed) {
            if (result == IoResult.CancelledBeforeStart) {
                return StorageWriteResult(StorageWriteState.FAILED, failure = StorageFailure.CANCELLED)
            }
            return StorageWriteResult(StorageWriteState.UNKNOWN_COMMIT, failure = StorageFailure.OUTCOME_UNKNOWN)
        }
        val f = fields(result.value)
        return StorageWriteResult(StorageWriteState.valueOf(str(f["state"])!!), receipt(f["receipt"]),
            str(f["failure"])?.let(StorageFailure::valueOf))
    }
    fun commit(result: IoResult): CommitLookup {
        if (result !is IoResult.Completed) return CommitLookup(CommitState.UNKNOWN)
        val f = fields(result.value)
        return CommitLookup(CommitState.valueOf(str(f["state"])!!), receipt(f["receipt"]))
    }
    fun read(result: IoResult): StorageReadResult {
        if (result !is IoResult.Completed) return StorageReadResult(failure = failure(result))
        val f = fields(result.value)
        str(f["failure"])?.let { return StorageReadResult(failure = StorageFailure.valueOf(it)) }
        val columns = (f["columns"] as IoValue.Array).values.map { str(it)!! }
        val rows = (f["rows"] as IoValue.Array).values.map { row -> (row as IoValue.Array).values.map { v -> when (v) {
            IoValue.Null -> SqlValue.Null
            is IoValue.Bytes -> SqlValue.Blob(v.value)
            is IoValue.Record -> when {
                "integer" in v.values -> SqlValue.Integer(str(v.values["integer"])!!.toLong())
                "text" in v.values -> SqlValue.Text(str(v.values["text"])!!)
                else -> SqlValue.Real((v.values["real"] as IoValue.Number).value)
            }
            else -> error("Invalid SQL value")
        } } }
        return StorageReadResult(SqlRows(columns, rows))
    }
}
