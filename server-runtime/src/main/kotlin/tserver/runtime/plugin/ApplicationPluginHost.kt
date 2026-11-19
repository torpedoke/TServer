package tserver.runtime.plugin

import tserver.api.HostCapability
import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.application.PluginResources
import tserver.api.application.PluginState
import tserver.api.application.ServerView
import tserver.api.Registration
import tserver.api.io.PluginIo
import tserver.api.schedule.PluginScheduler
import tserver.api.service.PluginServiceRegistry
import tserver.api.storage.PluginStorage
import tserver.api.web.PluginWeb
import tserver.runtime.application.PluginResourceScope
import tserver.runtime.io.PluginIoRuntime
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
    private var closeRequested = false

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
        check(!closeRequested) { "应用插件宿主已关闭" }
        started = true
        Files.createDirectories(directory)
        catalog.forLifecycle(PluginLifecycle.APPLICATION)
            .sortedBy { if (it.storageNamespace != null) 0 else 1 }
            .forEach { if (!closeRequested && nativeServices?.ready(it) != false) enable(it) }
    }

    private fun enable(descriptor: PluginDescriptor) {
        nativeServices?.beginEnable(descriptor)
        val loader = URLClassLoader(
            arrayOf(descriptor.file.toUri().toURL()),
            PluginApiParent(ApplicationPlugin::class.java.classLoader),
        )
        var lease: Lease? = null
        try {
            // 先验证入口类型，但不初始化插件；必需能力须以实际装配的上下文校验。
            val entry = Class.forName(descriptor.main, false, loader)
            require(entry.classLoader === loader && ApplicationPlugin::class.java.isAssignableFrom(entry)) {
                "入口必须是本 jar 的 ApplicationPlugin 实现"
            }
            val constructor = entry.getConstructor()
            val owned = Lease(descriptor, loader)
            lease = owned
            leases += owned
            // 先保留租约再逐项装配；任一适配器创建/读取失败都能回收已取得的资源。
            owned.assembleServices()
            val missing = descriptor.requiredHostCapabilities.filterNot(owned.context::supports)
            if (missing.isNotEmpty()) throw MissingApplicationCapabilities(missing)
            val plugin = constructor.newInstance() as ApplicationPlugin
            owned.markEnableStarted(plugin)
            callbackTiming.measure("application plugin ${descriptor.id} onEnable") { plugin.onEnable(owned.context) }
            owned.markEnableSucceeded()
            nativeServices?.enableSucceeded(descriptor)
            catalog.diagnostics.enabled(descriptor)
            logger.info("应用插件已启用：${descriptor.name} ${descriptor.version}，作者=${descriptor.author}，ID=${descriptor.id}")
        } catch (error: Throwable) {
            // 反射构造与静态初始化可能包装插件抛出的错误，先解包再判定 JVM 致命错误。
            val cause = pluginFailureCause(error)
            nativeServices?.enableFailed(descriptor)
            if (cause is MissingApplicationCapabilities) {
                catalog.diagnostics.record(descriptor, PluginState.FAILED, "CAPABILITY_MISSING", cause.message.orEmpty())
            } else {
                catalog.diagnostics.failed(descriptor, error)
            }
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
    override fun close() {
        check(closeLeases(deferNativeWork = false)) { "Application plugin cleanup not confirmed" }
    }

    /** Revoke all leases before native shutdown. False retains loaders with work still on the stack. */
    fun beginClose(): Boolean = closeLeases(deferNativeWork = true)

    @Synchronized
    private fun closeLeases(deferNativeWork: Boolean): Boolean {
        closeRequested = true
        val failures = ArrayList<Throwable>()
        for (index in leases.indices.reversed()) {
            val lease = leases[index]
            try {
                lease.close(deferNativeWork)
                if (lease.isFullyClosed) leases.removeAt(index)
            } catch (error: Throwable) {
                rethrowFatalPluginError(error)
                logger.log(Level.WARNING, "应用插件资源清理失败：${lease.descriptor.id}", error)
                failures += error
                if (lease.isFullyClosed) leases.removeAt(index)
            }
        }
        if (failures.isEmpty()) return leases.isEmpty()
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
        private val loader: URLClassLoader,
    ) {
        @Volatile
        private var active = true

        @Volatile
        private var fullyClosed = false

        /** 只有即将进入 onEnable 时才接管入口；预检失败不调用 onDisable。 */
        private var plugin: ApplicationPlugin? = null
        @Volatile
        private var enableSucceeded = false
        private var disableCalled = false
        private var services: ApplicationPluginServices? = null
        /** 工厂/getter 尚在栈上时，close 只能撤销租约，不能回收未返回的服务或关闭 loader。 */
        private var assemblyInFlight = false
        private val scope = PluginResourceScope()
        private var ioOwner: PluginIoRuntime.Owner? = null
        private var serviceRegistry: PluginServiceRegistry = PluginServiceRegistry.Unsupported
        private var pluginStorage: PluginStorage = PluginStorage.Unsupported
        private var pluginWeb: PluginWeb? = null
        private var serverView: ServerView? = null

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

        fun markEnableStarted(instance: ApplicationPlugin) {
            plugin = instance
        }

        fun markEnableSucceeded() {
            enableSucceeded = true
        }

        private fun attachNativeServices() {
            val native = nativeServices ?: return
            val owner = native.owner(true, { active })
            ioOwner = owner
            serviceRegistry = native.services(descriptor, owner) { active }
            // storage() 可登记 importer/撤销 IO owner；只在装配时调用，探测不能触发这些副作用。
            pluginStorage = native.storage(descriptor, owner)
        }

        fun assembleServices() {
            check(active && !fullyClosed && !assemblyInFlight) { "插件租约不可装配服务" }
            assemblyInFlight = true
            try {
                attachNativeServices()
                check(active) { "插件租约在服务装配期间已撤销" }
                val created = serviceFactory.create(descriptor, assets) { isActive }
                // 即使工厂重入 close 撤销了租约，也必须先接管正常返回的对象，保留清理失败的重试引用。
                services = created
                check(active) { "插件租约在服务装配期间已撤销" }
                // getter 也可能重入 close；仍在装配屏障内，每次返回后复查，不能继续下一 getter/初始化插件。
                pluginWeb = created.web
                check(active) { "插件租约在服务装配期间已撤销" }
                serverView = created.server
                check(active) { "插件租约在服务装配期间已撤销" }
            } finally {
                assemblyInFlight = false
            }
        }

        val context: ApplicationPluginContext = object : ApplicationPluginContext {
            override val io get() = ioOwner ?: PluginIo.Unsupported
            override val storage get() = pluginStorage
            override val scheduler get() = ioOwner?.scheduler ?: PluginScheduler.Unsupported
            override val tasks get() = ioOwner?.taskService ?: tserver.api.task.PluginTasks.Unsupported

            override fun supports(capability: HostCapability): Boolean {
                // onEnable 内租约已有效，不依赖 enableSucceeded；撤销后连清理重试期也不再宣称可用。
                if (!active) return false
                // 此 owner 的 active 回调仅读取本租约标记；查询也覆盖 native 单独撤销/关闭。
                val nativeActive = ioOwner?.activeSafely() == true
                // 仅报告借出的接口，不探测权限、监听/快照就绪、数据库内容或服务 provider。
                return when (capability) {
                    HostCapability.APPLICATION_CONTEXT, HostCapability.RESOURCES -> true
                    HostCapability.IO -> nativeActive
                    HostCapability.STORAGE -> nativeActive && pluginStorage !== PluginStorage.Unsupported
                    HostCapability.SCHEDULER -> nativeActive && scheduler !== PluginScheduler.Unsupported
                    HostCapability.TASKS -> nativeActive && tasks !== tserver.api.task.PluginTasks.Unsupported
                    HostCapability.SERVICES -> nativeActive && serviceRegistry !== PluginServiceRegistry.Unsupported
                    HostCapability.WEB -> pluginWeb != null && pluginWeb !== PluginWeb.Unsupported
                    HostCapability.SERVER -> serverView != null && serverView !== ServerView.Unsupported
                    HostCapability.ROOM_CONTEXT, HostCapability.ROOM_CAPABILITIES,
                    HostCapability.ROOM_VIEW, HostCapability.ROOM_AUTOMATION,
                    HostCapability.POLICIES, HostCapability.AUTOMATIC_END_PROTECTION,
                    HostCapability.COMMANDS, HostCapability.MESSAGES, HostCapability.EVENTS,
                    HostCapability.ANNOUNCEMENTS, HostCapability.GAMEPLAY, HostCapability.UNIT_OPERATIONS,
                    HostCapability.AUTOMATIC_END_INTENTS, HostCapability.CONNECTION_ADMISSION,
                    HostCapability.PRESENTATION -> false
                }
            }
            override val services: PluginServiceRegistry get() = serviceRegistry
            override val pluginId: String get() = descriptor.id
            override val dataDirectory: Path by lazy {
                directory.resolve(descriptor.id).also { Files.createDirectories(it) }
            }
            override val logger: Logger get() = Logger.getLogger("tserver.plugin.${descriptor.id}")
            override val web: PluginWeb get() = requireNotNull(pluginWeb) { "应用插件服务尚未创建" }
            override val server: ServerView get() = requireNotNull(serverView) { "应用插件服务尚未创建" }
            override val resources: PluginResources get() = leaseResources
        }

        @Synchronized
        fun close(deferNativeWork: Boolean = false) {
            if (fullyClosed) return
            // 先撤销租约，防止 onDisable、服务撤销与资源清理期间产生新登记。
            active = false
            catalog.diagnostics.closing(descriptor)
            nativeServices?.beginClose(descriptor)
            (serviceRegistry as? AutoCloseable)?.close()
            ioOwner?.close()
            // 不能在 create/getter 的重入调用栈内把 services == null 当成装配完成。
            // 留在 DRAINING 并保留租约；工厂正常返回后由启用回滚回收服务，失败仍可重试。
            if (assemblyInFlight) throw ApplicationPluginAssemblyDrainingException()
            val disabling = plugin
            if (disabling != null && !disableCalled) {
                disableCalled = true
                try {
                    callbackTiming.measure("application plugin ${descriptor.id} onDisable") { disabling.onDisable() }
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
                    pluginWeb = null
                    serverView = null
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
            if (ioOwner?.isDrained() == false) {
                if (!deferNativeWork) failure = combine(failure, tserver.runtime.io.PluginWorkDrainingException())
                if (failure != null) throw failure
                return
            }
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

private class ApplicationPluginAssemblyDrainingException : IllegalStateException(
    "应用插件服务仍在装配；租约已撤销，等待装配返回后清理",
)

private class MissingApplicationCapabilities(missing: List<HostCapability>) : IllegalStateException(
    "应用宿主缺少必需能力：${missing.joinToString { it.id }}",
)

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
