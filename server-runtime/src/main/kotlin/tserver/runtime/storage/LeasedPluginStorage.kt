package tserver.runtime.storage

import tserver.api.io.*
import tserver.api.storage.*
import tserver.runtime.io.PluginIoRuntime

internal class LeasedPluginStorage(
    private val owner: PluginIoRuntime.Owner,
    private val database: StorageDatabase,
    private val available: () -> Boolean = { true },
) : PluginStorage {
    override fun read(query: QuerySpec, sink: CompletionSink<StorageReadResult>, options: IoOptions): IoSubmission {
        if (!available()) return IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
        try { size(query.sql, query.bindings) } catch (_: IllegalArgumentException) {
            return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
        }
        val copied = try { query.copy(bindings = copy(query.bindings)).also { validateText(it.sql, 65536) } }
            catch (_: IllegalArgumentException) { return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT) }
        val inputBytes = try { size(copied.sql, copied.bindings) }
            catch (_: IllegalArgumentException) { return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT) }
        return owner.submitLane(options, sink.target.sink { sink.handler.handle(StorageWire.read(it)) }, database.lane,
            guarded { signal -> StorageWire.encode(database.read(copied, signal)) }, inputBytes)
    }
    override fun write(key: MutationKey, commands: List<SqlCommand>, sink: CompletionSink<StorageWriteResult>, options: IoOptions): IoSubmission {
        if (!available()) return IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
        if (!valid(key)) return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
        if (commands.size !in 1..100) return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
        try { commands.sumOf { size(it.sql, it.bindings).toLong() }.also {
            require(it <= 4L*1024*1024)
        }.toInt() } catch (_: IllegalArgumentException) { return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT) }
        val copied = try { commands.map { it.copy(bindings = copy(it.bindings)).also { validateText(it.sql, 65536) } }.also {
            require(it.sumOf { command -> command.sql.length.toLong() + command.bindings.sumOf(::size) } <= 4L*1024*1024)
        } } catch (_: IllegalArgumentException) { return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT) }
        val inputBytes = copied.sumOf { size(it.sql, it.bindings).toLong() }.toInt()
        return owner.submitLane(options, sink.target.sink { sink.handler.handle(StorageWire.write(it)) }, database.lane,
            guarded { signal -> StorageWire.encode(database.write(key, copied, signal)) }, inputBytes)
    }
    override fun findCommit(key: MutationKey, sink: CompletionSink<CommitLookup>, options: IoOptions): IoSubmission {
        if (!available()) return IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
        if (!valid(key)) return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
        return owner.submitLane(options, sink.target.sink { sink.handler.handle(StorageWire.commit(it)) }, database.lane,
            guarded { signal -> StorageWire.encode(database.findCommit(key, signal)) })
    }
    override fun transact(request: TransactionRequest, sink: CompletionSink<TransactionResult>, options: IoOptions): IoSubmission {
        if (!available()) return IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
        if (!valid(request.key) || request.steps.size !in 1..100) return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
        val copied = try {
            request.copy(steps = request.steps.map { step ->
                when (val e = step.expect) {
                    is RowExpectation.Exactly -> require(e.count >= 0)
                    is RowExpectation.Between -> require(e.min >= 0 && e.max >= e.min)
                    null -> Unit
                }
                val command = step.command
                validateText(command.sql, 65536)
                step.copy(command = command.copy(bindings = copy(command.bindings)))
            }).also { require(it.steps.sumOf { step -> size(step.command.sql, step.command.bindings).toLong() } <= 4L*1024*1024) }
        } catch (_: IllegalArgumentException) { return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT) }
        val inputBytes = copied.steps.sumOf { size(it.command.sql, it.command.bindings).toLong() }.toInt()
        return owner.submitLane(options, sink.target.sink { sink.handler.handle(StorageWire.transaction(it)) }, database.lane,
            guarded { signal -> StorageWire.encode(database.transact(copied, signal)) }, inputBytes)
    }
    private fun guarded(work: (CancellationSignal) -> IoValue) = IoWork { signal ->
        check(available()) { "共享存储 owner 已关闭" }
        work(signal)
    }
    private fun valid(key: MutationKey) = key.value.matches(Regex("[A-Za-z0-9_.:-]{1,256}"))

    private fun copy(values: List<SqlValue>): List<SqlValue> {
        require(values.size <= 1024)
        require(values.sumOf(::size) <= 4L*1024*1024)
        values.forEach { when (it) {
            is SqlValue.Text -> validateText(it.value, 4*1024*1024)
            is SqlValue.Real -> require(it.value.isFinite())
            else -> Unit
        } }
        return values.map { if (it is SqlValue.Blob) SqlValue.Blob(it.value) else it }
    }
    private fun size(value: SqlValue): Long = when (value) {
        is SqlValue.Blob -> value.size.toLong()
        is SqlValue.Text -> value.value.length.toLong() * 3
        else -> 8
    }
    private fun size(sql: String, values: List<SqlValue>): Int {
        require(values.size <= 1024 && sql.length <= 65536)
        val size = sql.length.toLong() * 3 + values.sumOf(::size)
        require(size <= 4L*1024*1024)
        return size.toInt()
    }
    private fun validateText(value: String, max: Int) {
        require(value.length <= max && Charsets.UTF_8.newEncoder().canEncode(value))
        require(value.toByteArray(Charsets.UTF_8).size <= max)
    }
}
