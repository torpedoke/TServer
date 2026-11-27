package tserver.runtime.io

import tserver.api.application.PluginState
import tserver.api.io.PluginIo
import tserver.api.storage.PluginStorage
import tserver.runtime.plugin.*
import tserver.runtime.storage.*
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 应用级服务，房间插件只借用所属租约；迁移结束后才允许构造插件入口。 */
class PluginNativeServices(private val backend: StorageBackend? = null, val runtime: PluginIoRuntime = PluginIoRuntime()) {
    private val serviceBroker = tserver.runtime.service.PluginServiceBroker()
    private val databases = hashMapOf<String, StorageDatabase>()
    private val failed = hashSetOf<String>()
    private val storageLock = Any()
    private val storageOwnerByPlugin = hashMapOf<String, String>()
    private val ownerStates = hashMapOf<String, StorageOwnerState>()
    private val plansByOwner = hashMapOf<String, StoragePlan>()
    private val importerOwners = hashMapOf<String, MutableSet<PluginIoRuntime.Owner>>()
    private var preparedCatalog: PluginCatalog? = null
    private var prepared = false
    private var startupExecutor: java.util.concurrent.ExecutorService? = null
    private var finalizer: java.util.concurrent.ExecutorService? = null
    private var finalization: java.util.concurrent.Future<*>? = null
    private var closeDeadline: Long? = null
    fun prepare(catalog: PluginCatalog) {
        check(!prepared); prepared = true
        preparedCatalog = catalog
        val startup = Executors.newSingleThreadExecutor { Thread(it, "tserver-storage-prepare").apply { isDaemon = true } }
        startupExecutor = startup
        try {
            startup.submit {
                fun fail(descriptor: PluginDescriptor, detail: String, error: Throwable? = null) {
                    synchronized(storageLock) { failed += descriptor.id }
                    catalog.diagnostics.record(descriptor, PluginState.FAILED, "STORAGE_PREPARE_FAILED", detail)
                    if (error != null) {
                        java.util.logging.Logger.getLogger(javaClass.name)
                            .log(java.util.logging.Level.WARNING, "插件存储准备失败：${descriptor.id}", error)
                    }
                }

                val descriptorsById = catalog.descriptors.associateBy { it.id }
                val plans = linkedMapOf<String, StoragePlan>()
                catalog.descriptors
                    .filter { it.storageNamespace != null && it.storageImport == null }
                    .forEach { owner ->
                        require(owner.storageNamespace == owner.id) { "存储 owner 必须使用自身 ID 作为命名空间" }
                        check(plans.put(owner.id, StoragePlan(owner)) == null) { "存储 owner 重复：${owner.id}" }
                    }
                catalog.descriptors.filter { it.storageImport != null }.forEach { importer ->
                    val owner = descriptorsById[importer.storageImport]
                    if (owner == null || owner.storageImport != null ||
                        owner.storageNamespace != importer.storageImport ||
                        owner.lifecycle != PluginLifecycle.APPLICATION) {
                        fail(importer, "共享存储 owner 未发现、已禁用、非应用级或未声明存储命名空间")
                    } else {
                        plans.getOrPut(owner.id) { StoragePlan(owner) }.importers += importer
                    }
                }

                if (plans.isNotEmpty() && backend == null) {
                    plans.values.forEach { plan ->
                        fail(plan.owner, "存储后端不可用")
                        plan.importers.forEach { fail(it, "所属 owner 的存储后端不可用") }
                    }
                } else {
                    plans.values.forEach { plan ->
                        try {
                            val database = requireNotNull(backend?.prepare(plan.owner)) {
                                "存储 owner 未返回数据库"
                            }
                            databases[plan.owner.id] = database
                            plan.importers.forEach { databases[it.id] = database }
                            synchronized(storageLock) {
                                plansByOwner[plan.owner.id] = plan
                                storageOwnerByPlugin[plan.owner.id] = plan.owner.id
                                ownerStates[plan.owner.id] = StorageOwnerState.PREPARED
                                plan.importers.forEach { importer ->
                                    storageOwnerByPlugin[importer.id] = plan.owner.id
                                }
                            }
                        } catch (error: Throwable) {
                            rethrowFatalPluginError(error)
                            fail(plan.owner, "存储迁移或启动资格检查失败；插件未构造，详见服务端日志", error)
                            plan.importers.forEach {
                                fail(it, "所属 owner 的存储迁移或启动资格检查失败；插件未构造", error)
                            }
                        }
                    }
                }
            }.get(60, TimeUnit.SECONDS)
        } finally { startup.shutdownNow() }
    }
    private data class StoragePlan(val owner: PluginDescriptor) {
        val importers = linkedSetOf<PluginDescriptor>()
    }
    private enum class StorageOwnerState { PREPARED, ENABLING, ENABLED, CLOSING, FAILED, CLOSED }

    fun beginEnable(descriptor: PluginDescriptor) {
        synchronized(storageLock) {
            val ownerId = storageOwnerByPlugin[descriptor.id] ?: return
            if (ownerId == descriptor.id && ownerStates[ownerId] == StorageOwnerState.PREPARED) {
                ownerStates[ownerId] = StorageOwnerState.ENABLING
            }
        }
    }

    fun enableSucceeded(descriptor: PluginDescriptor) {
        synchronized(storageLock) {
            val ownerId = storageOwnerByPlugin[descriptor.id] ?: return
            if (ownerId == descriptor.id && ownerStates[ownerId] == StorageOwnerState.ENABLING) {
                ownerStates[ownerId] = StorageOwnerState.ENABLED
            }
        }
    }

    fun enableFailed(descriptor: PluginDescriptor) {
        val revoked = ArrayList<PluginIoRuntime.Owner>()
        val affected = synchronized(storageLock) {
            failed += descriptor.id
            val ownerId = storageOwnerByPlugin[descriptor.id] ?: return@synchronized listOf(descriptor)
            if (ownerId != descriptor.id) return@synchronized listOf(descriptor)
            ownerStates[ownerId] = StorageOwnerState.FAILED
            val plan = plansByOwner[ownerId]
            plan?.importers.orEmpty().forEach { failed += it.id }
            importerOwners.remove(ownerId)?.let { revoked.addAll(it) }
            buildList {
                add(descriptor)
                plan?.importers?.forEach { add(it) }
            }
        }
        revoked.forEach { it.close() }
        affected.drop(1).forEach {
            preparedCatalog?.diagnostics?.record(
                it,
                PluginState.FAILED,
                "STORAGE_OWNER_UNAVAILABLE",
                "共享存储 owner 启用失败",
            )
        }
    }

    fun beginClose(descriptor: PluginDescriptor) {
        val revoked = synchronized(storageLock) {
            val ownerId = storageOwnerByPlugin[descriptor.id] ?: return@synchronized emptyList()
            if (ownerId != descriptor.id) return@synchronized emptyList()
            if (ownerStates[ownerId] != StorageOwnerState.FAILED) {
                ownerStates[ownerId] = StorageOwnerState.CLOSING
            }
            importerOwners.remove(ownerId).orEmpty().toList()
        }
        revoked.forEach { it.close() }
    }

    fun closed(descriptor: PluginDescriptor) {
        synchronized(storageLock) {
            val ownerId = storageOwnerByPlugin[descriptor.id] ?: return
            if (ownerId == descriptor.id && ownerStates[ownerId] != StorageOwnerState.FAILED) {
                ownerStates[ownerId] = StorageOwnerState.CLOSED
            }
        }
    }

    fun ready(descriptor: PluginDescriptor): Boolean = synchronized(storageLock) {
        if (descriptor.id in failed) return@synchronized false
        val ownerId = storageOwnerByPlugin[descriptor.id] ?: return@synchronized true
        val state = ownerStates[ownerId] ?: return@synchronized false
        if (descriptor.id == ownerId) {
            state == StorageOwnerState.PREPARED ||
                state == StorageOwnerState.ENABLING ||
                state == StorageOwnerState.ENABLED
        } else {
            state == StorageOwnerState.ENABLED
        }
    }
    fun owner(application: Boolean, active: () -> Boolean, scope: () -> IoScope = { IoScope() }) =
        runtime.owner(application, active, scope)
    fun storage(descriptor: PluginDescriptor, owner: PluginIoRuntime.Owner): PluginStorage {
        val database = databases[descriptor.id] ?: return PluginStorage.Unsupported
        var revokeUnavailableLease = false
        synchronized(storageLock) {
            val ownerId = storageOwnerByPlugin[descriptor.id]
            if (ownerId != null && ownerId != descriptor.id) {
                revokeUnavailableLease = ownerStates[ownerId] != StorageOwnerState.ENABLED
                if (!revokeUnavailableLease) {
                    importerOwners.getOrPut(ownerId) {
                        java.util.Collections.newSetFromMap(WeakHashMap<PluginIoRuntime.Owner, Boolean>())
                    } += owner
                }
            }
        }
        if (revokeUnavailableLease) owner.close()
        return LeasedPluginStorage(owner, database) { storageAccessible(descriptor.id) }
    }

    private fun storageAccessible(pluginId: String): Boolean = synchronized(storageLock) {
        if (pluginId in failed) return@synchronized false
        val ownerId = storageOwnerByPlugin[pluginId] ?: return@synchronized true
        val state = ownerStates[ownerId] ?: return@synchronized false
        if (pluginId == ownerId) {
            state == StorageOwnerState.PREPARED ||
                state == StorageOwnerState.ENABLING ||
                state == StorageOwnerState.ENABLED
        } else {
            state == StorageOwnerState.ENABLED
        }
    }
    internal fun services(
        descriptor: PluginDescriptor,
        owner: PluginIoRuntime.Owner,
        active: () -> Boolean,
    ): tserver.runtime.service.PluginServiceBroker.Publisher =
        serviceBroker.registry(descriptor.id, owner, active)
    fun hasStorage(descriptor: PluginDescriptor): Boolean = synchronized(storageLock) {
        databases.containsKey(descriptor.id) && descriptor.storageNamespace != null
    }

    fun revokeOwner(owner: String) {
        serviceBroker.revokeOwner(owner)
    }

    /** 宿主线程每次循环调用；限制本轮服务请求与 IO 回调数量，不阻塞房间推进。 */
    private var drainIoFirst = false
    private var drainingCallbacks = false
    fun drain() {
        check(!drainingCallbacks) { "Native callback boundary cannot reenter" }
        drainingCallbacks = true
        try {
            // Capture both before either subsystem may submit into the other.
            val services = serviceBroker.captureBoundary()
            val io = runtime.captureBoundary()
            val started = System.nanoTime()
            fun remaining() = (4_000_000L - (System.nanoTime() - started)).coerceAtLeast(0)
            val ioFirst = drainIoFirst
            drainIoFirst = !drainIoFirst
            if (ioFirst) {
                runtime.drain(io, maxNanos = minOf(2_000_000L, remaining()))
                serviceBroker.drain(services, maxNanos = minOf(2_000_000L, remaining()))
            } else {
                serviceBroker.drain(services, maxNanos = minOf(2_000_000L, remaining()))
                runtime.drain(io, maxNanos = minOf(2_000_000L, remaining()))
            }
        } finally { drainingCallbacks = false }
    }

    /** Freeze both native work queues after their accepted work and callbacks have drained. */
    fun pauseSubmissionsIfDrained(): Boolean {
        if (!serviceBroker.pauseSubmissionsIfDrained()) return false
        if (runtime.pauseSubmissionsIfDrained()) return true
        serviceBroker.resumeSubmissions()
        return false
    }

    fun resumeSubmissions() {
        runtime.resumeSubmissions()
        serviceBroker.resumeSubmissions()
    }

    /**
     * 只发起非阻塞关闭。该方法不满足 AutoCloseable 的完整释放语义；
     * 必须继续调用 [finishClose] 等待 worker 排空并关闭存储后端。
     */
    fun close() { serviceBroker.close(); runtime.close() }
    /** 必须在应用锁外调用。超时不释放仍在执行事务持有的连接与数据根锁。 */
    fun finishClose(timeoutMillis: Long = 10000): Boolean {
        val deadline = closeDeadline ?: (System.nanoTime() + timeoutMillis.coerceAtLeast(0) * 1_000_000).also { closeDeadline = it }
        serviceBroker.close()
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

    private companion object {
    }
}
