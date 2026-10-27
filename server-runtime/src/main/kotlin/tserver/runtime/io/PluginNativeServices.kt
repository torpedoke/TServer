package tserver.runtime.io

import tserver.api.application.PluginState
import tserver.api.io.PluginIo
import tserver.api.storage.PluginStorage
import tserver.runtime.plugin.*
import tserver.runtime.storage.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 应用级服务，房间插件只借用所属租约；迁移结束后才允许构造插件入口。 */
class PluginNativeServices(private val backend: StorageBackend? = null, val runtime: PluginIoRuntime = PluginIoRuntime()) : AutoCloseable {
    private val databases = hashMapOf<String, StorageDatabase>()
    private val failed = hashSetOf<String>()
    private var prepared = false
    private var startupExecutor: java.util.concurrent.ExecutorService? = null
    private var finalizer: java.util.concurrent.ExecutorService? = null
    private var finalization: java.util.concurrent.Future<*>? = null
    private var closeDeadline: Long? = null
    fun prepare(catalog: PluginCatalog) {
        check(!prepared); prepared = true
        val startup = Executors.newSingleThreadExecutor { Thread(it, "tserver-storage-prepare").apply { isDaemon = true } }
        startupExecutor = startup
        try {
            startup.submit {
                catalog.descriptors.forEach { descriptor ->
                    try {
                        if (descriptor.storageNamespace != null && backend == null) error("存储后端不可用")
                        backend?.prepare(descriptor)?.let { databases[descriptor.id] = it }
                    } catch (error: Throwable) {
                        rethrowFatalPluginError(error)
                        failed += descriptor.id
                        catalog.diagnostics.record(descriptor, PluginState.FAILED, "STORAGE_PREPARE_FAILED",
                            "存储迁移或启动资格检查失败；插件未构造，详见服务端日志")
                        java.util.logging.Logger.getLogger(javaClass.name)
                            .log(java.util.logging.Level.WARNING, "插件存储准备失败：${descriptor.id}", error)
                    }
                }
            }.get(60, TimeUnit.SECONDS)
        } finally { startup.shutdownNow() }
    }
    fun ready(descriptor: PluginDescriptor) = descriptor.id !in failed
    fun owner(application: Boolean, active: () -> Boolean, scope: () -> IoScope = { IoScope() }) =
        runtime.owner(application, active, scope)
    fun storage(descriptor: PluginDescriptor, owner: PluginIoRuntime.Owner): PluginStorage =
        databases[descriptor.id]?.let { LeasedPluginStorage(owner, it) } ?: PluginStorage.Unsupported
    fun drain() = runtime.drain()
    override fun close() { runtime.close() }
    /** 必须在应用锁外调用。超时不释放仍在执行事务持有的连接与数据根锁。 */
    fun finishClose(timeoutMillis: Long = 10000): Boolean {
        val deadline = closeDeadline ?: (System.nanoTime() + timeoutMillis.coerceAtLeast(0) * 1_000_000).also { closeDeadline = it }
        runtime.close()
        val preparation = startupExecutor
        if (preparation != null && !preparation.awaitTermination(
                (deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)) return false
        val remaining = ((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(0)
        if (!runtime.awaitTermination(remaining)) return false
        if (backend == null) return true
        if (finalization == null) {
            finalizer = Executors.newSingleThreadExecutor { Thread(it, "tserver-storage-close").apply { isDaemon = true } }
            finalization = finalizer!!.submit { backend.close() }
            finalizer!!.shutdown()
        }
        return try {
            finalization!!.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            true
        } catch (_: java.util.concurrent.TimeoutException) {
            false // finalizer 保留真实资源；不重新发起关闭，也不声称已释放。
        } catch (error: java.util.concurrent.ExecutionException) {
            rethrowFatalPluginError(error.cause ?: error)
            finalization = null
            false
        }
    }
}
