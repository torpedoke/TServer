package tserver.runtime.storage

import tserver.api.io.CancellationSignal
import tserver.api.storage.*
import tserver.runtime.plugin.PluginDescriptor

/** 驱动隔离在 server-storage-jdbc；只在后台启动线程或该库的串行 DB lane 调用。 */
interface StorageBackend : AutoCloseable {
    fun prepare(descriptor: PluginDescriptor): StorageDatabase?
}
interface StorageDatabase {
    val lane: String
    fun read(query: QuerySpec, signal: CancellationSignal): StorageReadResult
    fun write(key: MutationKey, commands: List<SqlCommand>, signal: CancellationSignal): StorageWriteResult
    fun transact(request: TransactionRequest, signal: CancellationSignal): TransactionResult
    fun findCommit(key: MutationKey, signal: CancellationSignal): CommitLookup
}
