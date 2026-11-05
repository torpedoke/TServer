package tserver.runtime.plugin

import tserver.runtime.message.MessageGrants
import tserver.runtime.message.PluginMessageAccess
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.Properties
import java.util.jar.JarFile
import java.util.logging.Level
import java.util.logging.Logger

/** 宿主对 raw storage importer 的显式授权；默认扫描不授予任何 importer。 */
data class StorageImportGrant(
    val owner: String,
    val lifecycle: PluginLifecycle,
) {
    init {
        require(owner.matches(Regex("[a-z][a-z0-9_-]{0,63}")))
    }
}

/**
 * 一次插件目录扫描的不可变结果，由房间宿主与应用宿主共享，避免同一目录被扫描出两套结论。
 *
 * - 每个 jar 的 `lifecycle` 缺省为 `room`，新增 `application`；其他值拒绝整个插件；
 * - `api-version` 必须落在公共 PluginApiLevel 的支持区间，旧等级在加载入口前拒绝；
 * - 全目录按 ID 去重：同一 ID 出现在多个 jar（包括 room/application 交叉）时全部拒绝，
 *   不允许同一插件分别进入两个宿主；
 * - `web-path` 可选，缺省为插件 ID；显式值必须是单个安全路径段且全目录唯一；
 * - `server-access` 只记录插件请求的宿主能力（`server.read`、`room.manage`），未知项拒绝；
 *   该声明只表达需求，不构成授权；
 * - 禁用集合在扫描阶段过滤，被禁用的插件不会出现在任何生命周期视图中。
 *
 * 本类只描述发现结果，不加载入口、不创建类加载器，也不读取 jar 内其他资源。
 */
class PluginCatalog private constructor(descriptors: List<PluginDescriptor>, val diagnostics: PluginDiagnostics) {
    /** 按 jar 文件名排序的不可变描述列表。 */
    val descriptors: List<PluginDescriptor> = Collections.unmodifiableList(ArrayList(descriptors))

    /** 指定生命周期的不可变子集，保持扫描顺序。 */
    fun forLifecycle(lifecycle: PluginLifecycle): List<PluginDescriptor> =
        Collections.unmodifiableList(descriptors.filter { it.lifecycle == lifecycle })

    companion object {
        /** Empty discovery snapshot without filesystem side effects. */
        fun empty(): PluginCatalog = PluginCatalog(emptyList(), PluginDiagnostics())

        private val logger = Logger.getLogger(PluginCatalog::class.java.name)

        /**
         * 扫描目录中所有 `*.jar`。单个 jar 的元数据无效只跳过该插件；重复 ID 会拒绝所有同 ID 插件。
         * 目录不存在时创建空目录，返回空目录视图。
         *
         * [storageImports] 只能由宿主配置提供。grant 会让 importer 获得 owner 的完整
         * [tserver.api.storage.PluginStorage]，不能用于代替业务服务的细粒度授权。
         */
        fun scan(
            directory: Path,
            disabled: Set<String> = emptySet(),
            storageImports: Map<String, StorageImportGrant> = emptyMap(),
            enabledMods: Set<String> = emptySet(),
        ): PluginCatalog {
            val diagnostics = PluginDiagnostics()
            Files.createDirectories(directory)
            val files = Files.list(directory).use { stream ->
                stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }
                    .sorted()
                    .toList()
            }
            val parsed = files.mapNotNull { file ->
                try {
                    PluginDescriptorReader.read(file, storageImports).also {
                        diagnostics.record(it, tserver.api.application.PluginState.DISCOVERED, "DISCOVERED", "等待启用")
                    }
                } catch (error: Exception) {
                    logger.log(Level.WARNING, "插件描述无效：${file.fileName}", error)
                    diagnostics.record(file, null, null, tserver.api.application.PluginState.FAILED,
                        if (error is PluginApiMismatch) "API_MISMATCH" else "INVALID_DESCRIPTOR",
                        if (error is PluginApiMismatch) error.message.orEmpty()
                        else "描述文件、API 版本或打包内容无效；详见服务端日志")
                    null
                }
            }
            val duplicates = parsed.groupBy { it.id }.filterValues { it.size > 1 }.keys
            duplicates.sorted().forEach { id -> logger.warning("插件 ID 重复，拒绝加载：$id") }
            val webPathCandidates = parsed.filter {
                it.id !in duplicates && it.id !in disabled && enabledMods.containsAll(it.requiredMods)
            }
            val duplicateWebPaths = webPathCandidates
                .groupBy { it.webPath }
                .filterValues { it.size > 1 }
                .keys
            duplicateWebPaths.sorted().forEach { path ->
                logger.warning("插件 Web 路径重复，拒绝加载：/$path")
            }
            val accepted = ArrayList<PluginDescriptor>(parsed.size)
            for (descriptor in parsed) {
                when {
                    descriptor.id in duplicates -> diagnostics.record(descriptor,
                        tserver.api.application.PluginState.FAILED, "DUPLICATE_ID", "目录中存在重复插件 ID")
                    descriptor.id in disabled -> {
                        logger.info("插件已禁用：${descriptor.id}")
                        diagnostics.record(descriptor, tserver.api.application.PluginState.DISABLED, "DISABLED", "已由配置禁用")
                    }
                    !enabledMods.containsAll(descriptor.requiredMods) -> {
                        val missing = descriptor.requiredMods - enabledMods
                        logger.info("插件因依赖的 Mod 未启用而停用：${descriptor.id}，缺少 ${missing.sorted().joinToString(",")}")
                        diagnostics.record(
                            descriptor,
                            tserver.api.application.PluginState.DISABLED,
                            "REQUIRES_MODS",
                            "依赖的 Mod 未在 mods.enabled 中启用：" + missing.sorted().joinToString(","),
                        )
                    }
                    descriptor.webPath in duplicateWebPaths -> diagnostics.record(
                        descriptor,
                        tserver.api.application.PluginState.FAILED,
                        "DUPLICATE_WEB_PATH",
                        "目录中存在重复插件 Web 路径 /${descriptor.webPath}",
                    )
                    else -> accepted += descriptor
                }
            }
            val storageOwners = accepted
                .filter { it.storageNamespace != null }
                .associateBy { it.id }
            val loadable = accepted.filter { descriptor ->
                val ownerId = descriptor.storageImport ?: return@filter true
                val owner = storageOwners[ownerId]
                if (owner == null || owner.lifecycle != PluginLifecycle.APPLICATION) {
                    diagnostics.record(
                        descriptor,
                        tserver.api.application.PluginState.FAILED,
                        "STORAGE_OWNER_UNAVAILABLE",
                        "共享存储 owner 未发现、已禁用、非应用级或未声明存储命名空间",
                    )
                    false
                } else true
            }
            return PluginCatalog(loadable, diagnostics)
        }
    }
}

/**
 * 解析 `tserver-plugin.properties`。房间插件与应用程序入口共用同一套校验，
 * 只有入口类型由各宿主在加载时按 lifecycle 检查。
 */
internal object PluginDescriptorReader {
    private const val MAX_DESCRIPTOR_BYTES = 65536
    private val ID_PATTERN = Regex("[a-z][a-z0-9_-]{0,63}")
    private val MAIN_PATTERN = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
    private const val LEGACY_WEB_PATH = "plugins"

    /** 插件不能打包宿主 API、实现或官方游戏类，避免绕过父加载器隔离。 */
    private val FORBIDDEN_PACKAGES = listOf(
        "tserver/api/",
        "tserver/room/",
        "tserver/runtime/",
        "tserver/web/",
        "tserver/game/",
        "tserver/headless/",
        "tserver/launcher/",
        "com/corrodinggames/",
    )

    /** 只允许宿主明确支持的请求权限；未知项拒绝整个插件，不做静默降级。 */
    private val KNOWN_SERVER_ACCESS = setOf("server.read", "room.manage")

    fun read(
        file: Path,
        storageImports: Map<String, StorageImportGrant>,
    ): PluginDescriptor = JarFile(file.toFile()).use { jar ->
        val entry = jar.getJarEntry("tserver-plugin.properties") ?: error("缺少 tserver-plugin.properties")
        require(entry.size in 0..MAX_DESCRIPTOR_BYTES) { "插件描述过大" }
        val properties = Properties().apply { jar.getInputStream(entry).reader(Charsets.UTF_8).use(::load) }
        fun value(key: String) = requireNotNull(properties.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }) {
            "缺少 $key"
        }
        val api = value("api-version").toIntOrNull()
        if (api == null || api !in tserver.api.PluginApiLevel.MINIMUM..tserver.api.PluginApiLevel.CURRENT) {
            throw PluginApiMismatch(api)
        }
        val id = value("id")
        require(id.matches(ID_PATTERN)) { "插件 ID 无效" }
        require(id != "core") { "插件 ID 不能使用保留命名空间：core" }
        val configuredWebPath = properties.getProperty("web-path")
        val webPath = configuredWebPath?.trim() ?: id
        require(webPath.isNotEmpty()) { "插件 Web 路径不能为空" }
        require(webPath.matches(ID_PATTERN)) { "插件 Web 路径无效" }
        require(webPath != LEGACY_WEB_PATH) { "插件 Web 路径不能使用保留段：$webPath" }
        val main = value("main")
        require(main.matches(MAIN_PATTERN)) { "入口类名无效" }
        // 缺失表示没有发送范围；未知项直接拒绝整个插件，不做静默降级。
        val messageAccess: MessageGrants = try {
            PluginMessageAccess.parse(properties.getProperty("message-access"))
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("message-access 无效：${error.message}")
        }
        val lifecycle = when (val raw = properties.getProperty("lifecycle")?.trim()) {
            null -> PluginLifecycle.ROOM
            "room" -> PluginLifecycle.ROOM
            "application" -> PluginLifecycle.APPLICATION
            else -> throw IllegalArgumentException("未知的 lifecycle：$raw")
        }
        val requiredHost = parseHostCapabilities(properties.getProperty("host-capabilities.required"))
        val roomOnly = setOf(
            tserver.api.HostCapability.ROOM_CONTEXT,
            tserver.api.HostCapability.ROOM_CAPABILITIES,
            tserver.api.HostCapability.AUTOMATIC_END_PROTECTION,
            tserver.api.HostCapability.GAMEPLAY,
            tserver.api.HostCapability.UNIT_OPERATIONS,
            tserver.api.HostCapability.ANNOUNCEMENTS,
            tserver.api.HostCapability.PRESENTATION,
            tserver.api.HostCapability.EVENTS,
            tserver.api.HostCapability.MESSAGES,
            tserver.api.HostCapability.COMMANDS,
            tserver.api.HostCapability.ROOM_VIEW,
            tserver.api.HostCapability.ROOM_AUTOMATION,
            tserver.api.HostCapability.POLICIES,
        )
        require(lifecycle != PluginLifecycle.APPLICATION || requiredHost.intersect(roomOnly).isEmpty()) {
            "应用级插件不能声明房间专属宿主能力"
        }
        val serverAccess = parseServerAccess(properties.getProperty("server-access"))
        val namespace = properties.getProperty("storage.namespace")?.trim()
        val migrations = properties.getProperty("storage.migrations")?.trim()
        val storageImport = properties.getProperty("storage.import")?.trim()
        require(storageImport == null || (namespace == null && migrations == null)) {
            "storage.import 不能与 storage.namespace/storage.migrations 同时声明"
        }
        require((namespace == null) == (migrations == null)) { "存储命名空间与迁移清单必须同时声明" }
        if (namespace != null) {
            require(namespace == id) { "首版仅允许本插件 ID 作为存储命名空间" }
            require(migrations!!.matches(Regex("[A-Za-z0-9_/-]+\\.properties")) &&
                migrations.split('/').none { it == ".." || it.isEmpty() }) { "迁移清单路径无效" }
        }
        if (storageImport != null) {
            val grant = storageImports[id]
                ?: throw IllegalArgumentException("宿主未授予共享存储 import：$id")
            require(storageImport == grant.owner && lifecycle == grant.lifecycle) {
                "共享存储 import 与宿主授权不匹配"
            }
        }
        val requiredMods = parseIdSet(properties.getProperty("requires-mods"), "requires-mods")
        val requiredCapabilities = parseCapabilities(properties.getProperty("room-capabilities.required"))
        val optionalCapabilities = parseCapabilities(properties.getProperty("room-capabilities.optional"))
        require(requiredCapabilities.intersect(optionalCapabilities).isEmpty()) { "房间能力不能同时声明 required 和 optional" }
        require((requiredCapabilities + optionalCapabilities).groupBy { it.value }.values.all { it.size == 1 }) {
            "同名房间能力不能声明不同版本"
        }
        val contributesComponents = when (properties.getProperty("room-components", "false").trim()) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("room-components 必须是 true 或 false")
        }
        require(lifecycle == PluginLifecycle.ROOM || (!contributesComponents && requiredCapabilities.isEmpty() && optionalCapabilities.isEmpty())) {
            "房间组件与能力声明只能用于 room 生命周期插件"
        }
        require(jar.entries().asSequence().none { item ->
            val name = versionedEntryName(item.name)
            name.endsWith(".class") && FORBIDDEN_PACKAGES.any(name::startsWith)
        }) { "插件不能打包宿主 API、实现或官方游戏类" }
        val roomMetadata = RoomPluginMetadata.parse(id, properties, contributesComponents)
        require(lifecycle == PluginLifecycle.ROOM || (!roomMetadata.hasComponentDeclaration && roomMetadata.providers.isEmpty() && roomMetadata.recommendations.isEmpty())) {
            "房间组件、策略提供者和推荐元数据只能用于 room 生命周期插件"
        }
        PluginDescriptor(
            file = file,
            id = id,
            webPath = webPath,
            name = value("name"),
            author = value("author"),
            version = value("version"),
            main = main,
            lifecycle = lifecycle,
            messageAccess = messageAccess,
            serverAccess = serverAccess,
            storageNamespace = namespace,
            storageMigrations = migrations,
            storageImport = storageImport,
            requiredMods = requiredMods,
            requiredRoomCapabilities = requiredCapabilities,
            optionalRoomCapabilities = optionalCapabilities,
            contributesRoomComponents = contributesComponents,
            requiredHostCapabilities = requiredHost,
            apiVersion = api,
            roomSpecMetadata = roomMetadata,
        )
    }

    private fun parseHostCapabilities(value: String?): Set<tserver.api.HostCapability> {
        if (value.isNullOrBlank()) return emptySet()
        val tokens = value.split(',').map(String::trim)
        require(tokens.size <= tserver.api.HostCapability.entries.size && tokens.none(String::isEmpty)) {
            "宿主能力声明无效"
        }
        val known = tserver.api.HostCapability.entries.associateBy { it.id }
        val capabilities = tokens.map { id -> known[id] ?: error("未知宿主能力：$id") }
        require(capabilities.distinct().size == capabilities.size) { "宿主能力声明重复" }
        return Collections.unmodifiableSet(LinkedHashSet(capabilities))
    }

    private fun parseCapabilities(value: String?): Set<tserver.room.RoomCapabilityId> {
        if (value.isNullOrBlank()) return emptySet()
        val parts = value.split(',')
        require(parts.size <= 128) { "房间能力声明数量超限" }
        val capabilities = parts.map { item ->
            val pair = item.trim().split('@')
            require(pair.size == 2 && pair[0].isNotBlank()) { "房间能力必须为 id@version" }
            val version = pair[1].toIntOrNull() ?: throw IllegalArgumentException("房间能力版本无效")
            tserver.room.RoomCapabilityId(pair[0], version)
        }
        require(capabilities.distinct().size == capabilities.size) { "房间能力声明重复" }
        return Collections.unmodifiableSet(LinkedHashSet(capabilities))
    }

    private fun parseIdSet(value: String?, key: String): Set<String> {
        if (value == null || value.isBlank()) return emptySet()
        val ids = LinkedHashSet<String>()
        value.split(',').forEach { token ->
            val id = token.trim()
            require(id.isNotEmpty()) { "$key 包含空项" }
            require(id.matches(ID_PATTERN)) { "$key 包含无效 ID：$id" }
            ids += id
        }
        return Collections.unmodifiableSet(ids)
    }

    private fun parseServerAccess(value: String?): Set<String> {
        if (value == null || value.isBlank()) return emptySet()
        val granted = LinkedHashSet<String>()
        value.split(',').forEach { token ->
            when (val item = token.trim()) {
                "" -> throw IllegalArgumentException("server-access 包含空项")
                in KNOWN_SERVER_ACCESS -> granted += item
                else -> throw IllegalArgumentException("未知的 server-access 值：$item")
            }
        }
        return Collections.unmodifiableSet(granted)
    }

    private fun versionedEntryName(name: String): String {
        val prefix = "META-INF/versions/"
        if (!name.startsWith(prefix)) return name
        val versionEnd = name.indexOf('/', prefix.length)
        if (versionEnd <= prefix.length || name.substring(prefix.length, versionEnd).toIntOrNull() == null) return name
        return name.substring(versionEnd + 1)
    }
}

/**
 * 插件类加载器的父级：公共 API 与 Kotlin 仍由宿主提供，其余类只走平台加载器，
 * 防止插件意外链接宿主实现或官方游戏类。不宣称隔离恶意反射或系统访问。
 */
internal class PluginApiParent(parent: ClassLoader) : ClassLoader(parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        return if (name.startsWith("tserver.api.") || name.startsWith("tserver.room.") || name.startsWith("kotlin.")) super.loadClass(name, resolve)
        else ClassLoader.getPlatformClassLoader().loadClass(name)
    }
}

/**
 * 反射构造与静态初始化会把插件抛出的错误包在 [java.lang.reflect.InvocationTargetException] 或
 * [ExceptionInInitializerError] 里。判定 JVM 致命错误前先解包，避免包住的 `VirtualMachineError`
 * 或 `ThreadDeath` 被当成普通插件失败；同时 `AssertionError` 等普通错误仍按插件失败处理。
 */
internal fun pluginFailureCause(error: Throwable): Throwable {
    var current = error
    val seen = HashSet<Throwable>()
    while (seen.add(current)) {
        val next = when (current) {
            is java.lang.reflect.InvocationTargetException -> current.targetException
            is ExceptionInInitializerError -> current.exception ?: current.cause
            else -> null
        } ?: break
        current = next
    }
    return current
}

/** 判定解包后的插件错误是否属于必须继续上抛的 JVM 致命错误。 */
@Suppress("DEPRECATION")
internal fun isFatalPluginError(error: Throwable): Boolean =
    error is VirtualMachineError || error is ThreadDeath

/** A bounded compatibility diagnostic, safe to expose without echoing arbitrary descriptor text. */
internal class PluginApiMismatch(version: Int?) : IllegalArgumentException(
    "插件 API ${version ?: "invalid"} 不受支持；宿主支持 ${tserver.api.PluginApiLevel.MINIMUM}..${tserver.api.PluginApiLevel.CURRENT}，请按迁移说明使用匹配 SDK 重新编译",
)
