package tserver.runtime.plugin

import tserver.api.*
import tserver.runtime.command.SessionCommands
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.PluginMessageAccess
import tserver.runtime.notification.SessionNotifications
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.jar.JarFile
import java.util.logging.Level
import java.util.logging.Logger

/** 启停由会话线程串行调用。普通同 JVM 插件是可信代码，不是安全沙箱。 */
class PluginHost(
    private val directory: Path,
    private val commands: SessionCommands,
    private val disabled: Set<String> = emptySet(),
    /** 会话事实发布器；提供时才向插件借出消息与事件能力，省略时保持原有仅命令行为。 */
    private val notifications: SessionNotifications? = null,
) : AutoCloseable {
    private data class Descriptor(val file: Path, val id: String, val name: String, val author: String,
        val version: String, val main: String, val messageAccess: MessageGrants)
    private val logger = Logger.getLogger(PluginHost::class.java.name)
    private val loaded = mutableListOf<Lease>()
    private var started = false

    /** 只报告本次实际启用成功的插件 ID；禁用、重复或启用失败的插件不在其中。 */
    fun enabledPluginIds(): Set<String> = loaded.mapTo(LinkedHashSet()) { it.descriptor.id }

    fun start() {
        check(!started) { "插件宿主已经启动" }
        started = true
        Files.createDirectories(directory)
        val descriptors = Files.list(directory).use { files ->
            files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jar") }.sorted().toList()
        }.mapNotNull { file ->
            try { descriptor(file) } catch (error: Exception) {
                logger.log(Level.WARNING, "插件描述无效：${file.fileName}", error); null
            }
        }
        val duplicates = descriptors.groupBy { it.id }.filterValues { it.size > 1 }.keys
        descriptors.forEach { descriptor ->
            when {
                descriptor.id in duplicates -> logger.warning("插件 ID 重复，拒绝加载：${descriptor.id}")
                descriptor.id in disabled -> logger.info("插件已禁用：${descriptor.id}")
                else -> enable(descriptor)
            }
        }
    }

    private fun descriptor(file: Path): Descriptor = JarFile(file.toFile()).use { jar ->
        val entry = jar.getJarEntry("tserver-plugin.properties") ?: error("缺少 tserver-plugin.properties")
        require(entry.size in 0..65536) { "插件描述过大" }
        val properties = Properties().apply { jar.getInputStream(entry).reader(Charsets.UTF_8).use(::load) }
        fun value(key: String) = requireNotNull(properties.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }) { "缺少 $key" }
        require(value("api-version") == "1") { "不支持的插件 API 版本" }
        val id = value("id")
        require(id.matches(Regex("[a-z][a-z0-9_-]{0,63}"))) { "插件 ID 无效" }
        val main = value("main")
        require(main.matches(Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+"))) { "入口类名无效" }
        // 缺失表示没有发送范围；未知项直接拒绝整个插件，不做静默降级。
        val messageAccess = try {
            PluginMessageAccess.parse(properties.getProperty("message-access"))
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("message-access 无效：${error.message}")
        }
        val forbidden = listOf("tserver/api/", "tserver/runtime/", "tserver/game/", "tserver/headless/", "tserver/launcher/", "com/corrodinggames/")
        require(jar.entries().asSequence().none { item -> item.name.endsWith(".class") && forbidden.any(item.name::startsWith) }) {
            "插件不能打包宿主 API、实现或官方游戏类"
        }
        Descriptor(file, id, value("name"), value("author"), value("version"), main, messageAccess)
    }

    private fun enable(descriptor: Descriptor) {
        val loader = URLClassLoader(arrayOf(descriptor.file.toUri().toURL()), ApiParent(Plugin::class.java.classLoader))
        var lease: Lease? = null
        try {
            val entry = Class.forName(descriptor.main, true, loader)
            require(entry.classLoader === loader && Plugin::class.java.isAssignableFrom(entry)) { "入口必须是本 jar 的 Plugin 实现" }
            val plugin = entry.getConstructor().newInstance() as Plugin
            val owned = Lease(descriptor, plugin, loader)
            lease = owned
            plugin.onEnable(owned.context)
            loaded += owned
            logger.info("插件已启用：${descriptor.name} ${descriptor.version}，作者=${descriptor.author}，ID=${descriptor.id}")
        } catch (error: Throwable) {
            rethrowFatalPluginError(error)
            lease?.close() ?: loader.close()
            logger.log(Level.WARNING, "插件启用失败：${descriptor.id}", error)
        }
    }

    private inner class Lease(val descriptor: Descriptor, val plugin: Plugin, val loader: URLClassLoader) : AutoCloseable {
        @Volatile var active = true
        val ownerThread = Thread.currentThread()
        val registrations = mutableListOf<Registration>()
        private val baseContext: PluginContext = object : PluginContext {
            override val dataDirectory = directory.resolve(descriptor.id).also { Files.createDirectories(it) }
            override val logger: Logger = Logger.getLogger("tserver.plugin.${descriptor.id}")
            override val commands: PluginCommands = object : PluginCommands {
                private val registrar = this@PluginHost.commands.pluginCommands(descriptor.id) { active }
                override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                    check(active) { "插件已停用" }
                    check(Thread.currentThread() === ownerThread) { "插件注册必须在宿主线程执行" }
                    return registrar.register(command, handler).also(registrations::add)
                }
            }
        }
        // 消息与事件能力绑定本次启用租约：启用失败、停用或宿主关闭时一并撤销。
        private val pluginServices: SessionNotifications.PluginServices? =
            notifications?.pluginServices(descriptor.id, descriptor.messageAccess) { active }
        val context: PluginContext = pluginServices?.let { service ->
            object : PluginContext by baseContext {
                override val messages: PluginMessages get() = service.messages
                override val events: PluginEvents get() = service.events
            }
        } ?: baseContext
        override fun close() {
            if (!active) return
            active = false
            try { plugin.onDisable() } catch (error: Throwable) {
                rethrowFatalPluginError(error)
                logger.log(Level.WARNING, "插件停用异常：${descriptor.id}", error)
            } finally {
                registrations.asReversed().forEach { it.close() }
                registrations.clear()
                pluginServices?.close()
                loader.close()
            }
        }
    }

    /** 防止插件意外链接宿主实现；不宣称隔离恶意反射或系统访问。 */
    private class ApiParent(parent: ClassLoader) : ClassLoader(parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            return if (name.startsWith("tserver.api.") || name.startsWith("kotlin.")) super.loadClass(name, resolve)
                else ClassLoader.getPlatformClassLoader().loadClass(name)
        }
    }

    override fun close() {
        loaded.asReversed().forEach { lease ->
            try { lease.close() } catch (error: Throwable) {
                rethrowFatalPluginError(error)
                logger.log(Level.WARNING, "插件资源清理失败：${lease.descriptor.id}", error)
            }
        }
        loaded.clear()
    }
}
