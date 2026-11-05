package tserver.runtime.plugin

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.application.PluginResources
import tserver.api.application.PluginState
import tserver.api.application.ServerView
import tserver.api.Registration
import tserver.api.web.PluginWeb
import tserver.runtime.application.PluginResourceScope
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 应用级插件宿主：只加载共享目录中 `lifecycle=application` 的 [ApplicationPlugin]，
 * 生命周期长于房间，不因关房而停用；调用时机由 launcher 负责。
 *
 * 启停约定与 [PluginHost] 一致，由宿主线程串行调用。单个插件启用或清理失败被隔离记录，
 * 不吞 JVM 致命错误；清理失败时保留租约引用，可再次 [close] 重试。
 */
class ApplicationPluginHost(
    private val directory: Path,
    private val catalog: PluginCatalog,
    private val serviceFactory: ApplicationPluginServiceFactory,
    private val nativeServices: tserver.runtime.io.PluginNativeServices? = null,
) : AutoCloseable {
    private val logger = Logger.getLogger(ApplicationPluginHost::class.java.name)
    private val callbackTiming = tserver.runtime.CallbackTiming(logger)
    private val leases = mutableListOf<Lease>()
    private var started = false

    /**
     * 只报告启用成功且租约仍活跃的插件 ID。
     * 已撤销但清理失败、等待重试的租约，以及启用失败回滚中的租约都不算启用成功。
     */
    @Synchronized
    fun enabledPluginIds(): Set<String> =
        leases.filter { it.isEnabled }.mapTo(LinkedHashSet()) { it.descriptor.id }

    @Synchronized
    fun start() {
        check(!started) { "应用插件宿主已经启动" }
        started = true
        Files.createDirectories(directory)
        catalog.forLifecycle(PluginLifecycle.APPLICATION)
            .sortedBy { if (it.storageNamespace != null) 0 else 1 }
            .forEach { if (nativeServices?.ready(it) != false) enable(it) }
    }

    private fun enable(descriptor: PluginDescriptor) {
        val missing = descriptor.requiredHostCapabilities - applicationHostCapabilities(nativeServices != null)
        if (missing.isNotEmpty()) {
            catalog.diagnostics.record(descriptor, PluginState.FAILED, "CAPABILITY_MISSING",
                "应用宿主缺少必需能力：${missing.joinToString { it.id }}")
            return
        }
        nativeServices?.beginEnable(descriptor)
        val loader = URLClassLoader(
            arrayOf(descriptor.file.toUri().toURL()),
            PluginApiParent(ApplicationPlugin::class.java.classLoader),
        )
        var lease: Lease? = null
        try {
            val entry = Class.forName(descriptor.main, true, loader)
            require(entry.classLoader === loader && ApplicationPlugin::class.java.isAssignableFrom(entry)) {
                "入口必须是本 jar 的 ApplicationPlugin 实现"
            }
            val plugin = entry.getConstructor().newInstance() as ApplicationPlugin
            val owned = Lease(descriptor, plugin, loader)
            lease = owned
            leases += owned
            owned.attachServices(serviceFactory.create(descriptor, owned.assets) { owned.isActive })
            owned.markEnableStarted()
            callbackTiming.measure("application plugin ${descriptor.id} onEnable") { plugin.onEnable(owned.context) }
            owned.markEnableSucceeded()
            nativeServices?.enableSucceeded(descriptor)
            catalog.diagnostics.enabled(descriptor)
            logger.info("应用插件已启用：${descriptor.name} ${descriptor.version}，作者=${descriptor.author}，ID=${descriptor.id}")
        } catch (error: Throwable) {
            // 反射构造与静态初始化可能包装插件抛出的错误，先解包再判定 JVM 致命错误。
            val cause = pluginFailureCause(error)
            nativeServices?.enableFailed(descriptor)
            catalog.diagnostics.failed(descriptor, error)
            val fatal = cause.takeIf { isFatalPluginError(it) }
            val failed = lease
            try {
                // 先释放已创建的类加载器/租约，避免致命错误时泄漏 jar 句柄；清理失败不覆盖 fatal。
                if (failed == null) loader.close() else failed.close()
                // 回滚已完成时不能把租约留在宿主列表里，否则插件类加载器与入口对象会随宿主常驻。
                if (failed != null && failed.isFullyClosed) leases.remove(failed)
            } catch (cleanup: Throwable) {
                val cleanupCause = pluginFailureCause(cleanup)
                if (fatal != null) {
                    if (cleanupCause !== fatal) fatal.addSuppressed(cleanupCause)
                } else if (isFatalPluginError(cleanupCause)) {
                    throw cleanupCause
                }
                logger.log(Level.WARNING, "应用插件启用失败后的清理失败：${descriptor.id}", cleanup)
            }
            logger.log(Level.WARNING, "应用插件启用失败：${descriptor.id}", cause)
            if (fatal != null) throw fatal
        }
    }

    /**
     * 释放全部租约；失败的租约保留在列表中，后续 [close] 会重试。
     * 所有租约都会尝试一次，最后汇总抛出首个失败（其余作为 suppressed）。
     */
    @Synchronized
    override fun close() {
        val failures = ArrayList<Throwable>()
        for (index in leases.indices.reversed()) {
            val lease = leases[index]
            try {
                lease.close()
                if (lease.isFullyClosed) leases.removeAt(index)
            } catch (error: Throwable) {
                rethrowFatalPluginError(error)
                logger.log(Level.WARNING, "应用插件资源清理失败：${lease.descriptor.id}", error)
                failures += error
                if (lease.isFullyClosed) leases.removeAt(index)
            }
        }
        if (failures.isEmpty()) return
        val primary = failures.first()
        failures.drop(1).forEach { if (it !== primary) primary.addSuppressed(it) }
        throw primary
    }

    /**
     * 一次应用插件启用租约。`close` 可重入：首次调用撤销活跃标记并执行 onDisable，
     * 之后每次都尝试补齐未完成的服务/资源/加载器清理，直到全部确认成功。
     */
    private inner class Lease(
        val descriptor: PluginDescriptor,
        private val plugin: ApplicationPlugin,
        private val loader: URLClassLoader,
    ) : AutoCloseable {
        @Volatile
        private var active = true

        @Volatile
        private var fullyClosed = false

        private var enableStarted = false
        @Volatile
        private var enableSucceeded = false
        private var disableCalled = false
        private var services: ApplicationPluginServices? = null
        private val scope = PluginResourceScope()
        private val ioOwner = nativeServices?.owner(true, { active })
        private val serviceRegistry = ioOwner?.let { nativeServices?.services(descriptor, it) { active } }
            ?: tserver.api.service.PluginServiceRegistry.Unsupported

        /**
         * 租约内的资源入口：撤销后（含 onDisable 与启用失败回滚）拒绝接管新资源，
         * 且不关闭调用方资源，保持 [PluginResources.own] 的失败所有权约定。
         */
        private val leaseResources: PluginResources = object : PluginResources {
            override fun own(resource: AutoCloseable): Registration {
                check(active) { "插件租约已撤销，拒绝接管新资源" }
                return scope.own(resource)
            }
        }

        /** 只读取本插件 jar 的精确条目；不通过类加载器或父加载器查找资源。 */
        val assets: PluginAssets = JarPluginAssets(descriptor.file)

        val isActive: Boolean get() = active

        /** 只有 onEnable 正常返回且租约未被撤销，才算启用成功。 */
        val isEnabled: Boolean get() = active && enableSucceeded

        val isFullyClosed: Boolean get() = fullyClosed

        fun markEnableStarted() {
            enableStarted = true
        }

        fun markEnableSucceeded() {
            enableSucceeded = true
        }

        fun attachServices(created: ApplicationPluginServices) {
            services = created
        }

        val context: ApplicationPluginContext = object : ApplicationPluginContext {
            override val io get() = ioOwner ?: tserver.api.io.PluginIo.Unsupported
            override val storage get() = ioOwner?.let { nativeServices!!.storage(descriptor, it) } ?: tserver.api.storage.PluginStorage.Unsupported
            override val scheduler get() = ioOwner?.scheduler ?: tserver.api.schedule.PluginScheduler.Unsupported
            override fun supports(capability: tserver.api.HostCapability): Boolean = when (capability) {
                tserver.api.HostCapability.APPLICATION_CONTEXT,
                tserver.api.HostCapability.SERVICES -> true
                else -> false
            }
            override val services: tserver.api.service.PluginServiceRegistry get() = serviceRegistry
            override val pluginId: String get() = descriptor.id
            override val dataDirectory: Path by lazy {
                directory.resolve(descriptor.id).also { Files.createDirectories(it) }
            }
            override val logger: Logger get() = Logger.getLogger("tserver.plugin.${descriptor.id}")
            override val web: PluginWeb get() = requireNotNull(this@Lease.services) { "应用插件服务尚未创建" }.web
            override val server: ServerView get() = requireNotNull(this@Lease.services) { "应用插件服务尚未创建" }.server
            override val resources: PluginResources get() = leaseResources
        }

        @Synchronized
        override fun close() {
            if (fullyClosed) return
            catalog.diagnostics.closing(descriptor)
            nativeServices?.beginClose(descriptor)
            (serviceRegistry as? AutoCloseable)?.close()
            // 先撤销租约，防止 onDisable 与清理期间产生新的路由、操作或资源登记。
            active = false
            ioOwner?.close()
            if (enableStarted && !disableCalled) {
                disableCalled = true
                try {
                    callbackTiming.measure("application plugin ${descriptor.id} onDisable") { plugin.onDisable() }
                } catch (error: Throwable) {
                    rethrowFatalPluginError(pluginFailureCause(error))
                    logger.log(Level.WARNING, "应用插件停用异常：${descriptor.id}", error)
                }
            }

            var failure: Throwable? = null
            val current = services
            if (current != null) {
                try {
                    // 先撤路由与操作能力，失败时保留引用供再次 close。
                    current.close()
                    services = null
                } catch (error: Throwable) {
                    rethrowFatalPluginError(pluginFailureCause(error))
                    logger.log(Level.WARNING, "应用插件服务清理失败：${descriptor.id}", error)
                    failure = error
                }
            }
            try {
                // 再回收插件登记的资源；作用域内部保留失败项供重试。
                scope.close()
            } catch (error: Throwable) {
                rethrowFatalPluginError(pluginFailureCause(error))
                logger.log(Level.WARNING, "应用插件资源回收失败：${descriptor.id}", error)
                failure = combine(failure, error)
            }
            // 服务关闭可能持续失败；资源和服务的清理是独立进度，不能被另一项失败挡住。
            // 只有两者都确认完成后才关闭加载器，避免把仍可重试的服务和插件对象一并丢弃。
            if (ioOwner?.isDrained() == false) throw tserver.runtime.io.PluginWorkDrainingException()
            if (services == null && scope.isEmpty()) {
                try {
                    loader.close()
                    fullyClosed = true
                    nativeServices?.closed(descriptor)
                    catalog.diagnostics.closing(descriptor, true)
                } catch (error: Throwable) {
                    rethrowFatalPluginError(pluginFailureCause(error))
                    logger.log(Level.WARNING, "应用插件类加载器关闭失败：${descriptor.id}", error)
                    failure = combine(failure, error)
                }
            }
            if (failure != null) throw failure
        }

        private fun combine(current: Throwable?, next: Throwable): Throwable {
            if (current == null) return next
            if (next !== current) current.addSuppressed(next)
            return current
        }
    }
}

private fun applicationHostCapabilities(nativeServicesAvailable: Boolean): Set<tserver.api.HostCapability> = buildSet {
    add(tserver.api.HostCapability.APPLICATION_CONTEXT)
    add(tserver.api.HostCapability.RESOURCES)
    add(tserver.api.HostCapability.WEB)
    add(tserver.api.HostCapability.SERVER)
    if (nativeServicesAvailable) {
        add(tserver.api.HostCapability.IO)
        add(tserver.api.HostCapability.STORAGE)
        add(tserver.api.HostCapability.SCHEDULER)
        add(tserver.api.HostCapability.SERVICES)
    }
}

/**
 * 应用插件静态资源读取：每次只打开当前描述符指向的 jar，按精确条目名查找。
 * 名字不安全、条目不存在、目录或超过 `maxBytes` 时返回 null；不调用 `getResource` 回退父加载器。
 */
internal class JarPluginAssets(private val file: Path) : PluginAssets {
    override fun read(resourceName: String, maxBytes: Int): ByteArray? {
        require(maxBytes >= 0) { "maxBytes 不能为负" }
        if (!isSafeJarEntryName(resourceName)) return null
        return try {
            JarFile(file.toFile()).use { jar ->
                val entry = jar.getJarEntry(resourceName) ?: return null
                if (entry.isDirectory) return null
                // 先看元数据中的长度，避免为明显超限的条目建立流。
                if (entry.size > maxBytes) return null
                jar.getInputStream(entry).use { input -> readLimited(input, maxBytes) }
            }
        } catch (error: IOException) {
            null
        }
    }

    /** 流式读取并限制总字节数，防止声明长度缺失或与实际不符时超额读取。 */
    private fun readLimited(input: InputStream, maxBytes: Int): ByteArray? {
        val output = ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun isSafeJarEntryName(name: String): Boolean {
        if (name.isEmpty() || name.length > MAX_NAME_LENGTH) return false
        if (name.startsWith('/')) return false
        if (name.any { it == '\\' || it == '\u0000' || Character.isISOControl(it) }) return false
        val segments = name.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        // 拒绝盘符式绝对路径，例如 C:/panel/index.html。
        return !segments[0].endsWith(':')
    }

    private companion object {
        const val MAX_NAME_LENGTH = 512
    }
}
