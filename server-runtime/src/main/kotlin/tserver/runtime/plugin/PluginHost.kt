package tserver.runtime.plugin

import tserver.api.*
import tserver.runtime.application.PluginResourceScope
import tserver.runtime.command.SessionCommands
import tserver.runtime.notification.SessionNotifications
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Level
import java.util.logging.Logger

private fun roomHostCapabilities(
    nativeServicesAvailable: Boolean,
    notificationsAvailable: Boolean,
    policiesAvailable: Boolean,
    connectionAdmissionAvailable: Boolean = false,
): Set<HostCapability> = buildSet {
    add(HostCapability.ROOM_CONTEXT)
    add(HostCapability.ROOM_CAPABILITIES)
    add(HostCapability.ROOM_AUTOMATION)
    add(HostCapability.RESOURCES)
    add(HostCapability.COMMANDS)
    add(HostCapability.GAMEPLAY)
    add(HostCapability.UNIT_OPERATIONS)
    if (policiesAvailable) {
        add(HostCapability.POLICIES)
        add(HostCapability.AUTOMATIC_END_PROTECTION)
        add(HostCapability.AUTOMATIC_END_INTENTS)
    }
    if (connectionAdmissionAvailable) add(HostCapability.CONNECTION_ADMISSION)
    if (notificationsAvailable) {
        add(HostCapability.ROOM_VIEW)
        add(HostCapability.MESSAGES)
        add(HostCapability.EVENTS)
        add(HostCapability.ANNOUNCEMENTS)
    }
    if (nativeServicesAvailable) {
        add(HostCapability.IO)
        add(HostCapability.STORAGE)
        add(HostCapability.SCHEDULER)
        add(HostCapability.SERVICES)
    }
}

/** 启停由会话线程串行调用。普通同 JVM 插件是可信代码，不是安全沙箱。 */
class PluginHost(
    private val directory: Path,
    private val commands: SessionCommands,
    private val disabled: Set<String> = emptySet(),
    /** 会话事实发布器；提供时才向插件借出消息与事件能力，省略时保持原有仅命令行为。 */
    private val notifications: SessionNotifications? = null,
    /**
     * 与 [ApplicationPluginHost] 共享的目录扫描结果；省略时在 [start] 中自行扫描。
     * 共享目录已按生命周期与禁用集合过滤，本宿主只加载 room 项。
     */
    private val catalog: PluginCatalog? = null,
    private val requiredPlugins: Set<String> = emptySet(),
    private val nativeServices: tserver.runtime.io.PluginNativeServices? = null,
    private val returnAnnouncementsChanged: (Boolean) -> Unit = {},
    private val compositionManaged: Boolean = false,
    private val policyRuntime: tserver.runtime.policy.RoomPolicyRuntime? = null,
    private val connectionAdmission: tserver.runtime.room.ConnectionAdmissionRuntime? = null,
) : AutoCloseable {
    private val logger = Logger.getLogger(PluginHost::class.java.name)
    private val loaded = mutableListOf<Lease>()
    private var started = false
    private var diagnostics: PluginDiagnostics? = null
    private val timing = tserver.runtime.CallbackTiming(logger)
    private val announcements = tserver.runtime.notification.ReturnAnnouncementRegistry(returnAnnouncementsChanged)

    /** 只报告本次实际启用成功的插件 ID；禁用、重复或启用失败的插件不在其中。 */
    fun enabledPluginIds(): Set<String> =
        loaded.filterTo(LinkedHashSet()) { it.active }.mapTo(LinkedHashSet()) { it.descriptor.id }

    fun start() {
        check(!started) { "插件宿主已经启动" }
        started = true
        Files.createDirectories(directory)
        val shared = catalog ?: PluginCatalog.scan(directory, disabled)
        diagnostics = shared.diagnostics
        shared.forLifecycle(PluginLifecycle.ROOM).forEach { descriptor ->
            when {
                descriptor.id in disabled -> logger.info("插件已禁用：${descriptor.id}")
                compositionManaged && descriptor.requiresCompositionHost() -> Unit
                descriptor.requiresCompositionHost() -> {
                    shared.diagnostics.record(descriptor, tserver.api.application.PluginState.FAILED,
                        "COMPOSITION_HOST_REQUIRED", "插件依赖组合式房间宿主；当前官方会话宿主尚未迁移")
                    logger.warning("插件需要组合式房间宿主，未在旧会话路径加载：${descriptor.id}")
                }
                nativeServices?.ready(descriptor) == false -> Unit
                else -> enable(descriptor)
            }
        }
        shared.diagnostics.requireEnabled(requiredPlugins, enabledPluginIds())
    }

    private fun enable(descriptor: PluginDescriptor) {
        val missing = descriptor.requiredHostCapabilities - roomHostCapabilities(nativeServices != null, notifications != null,
            policyRuntime != null, connectionAdmission?.supported == true)
        if (missing.isNotEmpty()) {
            diagnostics?.record(descriptor, tserver.api.application.PluginState.FAILED, "CAPABILITY_MISSING",
                "房间宿主缺少必需能力：${missing.joinToString { it.id }}")
            return
        }
        val loader = URLClassLoader(arrayOf(descriptor.file.toUri().toURL()), PluginApiParent(Plugin::class.java.classLoader))
        var lease: Lease? = null
        try {
            val entry = Class.forName(descriptor.main, true, loader)
            require(entry.classLoader === loader && Plugin::class.java.isAssignableFrom(entry)) { "入口必须是本 jar 的 Plugin 实现" }
            val plugin = entry.getConstructor().newInstance() as Plugin
            val owned = Lease(descriptor, plugin, loader)
            lease = owned
            timing.measure("plugin ${descriptor.id} onEnable") { plugin.onEnable(owned.context) }
            loaded += owned
            diagnostics?.enabled(descriptor)
            logger.info("插件已启用：${descriptor.name} ${descriptor.version}，作者=${descriptor.author}，ID=${descriptor.id}")
        } catch (error: Throwable) {
            // 反射构造/静态初始化可能把插件错误包在包装异常里；先清理再按致命性决定是否上抛，
            // 避免致命错误时跳过关闭类加载器而泄漏 jar 句柄。清理失败不覆盖 fatal。
            val cause = pluginFailureCause(error)
            diagnostics?.failed(descriptor, error)
            val fatal = cause.takeIf { isFatalPluginError(it) }
            try {
                if (lease == null) {
                    loader.close()
                } else {
                    try {
                        lease.close()
                    } finally {
                        // 清理失败时保留租约，宿主 close 会继续重试；成功回滚的租约不能泄漏。
                        if (!lease.isFullyClosed) loaded += lease
                    }
                }
            } catch (cleanup: Throwable) {
                val cleanupCause = pluginFailureCause(cleanup)
                if (fatal != null) {
                    if (cleanupCause !== fatal) fatal.addSuppressed(cleanupCause)
                } else {
                    rethrowFatalPluginError(cleanupCause)
                    throw cleanup
                }
            }
            logger.log(Level.WARNING, "插件启用失败：${descriptor.id}", error)
            if (fatal != null) throw fatal
        }
    }

    private inner class Lease(val descriptor: PluginDescriptor, val plugin: Plugin, val loader: URLClassLoader) : AutoCloseable {
        @Volatile var active = true
        val ownerThread = Thread.currentThread()
        private val ioOwner = nativeServices?.owner(false, { active }, commands::pluginIoScope)
        private val registrations = PluginResourceScope()
        private val announcementRegistrations = PluginResourceScope()
        private val serviceRegistry: tserver.api.service.PluginServiceRegistry =
            ioOwner?.let { nativeServices?.services(descriptor, it) { active } }
                ?: tserver.api.service.PluginServiceRegistry.Unsupported
        private var disableCalled = false

        @Volatile private var fullyClosed = false
        val isFullyClosed: Boolean get() = fullyClosed

        private val baseContext: PluginContext = object : PluginContext {
            override val io get() = ioOwner ?: tserver.api.io.PluginIo.Unsupported
            override val scheduler get() = ioOwner?.scheduler ?: tserver.api.schedule.PluginScheduler.Unsupported
            override val storage get() = ioOwner?.let { nativeServices!!.storage(descriptor, it) } ?: tserver.api.storage.PluginStorage.Unsupported
            override val services: tserver.api.service.PluginServiceRegistry get() = serviceRegistry
            override fun supports(capability: HostCapability): Boolean = when (capability) {
                HostCapability.ROOM_CONTEXT, HostCapability.ROOM_CAPABILITIES, HostCapability.ROOM_AUTOMATION,
                HostCapability.RESOURCES, HostCapability.COMMANDS, HostCapability.GAMEPLAY, HostCapability.UNIT_OPERATIONS -> true
                HostCapability.ROOM_VIEW, HostCapability.MESSAGES, HostCapability.EVENTS -> pluginServices != null
                HostCapability.ANNOUNCEMENTS -> notifications != null && descriptor.messageAccess.broadcast
                HostCapability.IO -> ioOwner != null
                HostCapability.STORAGE -> ioOwner != null && nativeServices?.hasStorage(descriptor) == true
                HostCapability.SCHEDULER -> ioOwner?.scheduler !== tserver.api.schedule.PluginScheduler.Unsupported
                HostCapability.POLICIES, HostCapability.AUTOMATIC_END_PROTECTION, HostCapability.AUTOMATIC_END_INTENTS -> policyRuntime != null
                HostCapability.SERVICES -> serviceRegistry !== tserver.api.service.PluginServiceRegistry.Unsupported
                HostCapability.CONNECTION_ADMISSION -> this@PluginHost.connectionAdmission?.supported == true
                else -> false
            }
            override val connectionAdmission: tserver.api.policy.PluginConnectionAdmission =
                this@PluginHost.connectionAdmission?.forOwner(descriptor.id) { active } ?: tserver.api.policy.PluginConnectionAdmission.Unsupported
            override val policies: tserver.api.policy.PluginPolicies =
                policyRuntime?.forOwner(descriptor.id) { active }
                    ?: tserver.api.policy.PluginPolicies.Unsupported
            override val automaticEndProtection: tserver.api.policy.AutomaticEndProtectionRegistry =
                policyRuntime?.forOwnerProtection(descriptor.id) { active }
                    ?: tserver.api.policy.AutomaticEndProtectionRegistry.Unsupported
            override val automaticEndIntents: tserver.api.policy.AutomaticEndIntents =
                policyRuntime?.forOwnerIntents(descriptor.id) { active } ?: tserver.api.policy.AutomaticEndIntents.Unsupported
            override val dataDirectory = directory.resolve(descriptor.id).also { Files.createDirectories(it) }
            override val logger: Logger = Logger.getLogger("tserver.plugin.${descriptor.id}")
            override val roomAutomation: PluginRoomAutomation =
                this@PluginHost.commands.pluginRoomAutomation(descriptor.id) { active }.also {
                    registrations.own(it as AutoCloseable)
                }
            override val gameplay: tserver.api.gameplay.PluginGameplay =
                this@PluginHost.commands.pluginGameplay(descriptor.id) { active }
            override val unitOperations: tserver.api.gameplay.PluginUnitOperations =
                tserver.runtime.gameplay.PluginUnitAvailabilityAdapter(
                    gameplay, gameplay as tserver.api.gameplay.PluginUnitOperations, ioOwner,
                )
            override val announcements = PluginAnnouncements {
                check(active) { "插件已停用" }
                check(!disableCalled) { "插件已开始停用" }
                check(Thread.currentThread() === ownerThread) { "插件注册必须在宿主线程执行" }
                check(notifications != null && descriptor.messageAccess.broadcast) { "接管返厅提示需要房间事件与广播消息能力" }
                val registration = this@PluginHost.announcements.claim()
                try {
                    announcementRegistrations.own(registration)
                } catch (error: Throwable) {
                    try { registration.close() } catch (cleanup: Throwable) {
                        val cause = pluginFailureCause(cleanup)
                        if (isFatalPluginError(cause)) {
                            if (cause !== error) cause.addSuppressed(error)
                            throw cause
                        }
                        if (cleanup !== error) error.addSuppressed(cleanup)
                    }
                    throw error
                }
            }
            override val commands: PluginCommands = object : PluginCommands {
                private val registrar = this@PluginHost.commands.pluginCommands(descriptor.id) { active }
                override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                    check(active) { "插件已停用" }
                    check(Thread.currentThread() === ownerThread) { "插件注册必须在宿主线程执行" }
                    val registration = registrar.register(command, handler)
                    val owned = try {
                        registrations.own(registration)
                    } catch (error: Throwable) {
                        // 登记被拒时不接管所有权，调用方创建的注册仍须在这里撤销。
                        try {
                            registration.close()
                        } catch (cleanup: Throwable) {
                            val cleanupCause = pluginFailureCause(cleanup)
                            if (isFatalPluginError(cleanupCause)) {
                                if (cleanupCause !== error) cleanupCause.addSuppressed(error)
                                throw cleanupCause
                            }
                            if (cleanup !== error) error.addSuppressed(cleanup)
                        }
                        throw error
                    }
                    return Registration { owned.close() }
                }
            }
        }
        // 消息与事件能力绑定本次启用租约：启用失败、停用或宿主关闭时一并撤销。
        private var pluginServices: SessionNotifications.PluginServices? =
            notifications?.pluginServices(descriptor.id, descriptor.messageAccess) { active }
        val context: PluginContext = pluginServices?.let { service ->
            object : PluginContext by baseContext {
                override val messages: PluginMessages get() = service.messages
                override val events: PluginEvents get() = service.events
                override val roomView: tserver.api.room.PluginRoomView get() = service.roomView
            }
        } ?: baseContext
        @Synchronized
        override fun close() {
            if (fullyClosed) return
            diagnostics?.closing(descriptor)
            nativeServices?.revokeOwner(descriptor.id)
            policyRuntime?.revokeOwner(descriptor.id)
            connectionAdmission?.revokeOwner(descriptor.id)
            active = false
            ioOwner?.close()
            (serviceRegistry as? AutoCloseable)?.close()
            var fatal: Throwable? = null
            var failure: Throwable? = null
            // 先恢复官方提示，再执行可信插件的 onDisable；失败引用保留到 close 重试。
            try {
                announcementRegistrations.close()
            } catch (error: Throwable) {
                val cause = pluginFailureCause(error)
                if (isFatalPluginError(cause)) fatal = cause else failure = error
            }
            if (!disableCalled) {
                disableCalled = true
                try {
                    timing.measure("plugin ${descriptor.id} onDisable") { plugin.onDisable() }
                } catch (error: Throwable) {
                    val cause = pluginFailureCause(error)
                    if (isFatalPluginError(cause)) {
                        fatal = combineFatal(fatal, cause)
                    } else {
                        logger.log(Level.WARNING, "插件停用异常：${descriptor.id}", error)
                    }
                }
            }

            try {
                // 逆序关闭注册；单项失败不阻止其余项，失败项保留到下一次 close 重试。
                registrations.close()
            } catch (error: Throwable) {
                val cause = pluginFailureCause(error)
                if (isFatalPluginError(cause)) throw combineFatal(fatal, cause)
                logger.log(Level.WARNING, "插件注册清理失败：${descriptor.id}", error)
                failure = combine(failure, error)
            }

            val services = pluginServices
            if (services != null) {
                try {
                    services.close()
                    pluginServices = null
                } catch (error: Throwable) {
                    val cause = pluginFailureCause(error)
                    if (isFatalPluginError(cause)) throw combineFatal(fatal, cause)
                    logger.log(Level.WARNING, "插件消息/事件能力清理失败：${descriptor.id}", error)
                    failure = combine(failure, error)
                }
            }

            if (ioOwner?.isDrained() == false) throw tserver.runtime.io.PluginWorkDrainingException()
            if (registrations.isEmpty() && announcementRegistrations.isEmpty() && pluginServices == null) {
                try {
                    loader.close()
                    fullyClosed = true
                    diagnostics?.closing(descriptor, true)
                } catch (error: Throwable) {
                    val cause = pluginFailureCause(error)
                    if (isFatalPluginError(cause)) throw combineFatal(fatal, cause)
                    logger.log(Level.WARNING, "插件类加载器关闭失败：${descriptor.id}", error)
                    failure = combine(failure, error)
                }
            }
            fatal?.let { throw it }
            if (failure != null) throw failure
        }

        private fun combine(current: Throwable?, next: Throwable): Throwable {
            if (current == null) return next
            if (next !== current) current.addSuppressed(next)
            return current
        }

        private fun combineFatal(current: Throwable?, next: Throwable): Throwable {
            if (current == null) return next
            if (next !== current) current.addSuppressed(next)
            return current
        }
    }

    override fun close() {
        val failures = ArrayList<Throwable>()
        // 与启用顺序相反释放，保持原有生命周期语义；失败租约留在原位供下一次 close 重试。
        for (index in loaded.indices.reversed()) {
            val lease = loaded[index]
            try {
                lease.close()
                if (lease.isFullyClosed) loaded.removeAt(index)
            } catch (error: Throwable) {
                val cause = pluginFailureCause(error)
                if (isFatalPluginError(cause)) throw cause
                logger.log(Level.WARNING, "插件资源清理失败：${lease.descriptor.id}", error)
                failures += error
                // 清理步骤即使报错也可能已全部完成；确认完成才丢弃引用。
                if (lease.isFullyClosed) loaded.removeAt(index)
            }
        }
        if (failures.isEmpty()) return
        val primary = failures.first()
        failures.drop(1).forEach { if (it !== primary) primary.addSuppressed(it) }
        throw primary
    }
}
