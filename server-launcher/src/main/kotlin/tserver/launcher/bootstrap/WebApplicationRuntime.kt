package tserver.launcher.bootstrap

import tserver.api.application.ApplicationSnapshot
import tserver.api.application.ServerView
import tserver.api.web.PluginWeb
import tserver.runtime.application.ApplicationBackend
import tserver.runtime.application.ApplicationOperationOwner
import tserver.runtime.application.ApplicationOperations
import tserver.runtime.plugin.ApplicationPluginHost
import tserver.runtime.plugin.ApplicationPluginServiceFactory
import tserver.runtime.plugin.ApplicationPluginServices
import tserver.runtime.plugin.PluginAssets
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginDescriptor
import tserver.web.registry.WebOwnerLease
import tserver.web.registry.WebResolution
import tserver.web.registry.WebRouteRegistry
import tserver.web.transport.PluginHttpServer
import tserver.web.transport.WebAsset
import tserver.web.transport.WebAssetResolver
import tserver.web.transport.WebRequestAccessFactory
import tserver.web.transport.WebServerConfig
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/** 传输适配的最小接口；测试可用假实现，生产实现包住 [PluginHttpServer]。 */
internal interface WebTransport : AutoCloseable {
    fun start(): InetSocketAddress

    val address: InetSocketAddress?
}

internal fun interface WebTransportFactory {
    fun create(
        registry: WebRouteRegistry,
        accessFactory: WebRequestAccessFactory,
        assets: WebAssetResolver,
        config: WebServerConfig,
    ): WebTransport
}

/** 首版固定使用 JDK HttpServer 适配；HTTP 引擎细节不进入本组装类。 */
internal object PluginHttpTransportFactory : WebTransportFactory {
    override fun create(
        registry: WebRouteRegistry,
        accessFactory: WebRequestAccessFactory,
        assets: WebAssetResolver,
        config: WebServerConfig,
    ): WebTransport = object : WebTransport {
        private val server = PluginHttpServer(registry, accessFactory, assets, config)

        override fun start(): InetSocketAddress = server.start()

        override val address: InetSocketAddress? get() = server.address

        override fun close() = server.close()
    }
}

/**
 * launcher 的 Web/应用层组装：路由注册表、应用操作队列与常驻插件宿主。
 *
 * 生命周期约定：
 * - 必须在 `RoomHost.open()` 之前 [start]，房间失败后管理面仍然可用；
 * - 应用插件随 [start] 启用，与 HTTP 开关无关；只有监听按配置条件化；
 * - [publish]/[drainOperations] 只能在创建本对象的编排线程调用（应用锁内）；
 * - [close] 先停监听，再撤插件租约与操作能力，最后清资源；单个组件失败继续回收其余，
 *   汇总抛出并保留未完成组件，下一次 [close] 只重试这些组件。
 */
internal class WebApplicationRuntime(
    private val configuration: WebConfiguration,
    backend: ApplicationBackend,
    private val pluginDirectory: Path?,
    catalog: PluginCatalog?,
    private val transportFactory: WebTransportFactory = PluginHttpTransportFactory,
    private val nativeServices: tserver.runtime.io.PluginNativeServices? = null,
) : AutoCloseable {
    private val logger = Logger.getLogger(WebApplicationRuntime::class.java.name)
    private val registry = WebRouteRegistry()
    private val operations = ApplicationOperations(
        backend = backend,
        maxPending = 64,
        maxRecords = 1024,
        retention = Duration.ofMinutes(10),
        executionTimeout = Duration.ofSeconds(30),
        clock = Clock.systemUTC(),
        nanoTime = System::nanoTime,
        pluginHealth = { catalog?.diagnostics?.snapshot().orEmpty() },
    )

    /** 按真实 [WebOwnerLease] 实例绑定，不按可复用的插件 ID 查找。 */
    private val leases = ConcurrentHashMap<WebOwnerLease, LeaseServices>()

    /** start 已尝试；即使清理失败也不允许再次启动。 */
    private val started = AtomicBoolean(false)

    /** 服务运行中；关闭开始即置 false，HTTP 授权复查据此失效。 */
    private val running = AtomicBoolean(false)

    /** 全部组件确认清理后才为 true，失败时保留以便重试。 */
    private val closed = AtomicBoolean(false)

    private val closeLock = Any()

    @Volatile
    private var pluginsClosed = false

    @Volatile
    private var operationsClosed = false

    @Volatile
    private var httpServer: WebTransport? = null

    @Volatile
    private var httpAddress: InetSocketAddress? = null

    private val plugins: ApplicationPluginHost? =
        if (pluginDirectory != null && catalog != null) {
            ApplicationPluginHost(pluginDirectory, catalog, ApplicationPluginServiceFactory(::createServices), nativeServices)
        } else {
            null
        }

    private val accessFactory = WebRequestAccessFactory { lease, principal, access, requestActive ->
        val binding = leases[lease] ?: throw IllegalStateException("Web 租约没有对应的应用操作能力")
        binding.owner.request(principal, access, requestActive) {
            // 监听已停或租约已撤销时，执行前的授权复查必须失败。
            running.get() && binding.lease.isActive && binding.owner.isActive
        }
    }

    private val assetResolver = WebAssetResolver { match, maxBytes -> readAsset(match, maxBytes) }

    /**
     * 启用常驻应用插件，并在配置开启时启动监听。
     *
     * 插件生命周期不依赖 HTTP 开关；Web 关闭时不构造传输配置（token 可能为空）。
     * 失败会回收已启动组件：清理异常作为 suppressed 附加到原始错误；
     * 若清理阶段出现 JVM 致命错误，则以致命错误为主异常继续传播。
     */
    fun start(): InetSocketAddress? = synchronized(closeLock) {
        check(!closed.get()) { "Web 运行组件已关闭" }
        check(!started.getAndSet(true)) { "Web 运行组件已经启动" }
        running.set(true)
        try {
            // 先启用常驻插件（登记路由），再开始监听，避免首个请求命中空注册表。
            plugins?.start()
            // 同一线程重入 close 或异常回调可能已关闭运行组件；不能再启动一个无人回收的监听。
            check(!closed.get()) { "Web 运行组件启动期间已关闭" }
            if (!configuration.enabled) return null
            val server = transportFactory.create(registry, accessFactory, assetResolver, configuration.serverConfig())
            httpServer = server
            val address = server.start()
            httpAddress = address
            return address
        } catch (error: Throwable) {
            running.set(false)
            val cleanup = closeComponents()
            if (cleanup == null) {
                closed.set(true)
            } else if (isFatal(cleanup) && !isFatal(error)) {
                // 清理阶段的 JVM 致命错误优先作为主异常，不能被普通异常吞进 suppressed。
                suppressBestEffort(cleanup, error)
                throw cleanup
            } else {
                suppressBestEffort(error, cleanup)
            }
            throw error
        }
    }

    /** 实际监听地址；未启用或已关闭时为 null。 */
    fun address(): InetSocketAddress? = httpAddress

    fun isRunning(): Boolean = running.get() && !closed.get()

    /** 当前仍处于启用状态的应用插件 ID，仅用于诊断与测试。 */
    fun enabledApplicationPluginIds(): Set<String> = plugins?.enabledPluginIds() ?: emptySet()

    /** 编排线程从后端采样并原子发布应用快照。 */
    fun publish(): ApplicationSnapshot = operations.publish()

    /** 编排线程执行应用操作队列；返回本次真正开始执行的数量。 */
    fun drainOperations(maxStarts: Int = 8): Int = operations.drain(maxStarts)

    /** 已发布快照，只用于宿主诊断；插件取得的是各自租约受限的 [ServerView]。 */
    val publishedView: ServerView get() = operations

    /**
     * 停止服务并回收全部组件。可重试：失败项保留到下一次调用，
     * 每次只对未确认完成的组件再次尝试；全部成功后才标记关闭完成。
     */
    override fun close() = close(deferNativeWork = false)

    /** Stop accepting requests and revoke plugin leases while their native work may still be running. */
    fun beginClose() = close(deferNativeWork = true)

    private fun close(deferNativeWork: Boolean) {
        synchronized(closeLock) {
            if (closed.get()) return
            running.set(false)
            val failure = closeComponents(deferNativeWork)
            if (failure != null) throw failure
            if (plugins == null || pluginsClosed) closed.set(true)
        }
    }

    /**
     * 逐项回收：监听 → 插件租约/操作 → 残余租约 → 操作中心。
     * 任何一项失败只记录并继续，最后汇总返回首个异常（其余作为 suppressed）；
     * 未确认完成的组件保留到下一次 [close] 重试。
     */
    private fun closeComponents(deferNativeWork: Boolean = false): Throwable? {
        val failures = ArrayList<Throwable>()
        httpServer?.let { server ->
            try {
                server.close()
                httpServer = null
                httpAddress = null
            } catch (error: Throwable) {
                failures += error
                logger.log(Level.WARNING, "Web 监听关闭失败", error)
            }
        }

        val host = plugins
        if (!pluginsClosed && host != null) {
            try {
                // 插件宿主内部先撤路由与操作租约，再清资源与类加载器。
                if (deferNativeWork) pluginsClosed = host.beginClose()
                else {
                    host.close()
                    pluginsClosed = true
                }
            } catch (error: Throwable) {
                failures += error
                logger.log(Level.WARNING, "应用插件宿主关闭失败，保留失败项供重试", error)
            }
        }

        // 兜底：插件宿主未启动或清理失败时，仍撤销所有已登记租约。
        leases.keys.toList().forEach { lease ->
            val binding = leases[lease] ?: return@forEach
            try {
                binding.close()
            } catch (error: Throwable) {
                failures += error
                logger.log(Level.WARNING, "Web 租约清理失败：${lease.pluginId}", error)
            }
        }

        if (!operationsClosed) {
            try {
                operations.close()
                operationsClosed = true
            } catch (error: Throwable) {
                failures += error
                logger.log(Level.WARNING, "应用操作中心关闭失败", error)
            }
        }
        return combine(failures)
    }

    /**
     * 为一个应用插件启用周期组装服务。
     *
     * 有效能力 = 插件描述声明的请求 ∩ 宿主显式授予；两者都不做通配扩展。
     */
    private fun createServices(
        descriptor: PluginDescriptor,
        assets: PluginAssets,
        active: () -> Boolean,
    ): ApplicationPluginServices {
        val lease = registry.owner(descriptor.id, descriptor.webPath)
        val granted = descriptor.serverAccess intersect configuration.grantsFor(descriptor.id)
        val owner: ApplicationOperationOwner = try {
            operations.owner(descriptor.id, granted) { active() && lease.isActive }
        } catch (error: Throwable) {
            lease.close()
            throw error
        }
        val services = LeaseServices(lease, assets, owner)
        leases[lease] = services
        return services
    }

    /** 一次启用租约对应的 Web 路由、操作能力与 jar 资源。 */
    private inner class LeaseServices(
        val lease: WebOwnerLease,
        val assets: PluginAssets,
        val owner: ApplicationOperationOwner,
    ) : ApplicationPluginServices {
        override val web: PluginWeb get() = lease

        override val server: ServerView get() = owner.server

        /** 可重入：先撤路由，再撤操作能力；两者都成功后才从映射移除。 */
        override fun close() {
            val failures = ArrayList<Throwable>(2)
            try {
                lease.close()
            } catch (error: Throwable) {
                failures += error
            }
            try {
                owner.close()
            } catch (error: Throwable) {
                failures += error
            }
            val failure = combine(failures)
            if (failure == null) leases.remove(lease) else throw failure
        }
    }

    /**
     * 只读取当前真实租约的 jar 条目：租约必须仍活跃，内容类型必须在白名单内，
     * 读取前后都复查租约，避免停用后继续把旧资源发给请求。
     */
    private fun readAsset(match: WebResolution.AssetMatch, maxBytes: Int): WebAsset? {
        if (maxBytes <= 0 || !running.get() || closed.get()) return null
        if (!match.isActive()) return null
        val binding = leases[match.lease] ?: return null
        if (!binding.lease.isActive || !binding.owner.isActive) return null
        val contentType = contentTypeOf(match.resourceName) ?: return null
        val bytes = binding.assets.read(match.resourceName, maxBytes) ?: return null
        if (bytes.size > maxBytes) return null
        if (!match.isActive() || !binding.lease.isActive || !running.get()) return null
        return WebAsset(bytes, contentType)
    }

    private companion object {
        /** 首版只服务明确列出的静态类型；其他扩展名一律不返回内容。 */
        val CONTENT_TYPES: Map<String, String> = mapOf(
            "html" to "text/html; charset=utf-8",
            "htm" to "text/html; charset=utf-8",
            "css" to "text/css; charset=utf-8",
            "js" to "text/javascript; charset=utf-8",
            "mjs" to "text/javascript; charset=utf-8",
            "json" to "application/json; charset=utf-8",
            "svg" to "image/svg+xml",
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "gif" to "image/gif",
            "webp" to "image/webp",
            "ico" to "image/x-icon",
            "woff" to "font/woff",
            "woff2" to "font/woff2",
            "ttf" to "font/ttf",
            "txt" to "text/plain; charset=utf-8",
        )

        fun contentTypeOf(resourceName: String): String? {
            val extension = resourceName.substringAfterLast('.', "").lowercase()
            if (extension.isEmpty()) return null
            return CONTENT_TYPES[extension]
        }

        /**
         * 聚合清理失败：JVM 致命错误优先作为主异常，其余作为 suppressed。
         * 普通异常在前、致命错误在后时也不能把致命错误藏进 suppressed，
         * 否则调用方的 `catch (Exception)` 会把它吞掉。
         */
        fun combine(failures: List<Throwable>): Throwable? {
            if (failures.isEmpty()) return null
            val primary = failures.firstOrNull(::isFatal) ?: failures.first()
            failures.forEach { suppressBestEffort(primary, it) }
            return primary
        }

        /** 与 runtime 的插件错误隔离规则一致：VM 错误与线程终止必须继续传播。 */
        @Suppress("DEPRECATION")
        fun isFatal(error: Throwable): Boolean = error is VirtualMachineError || error is ThreadDeath

        /** 附加失败信息；致命场景下抑制记录本身失败，不能因此掩盖主异常。 */
        fun suppressBestEffort(primary: Throwable, other: Throwable?) {
            if (other == null || other === primary) return
            try {
                primary.addSuppressed(other)
            } catch (_: Throwable) {
                // 例如内存不足时 addSuppressed 可能再次失败；保留主异常即可。
            }
        }
    }
}
