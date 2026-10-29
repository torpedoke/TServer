package tserver.web.registry

import tserver.api.Registration
import tserver.api.web.PluginWeb
import tserver.api.web.WebAccess
import tserver.api.web.WebHandler
import tserver.api.web.WebMethod
import tserver.api.web.WebRoute
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** 相同方法下模式相同的重复登记；不按加载先后覆盖。 */
class WebRouteConflictException(message: String) : IllegalArgumentException(message)

/** 单个插件租约的登记数量超过宿主上限。 */
class WebRegistrationQuotaException(message: String) : IllegalStateException(message)

/**
 * 路由解析结果。只描述匹配，不执行插件处理器，也不做认证或正文编解码。
 */
sealed interface WebResolution {
    /** 路径合法但没有匹配：核心路径、未知插件、未知方法或未挂载前缀。 */
    data object NotFound : WebResolution

    /** 路径不符合规范化规则；传输层应映射为 400。 */
    data class InvalidPath(val reason: WebPathError) : WebResolution

    class RouteMatch internal constructor(
        val lease: WebOwnerLease,
        val method: WebMethod,
        /** 登记时的插件路径模式，例如 `/rooms/{id}`。 */
        val pattern: String,
        /** 请求规范化后的完整路径。 */
        val canonicalPath: String,
        val access: WebAccess,
        val handler: WebHandler,
        pathParameters: Map<String, String>,
        private val state: RegistrationState,
    ) : WebResolution {
        val pathParameters: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(pathParameters))

        val pluginId: String get() = lease.pluginId

        /** 供传输层在开始执行、写出响应前复查；旧租约的匹配会变为 false。 */
        fun isActive(): Boolean = state.isActive && lease.isActive

        override fun toString(): String = "RouteMatch(${method.name} $canonicalPath -> $pattern, plugin=$pluginId)"
    }

    /** 静态资源挂载元数据；实际 jar 读取由后续传输/资源实现完成。 */
    class AssetMatch internal constructor(
        val lease: WebOwnerLease,
        /** UI 前缀内的挂载路径，例如 `/` 或 `/panel`。 */
        val mountPath: String,
        /** jar 内资源根，规范化后不带尾斜杠。 */
        val resourceRoot: String,
        val access: WebAccess,
        /** 挂载点之后的相对路径；挂载点本身为空串。 */
        val relativePath: String,
        val canonicalPath: String,
        private val state: RegistrationState,
    ) : WebResolution {
        val pluginId: String get() = lease.pluginId

        /** 未来资源读取使用的候选 jar 资源名（不含前导斜杠），尚未解析或读取。 */
        val resourceName: String
            get() = if (relativePath.isEmpty()) resourceRoot else "$resourceRoot/$relativePath"

        fun isActive(): Boolean = state.isActive && lease.isActive

        override fun toString(): String =
            "AssetMatch($canonicalPath -> $resourceRoot, mount=$mountPath, plugin=$pluginId)"
    }
}

/**
 * 传输无关的路由注册表。
 *
 * - 每个插件 ID 同一时刻最多一个活动租约；租约关闭后可以重新启用，旧登记不会影响新登记。
 * - 插件可用单段短路径声明入口：API 为 `/<web-path>/api/v1`，资源为 `/<web-path>`。
 * - 旧路径 `/plugins/<id>/api/v1` 与 `/plugins/<id>/ui` 保留为兼容别名。
 * - [resolve] 只读已发布的不可变版本，不加锁、不执行插件代码，可在网络线程并发调用。
 * - 登记路径与解析预算有界：路径长度、段数、每租约路由数与资源挂载数都有上限。
 */
class WebRouteRegistry(
    private val maxRoutesPerOwner: Int = 128,
    private val maxAssetMountsPerOwner: Int = 16,
) {
    init {
        require(maxRoutesPerOwner in 1..4096) { "maxRoutesPerOwner 必须在 1..4096" }
        require(maxAssetMountsPerOwner in 1..1024) { "maxAssetMountsPerOwner 必须在 1..1024" }
    }

    private val ownersById = ConcurrentHashMap<String, OwnerTable>()
    private val ownersByWebPath = ConcurrentHashMap<String, OwnerTable>()
    private val sequence = AtomicLong()

    /**
     * 为一个插件启用周期创建租约。
     *
     * 同一插件 ID 或 Web 短路径已有活动租约时拒绝。插件未声明 `web-path` 时使用插件 ID。
     */
    fun owner(pluginId: String, webPath: String = pluginId): WebOwnerLease {
        val id = validatePluginId(pluginId)
        val path = validateWebPath(webPath)
        while (true) {
            val table = OwnerTable(id, path, maxRoutesPerOwner, maxAssetMountsPerOwner)
            val existingById = ownersById.putIfAbsent(id, table)
            if (existingById != null) {
                if (!existingById.isClosed) throw IllegalStateException("插件 $id 已有活动的 Web 租约")
                // 已关闭但尚未从表中移除的旧租约：按身份移除后重试。
                ownersById.remove(id, existingById)
                continue
            }

            val existingByPath = ownersByWebPath.putIfAbsent(path, table)
            if (existingByPath == null) return WebOwnerLease(table, this)

            // 路径已被其他插件占用；先撤销本次只写入 ID 表的候选，避免留下半注册状态。
            ownersById.remove(id, table)
            if (!existingByPath.isClosed) {
                throw WebRouteConflictException("Web 路径 /$path 已被插件 ${existingByPath.pluginId} 使用")
            }
            ownersByWebPath.remove(path, existingByPath)
        }
    }

    fun resolve(method: WebMethod, encodedPath: String): WebResolution {
        val normalized = try {
            WebPathRules.normalize(encodedPath)
        } catch (error: WebPathException) {
            return WebResolution.InvalidPath(error.reason)
        }
        val segments = normalized.segments
        if (segments.isEmpty()) return WebResolution.NotFound

        if (segments[0] == PLUGINS) {
            if (segments.size < 2) return WebResolution.NotFound
            val table = ownersById[segments[1]] ?: return WebResolution.NotFound
            if (table.isClosed) return WebResolution.NotFound
            if (segments.size >= 4 && segments[2] == API && segments[3] == API_VERSION) {
                return matchRoute(
                    table,
                    method,
                    segments.subList(4, segments.size),
                    normalized.canonicalPath,
                )
            }
            if (segments.size >= 3 && segments[2] == UI) {
                return matchAsset(
                    table,
                    segments.subList(3, segments.size),
                    normalized.canonicalPath,
                )
            }
            return WebResolution.NotFound
        }

        val table = ownersByWebPath[segments[0]] ?: return WebResolution.NotFound
        if (table.isClosed) return WebResolution.NotFound
        if (segments.size >= 3 && segments[1] == API && segments[2] == API_VERSION) {
            return matchRoute(
                table,
                method,
                segments.subList(3, segments.size),
                normalized.canonicalPath,
            )
        }
        return matchAsset(table, segments.subList(1, segments.size), normalized.canonicalPath)
    }

    private fun matchRoute(
        table: OwnerTable,
        method: WebMethod,
        routeSegments: List<String>,
        canonicalPath: String,
    ): WebResolution {
        val tree = table.snapshot.routes[method] ?: return WebResolution.NotFound
        val matched = tree.match(routeSegments) ?: return WebResolution.NotFound
        val entry = matched.entry
        if (!entry.state.isActive) return WebResolution.NotFound
        return WebResolution.RouteMatch(
            lease = entry.lease,
            method = method,
            pattern = entry.pattern.canonicalPath,
            canonicalPath = canonicalPath,
            access = entry.access,
            handler = entry.handler,
            pathParameters = matched.pathParameters,
            state = entry.state,
        )
    }

    private fun matchAsset(
        table: OwnerTable,
        rest: List<String>,
        canonicalPath: String,
    ): WebResolution {
        val mount = table.snapshot.assets
            .filter { it.state.isActive && startsWith(it.mountSegments, rest) }
            .maxByOrNull { it.mountSegments.size }
            ?: return WebResolution.NotFound
        val relative = rest.subList(mount.mountSegments.size, rest.size)
        return WebResolution.AssetMatch(
            lease = mount.lease,
            mountPath = mount.mountPath,
            resourceRoot = mount.resourceRoot,
            access = mount.access,
            relativePath = relative.joinToString("/"),
            canonicalPath = canonicalPath,
            state = mount.state,
        )
    }

    /** 当前活动租约的插件 ID 快照，仅用于诊断和测试。 */
    fun activePluginIds(): Set<String> = Collections.unmodifiableSet(LinkedHashSet(ownersById.keys))

    /** 当前活动短路径快照，仅用于诊断和测试。 */
    fun activeWebPaths(): Set<String> = Collections.unmodifiableSet(LinkedHashSet(ownersByWebPath.keys))

    internal fun release(table: OwnerTable) {
        ownersById.remove(table.pluginId, table)
        ownersByWebPath.remove(table.webPath, table)
    }

    internal fun nextRegistrationId(): Long = sequence.incrementAndGet()

    companion object {
        /** 兼容别名 `/plugins/<id>/api/v1` 的段数；登记时按较长前缀计入预算。 */
        const val API_PREFIX_DEPTH = 4

        /** 兼容别名 `/plugins/<id>/ui` 的段数；登记时按较长前缀计入预算。 */
        const val UI_PREFIX_DEPTH = 3

        private const val PLUGINS = "plugins"
        private const val API = "api"
        private const val API_VERSION = "v1"
        private const val UI = "ui"

        private val PLUGIN_ID = Regex("[a-z][a-z0-9_-]{0,63}")

        /** 插件 ID 必须与 PluginHost 的目录规则一致：单个安全路径段，不能带编码、分隔符或点段。 */
        fun validatePluginId(pluginId: String): String {
            require(pluginId.isNotEmpty()) { "插件 ID 不能为空" }
            require(PLUGIN_ID.matches(pluginId)) { "插件 ID 非法: $pluginId" }
            return pluginId
        }

        /** Web 短路径与插件 ID 使用同一安全段规则，并保留旧路由前缀。 */
        fun validateWebPath(webPath: String): String {
            require(webPath.isNotEmpty()) { "插件 Web 路径不能为空" }
            require(PLUGIN_ID.matches(webPath)) { "插件 Web 路径非法: $webPath" }
            require(webPath != PLUGINS) { "插件 Web 路径不能使用保留段: $webPath" }
            return webPath
        }

        private fun startsWith(prefix: List<String>, value: List<String>): Boolean {
            if (prefix.size > value.size) return false
            for (index in prefix.indices) {
                if (prefix[index] != value[index]) return false
            }
            return true
        }
    }
}

/**
 * 一个插件启用租约的 Web 注册器。关闭即撤销全部登记；关闭后拒绝新的登记。
 * 租约本身不是监听器，也不执行任何处理器。
 */
class WebOwnerLease internal constructor(
    internal val table: OwnerTable,
    private val registry: WebRouteRegistry,
) : PluginWeb, AutoCloseable {
    val pluginId: String get() = table.pluginId

    val webPath: String get() = table.webPath

    val apiPrefix: String get() = table.apiPrefix

    /** 资源前缀；保留旧名称供现有宿主诊断代码使用。 */
    val uiPrefix: String get() = table.uiPrefix

    val isActive: Boolean get() = !table.isClosed

    override fun register(route: WebRoute, handler: WebHandler): Registration {
        check(isActive) { "Web 租约已关闭，不能继续登记路由" }
        // 校验在表锁之外完成，用户提供的数据不会在锁下被处理。
        val pattern = RoutePathRules.parse(route.path)
        requireFullPathBudget(pattern.segments.size, WebRouteRegistry.API_PREFIX_DEPTH)
        val entry = RouteEntry(
            id = registry.nextRegistrationId(),
            method = route.method,
            pattern = pattern,
            access = route.access,
            handler = handler,
            lease = this,
            state = RegistrationState(),
        )
        table.addRoute(entry)
        return Registration { closeRoute(entry) }
    }

    override fun assets(path: String, resourceRoot: String, access: WebAccess): Registration {
        check(isActive) { "Web 租约已关闭，不能继续登记资源" }
        val mount = AssetPathRules.parseMountPath(path)
        requireFullPathBudget(mount.segments.size, WebRouteRegistry.UI_PREFIX_DEPTH)
        val root = AssetPathRules.normalizeResourceRoot(resourceRoot)
        val entry = AssetEntry(
            id = registry.nextRegistrationId(),
            mountSegments = mount.segments.map { (it as RouteSegment.Literal).value },
            mountPath = mount.canonicalPath,
            resourceRoot = root,
            access = access,
            lease = this,
            state = RegistrationState(),
        )
        table.addAsset(entry)
        return Registration { closeAsset(entry) }
    }

    override fun close() {
        table.shutdown()
        registry.release(table)
    }

    private fun closeRoute(entry: RouteEntry) {
        if (!entry.state.deactivate()) return
        table.removeRoute(entry)
    }

    private fun closeAsset(entry: AssetEntry) {
        if (!entry.state.deactivate()) return
        table.removeAsset(entry)
    }

    override fun toString(): String = "WebOwnerLease($pluginId, active=$isActive)"
}

/**
 * 声明段数加上宿主前缀段数不能超过请求路径预算，否则该路由永远无法被 [WebRouteRegistry.resolve] 命中。
 */
private fun requireFullPathBudget(declaredSegments: Int, prefixDepth: Int) {
    if (declaredSegments + prefixDepth > WebPathRules.MAX_SEGMENTS) {
        throw WebPathException(
            WebPathError.TOO_MANY_SEGMENTS,
            "完整路径超过 ${WebPathRules.MAX_SEGMENTS} 段预算：前缀 $prefixDepth 段 + 声明 $declaredSegments 段",
        )
    }
}

internal class AssetEntry(
    val id: Long,
    val mountSegments: List<String>,
    val mountPath: String,
    val resourceRoot: String,
    val access: WebAccess,
    val lease: WebOwnerLease,
    val state: RegistrationState,
)

/** 一个租约已发布的不可变版本：树和挂载表发布后不再修改。 */
internal class OwnerRoutes(
    val routes: Map<WebMethod, RouteTree>,
    val assets: List<AssetEntry>,
) {
    companion object {
        val EMPTY = OwnerRoutes(emptyMap(), emptyList())
    }
}

/**
 * 单个插件租约的登记表。写入串行化，读取只看已发布版本。
 */
internal class OwnerTable(
    val pluginId: String,
    val webPath: String,
    private val maxRoutes: Int,
    private val maxAssetMounts: Int,
) {
    val apiPrefix: String = "/$webPath/api/v1"
    val uiPrefix: String = "/$webPath"

    private val lock = ReentrantLock()
    private val closed = AtomicBoolean(false)
    private val routes = LinkedHashMap<WebMethod, MutableList<RouteEntry>>()

    @Volatile
    private var published: OwnerRoutes = OwnerRoutes.EMPTY

    val isClosed: Boolean get() = closed.get()

    val snapshot: OwnerRoutes get() = published

    fun addRoute(entry: RouteEntry) = lock.withLock {
        check(!closed.get()) { "Web 租约已关闭，不能继续登记路由" }
        val existing = routes[entry.method].orEmpty()
        // 配额按租约内所有方法的路由总数计算，不能按方法分别计算后被多方法绕过。
        val total = routes.values.sumOf { it.size }
        if (total >= maxRoutes) {
            throw WebRegistrationQuotaException("插件 $pluginId 的路由总数超过上限 $maxRoutes")
        }
        val tree = RouteTree()
        existing.forEach { tree.add(it.pattern, it) }
        tree.add(entry.pattern, entry)
        routes.getOrPut(entry.method) { ArrayList() }.add(entry)
        publishRoutes(entry.method, tree)
    }

    fun removeRoute(entry: RouteEntry) = lock.withLock {
        val existing = routes[entry.method] ?: return@withLock
        if (existing.none { it === entry }) return@withLock
        existing.removeAll { it === entry }
        val tree = RouteTree()
        existing.forEach { tree.add(it.pattern, it) }
        if (existing.isEmpty()) routes.remove(entry.method)
        publishRoutes(entry.method, tree)
    }

    fun addAsset(entry: AssetEntry) = lock.withLock {
        check(!closed.get()) { "Web 租约已关闭，不能继续登记资源" }
        val current = published
        if (current.assets.size >= maxAssetMounts) {
            throw WebRegistrationQuotaException("插件 $pluginId 的资源挂载数量超过上限 $maxAssetMounts")
        }
        if (current.assets.any { it.mountSegments == entry.mountSegments }) {
            throw WebRouteConflictException("资源挂载冲突: ${entry.mountPath}")
        }
        val assets = ArrayList(current.assets)
        assets += entry
        published = OwnerRoutes(current.routes, Collections.unmodifiableList(assets))
    }

    fun removeAsset(entry: AssetEntry) = lock.withLock {
        val current = published
        if (current.assets.none { it === entry }) return@withLock
        published = OwnerRoutes(
            current.routes,
            Collections.unmodifiableList(current.assets.filter { it !== entry }),
        )
    }

    fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        lock.withLock {
            routes.values.forEach { list -> list.forEach { it.state.deactivate() } }
            routes.clear()
            val assets = published.assets
            assets.forEach { it.state.deactivate() }
            published = OwnerRoutes.EMPTY
        }
    }

    private fun publishRoutes(method: WebMethod, tree: RouteTree) {
        val current = published
        val map = LinkedHashMap(current.routes)
        if (tree.isEmpty) map.remove(method) else map[method] = tree
        published = OwnerRoutes(Collections.unmodifiableMap(map), current.assets)
    }
}
