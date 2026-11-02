package tserver.runtime.plugin

import tserver.api.*
import tserver.api.application.PluginResources
import tserver.api.application.PluginState
import tserver.api.room.PluginRoomCapabilities
import tserver.api.room.RoomComponentContributor
import tserver.room.*
import tserver.game.OperationResult
import tserver.runtime.application.PluginResourceScope
import tserver.runtime.room.ComposedRoom
import tserver.runtime.room.ComposedRoomHost
import tserver.runtime.room.RoomAssemblyPlan
import tserver.runtime.room.RoomCompositionBuilder
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.logging.Level
import java.util.logging.Logger

private fun roomHostCapabilities(
    servicesAvailable: Boolean,
    policiesAvailable: Boolean,
    connectionAdmissionAvailable: Boolean = false,
): Set<HostCapability> = buildSet {
    add(HostCapability.ROOM_CONTEXT)
    add(HostCapability.ROOM_CAPABILITIES)
    add(HostCapability.ROOM_VIEW)
    add(HostCapability.ROOM_AUTOMATION)
    add(HostCapability.RESOURCES)
    add(HostCapability.IO)
    add(HostCapability.SCHEDULER)
    add(HostCapability.STORAGE)
    if (connectionAdmissionAvailable) add(HostCapability.CONNECTION_ADMISSION)
    if (servicesAvailable) add(HostCapability.SERVICES)
    if (policiesAvailable) {
        add(HostCapability.POLICIES)
        add(HostCapability.AUTOMATIC_END_PROTECTION)
        add(HostCapability.AUTOMATIC_END_INTENTS)
    }
}

class RoomPluginGrants(
    consume: Set<RoomCapabilityId> = emptySet(),
    provide: Set<RoomCapabilityId> = emptySet(),
) {
    val consume: Set<RoomCapabilityId> = Collections.unmodifiableSet(LinkedHashSet(consume))
    val provide: Set<RoomCapabilityId> = Collections.unmodifiableSet(LinkedHashSet(provide))
}

/** 额外的服务适配仍须绑定 active；默认上下文不偷偷提供 GameSession、消息或命令。 */
fun interface ComposedPluginContextFactory {
    fun create(
        descriptor: PluginDescriptor,
        capabilities: PluginRoomCapabilities,
        resources: PluginResources,
        active: () -> Boolean,
    ): PluginContext
}

/**
 * P1 的真实插件加载/装配入口，一次宿主拥有一次房间生命周期。
 * 同一插件实例先贡献组件，房间就绪后再 onEnable；不与旧 PluginHost 重复加载。
 * 关闭失败保留 Room、贡献者和 ClassLoader，显式再次 close 才重试；不支持热替换。
 */
class RoomCompositionPluginHost(
    private val directory: Path,
    private val catalog: PluginCatalog,
    private val builder: RoomCompositionBuilder,
    private val server: ServerRef,
    private val type: RoomTypeId,
    components: Set<RoomComponentId> = emptySet(),
    grants: Map<String, RoomPluginGrants> = emptyMap(),
    requiredPlugins: Set<String> = emptySet(),
    private val contextFactory: ComposedPluginContextFactory? = null,
    private val includeDefaults: Boolean = true,
    excludedDefaults: Set<RoomComponentId> = emptySet(),
    /** 外层已分配的实例身份；本宿主只开一次房，因此最多使用一次。 */
    private val roomRef: RoomRef? = null,
    private val pluginFilter: (PluginDescriptor) -> Boolean = { true },
    private val nativeServices: tserver.runtime.io.PluginNativeServices? = null,
    private val policyRuntime: tserver.runtime.policy.RoomPolicyRuntime? = null,
    private val connectionAdmission: tserver.runtime.room.ConnectionAdmissionRuntime? = null,
    private val commands: tserver.runtime.command.SessionCommands? = null,
    private val notifications: tserver.runtime.notification.SessionNotifications? = null,
    private val componentGrants: Map<String, RoomPluginGrants> = grants,
    private val selectedPolicyProviders: Set<String> = emptySet(),
) : AutoCloseable {
    private enum class State { NEW, ASSEMBLING, RUNNING, FAILED, CLOSING, CLOSED }
    private val ownerThread = Thread.currentThread()
    private val logger = Logger.getLogger(RoomCompositionPluginHost::class.java.name)
    private val timing = tserver.runtime.CallbackTiming(logger)
    private val selectedComponents = components.toSet()
    private val excluded = excludedDefaults.toSet()
    private val permissions = grants.toMap()
    private val required = requiredPlugins.toSet()
    private val loaded = mutableListOf<Lease>()
    private val unclaimedLoaders = mutableListOf<URLClassLoader>()
    private var state = State.NEW
    private var roomHost: ComposedRoomHost? = null
    private var callbackDepth = 0

    val room: ComposedRoom? get() { checkThread(); return roomHost?.room }
    val isCloseConfirmed: Boolean get() { checkThread(); return state == State.CLOSED }
    /** 组件清理已提交仍在推进（如引擎异步销毁）：close 会抛错，调用方应在后续循环再次 close。 */
    val isClosePending: Boolean get() { checkThread(); return roomHost?.state == tserver.runtime.application.HostState.CLOSING }

    fun enabledPluginIds(): Set<String> {
        checkThread()
        return Collections.unmodifiableSet(loaded.filter { it.active && it.enabled }.mapTo(linkedSetOf()) { it.descriptor.id })
    }

    /** registerHostComponent 必须在此之前完成；失败后本宿主不能再次 open。 */
    fun open(): RoomResult<RoomRef> {
        checkThread()
        if (state != State.NEW || callbackDepth != 0) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        state = State.ASSEMBLING
        return try {
            preparePlugins()
            val plan = builder.plan(type, selectedComponents, includeDefaults, excluded)
            for (lease in loaded.filter { it.active }) {
                val missing = lease.descriptor.requiredRoomCapabilities - plan.capabilities
                if (missing.isNotEmpty()) {
                    lease.active = false
                    catalog.diagnostics.record(lease.descriptor, PluginState.FAILED,
                        "ROOM_CAPABILITY_MISSING", "房间装配未提供插件声明的必需能力")
                    // 必需性按选中组件图判定：未被选中其组件的插件失败不阻断本房。
                    check(lease.descriptor.id !in required && lease.descriptor.id !in plan.owners) {
                        "Required component/plugin dependency is missing"
                    }
                }
            }
            val host = roomRef?.let { fixed ->
                var issued = false
                ComposedRoomHost(server, plan) { check(!issued) { "Room instance identity was already used" }; issued = true; fixed }
            } ?: ComposedRoomHost(server, plan)
            roomHost = host
            val result = host.open()
            if (result !is RoomResult.Value) {
                state = State.FAILED
                cleanupAfterOpenFailure()
                result
            } else {
                val instance = requireNotNull(host.room)
                for (lease in loaded) enable(lease, instance, plan)
                catalog.diagnostics.requireEnabled(required, enabledPluginIds())
                check(instance.state == ComposedRoomState.READY) { "Component provider was revoked during plugin activation" }
                // 准入屏障：全部必需插件启用成功后才开门；READY 只表示组件就绪。
                policyRuntime?.requireValidSelection()
                connectionAdmission?.validateSelection()
                check(instance.activateAdmission() == OperationResult.Accepted) { "Admission activation was rejected" }
                state = State.RUNNING
                result
            }
        } catch (error: Throwable) {
            state = State.FAILED
            val cause = pluginFailureCause(error)
            cleanupAfterOpenFailure(cause)
            if (cause is InterruptedException) Thread.currentThread().interrupt()
            if (isFatalPluginError(cause)) throw cause
            logger.log(Level.WARNING, "[ERROR] Room composition could not be opened", error)
            RoomResult.Rejected(RoomFailure.FAILED)
        }
    }

    fun step(): RoomResult<Unit> {
        checkThread()
        if (state != State.RUNNING || callbackDepth != 0) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        return try {
            val result = roomHost?.step() ?: return RoomResult.Rejected(RoomFailure.NOT_READY)
            val ready = roomHost?.room?.capabilities().orEmpty()
                .filter { it.state == RoomCapabilityState.READY }.mapTo(mutableSetOf()) { it.id }
            loaded.filter { it.active && !ready.containsAll(it.descriptor.requiredRoomCapabilities) }.forEach { lease ->
                lease.active = false
                policyRuntime?.revokeOwner(lease.descriptor.id)
                connectionAdmission?.revokeOwner(lease.descriptor.id)
                nativeServices?.revokeOwner(lease.descriptor.id)
                catalog.diagnostics.record(lease.descriptor, PluginState.FAILED,
                    "ROOM_CAPABILITY_REVOKED", "插件的必需房间能力已经失效，等待显式清理")
            }
            result
        } catch (error: Throwable) {
            state = State.FAILED
            loaded.forEach {
                it.active = false
                policyRuntime?.revokeOwner(it.descriptor.id)
                connectionAdmission?.revokeOwner(it.descriptor.id)
                nativeServices?.revokeOwner(it.descriptor.id)
            }
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        }
    }

    private fun preparePlugins() {
        val descriptors = catalog.forLifecycle(PluginLifecycle.ROOM).filter(pluginFilter)
        require(descriptors.size <= 256) { "Room plugin limit exceeded" }
        for (descriptor in descriptors) {
            val missingHost = descriptor.requiredHostCapabilities - roomHostCapabilities(nativeServices != null, policyRuntime != null, connectionAdmission?.supported == true)
            if (missingHost.isNotEmpty()) {
                catalog.diagnostics.record(descriptor, PluginState.FAILED, "CAPABILITY_MISSING",
                    "房间宿主缺少必需能力：${missingHost.joinToString { it.id }}")
                check(descriptor.id !in required) { "Required plugin host capability is missing" }
                continue
            }
            var loader: URLClassLoader? = null
            var lease: Lease? = null
            try {
                val access = permissions[descriptor.id] ?: RoomPluginGrants()
                require(access.consume.containsAll(descriptor.requiredRoomCapabilities)) { "Required capability access was not granted" }
                loader = URLClassLoader(arrayOf(descriptor.file.toUri().toURL()), PluginApiParent(Plugin::class.java.classLoader))
                unclaimedLoaders += loader
                val plugin = invokePlugin {
                    val entry = Class.forName(descriptor.main, true, loader)
                    require(entry.classLoader === loader && Plugin::class.java.isAssignableFrom(entry)) { "Plugin entry must belong to its own loader" }
                    entry.getConstructor().newInstance() as Plugin
                }
                val owned = Lease(descriptor, plugin, loader, access)
                owned.ioOwner = nativeServices?.owner(false, { owned.active })
                lease = owned
                loaded += owned // 工厂注册之前保留同一加载器与实例。
                unclaimedLoaders.remove(loader)
                if (descriptor.contributesRoomComponents) {
                    require(plugin is RoomComponentContributor) { "room-components requires RoomComponentContributor" }
                    owned.contribution = invokePlugin {
                        builder.registerContributor(descriptor.id, plugin, access.provide) { owned.active }
                    }
                }
            } catch (error: Throwable) {
                val cause = pluginFailureCause(error)
                lease?.active = false
                catalog.diagnostics.failed(descriptor, error)
                if (lease == null && loader != null) {
                    try { loader.close(); unclaimedLoaders.remove(loader) }
                    catch (cleanup: Throwable) {
                        if (isFatalPluginError(pluginFailureCause(cleanup))) throw cleanup
                        if (cleanup !== cause) cause.addSuppressed(cleanup)
                    }
                }
                // 贡献者失败时其组件若被选中，会在装配期以 COMPONENT_MISSING 显式失败；此处不再按贡献标志阻断。
                if (isFatalPluginError(cause) || cause is InterruptedException || descriptor.id in required) throw cause
                logger.log(Level.WARNING, "Plugin assembly preparation failed: ${descriptor.id}", error)
            }
        }
        val discovered = loaded.filter { it.active }.mapTo(mutableSetOf()) { it.descriptor.id }
        check(discovered.containsAll(required)) { "Required plugins were not prepared" }
    }

    private fun enable(lease: Lease, instance: ComposedRoom, plan: RoomAssemblyPlan) {
        if (!lease.active) return
        val descriptor = lease.descriptor
        try {
            val ready = instance.capabilities().filter { it.state == RoomCapabilityState.READY }.mapTo(mutableSetOf()) { it.id }
            check(ready.containsAll(descriptor.requiredRoomCapabilities)) { "Required room capabilities are not ready" }
            val declared = descriptor.requiredRoomCapabilities + descriptor.optionalRoomCapabilities
            val capabilities = builder.capabilitiesForPlugin(instance, instance.ref, declared, lease.grants.consume) { lease.active }
            val scopedResources = object : PluginResources {
                override fun own(resource: AutoCloseable): Registration {
                    checkThread()
                    check(lease.active) { "Plugin lease is inactive" }
                    return lease.resources.own(resource)
                }
            }
            val serviceRegistry = lease.ioOwner?.let { nativeServices?.services(descriptor, it) { lease.active } }
                ?: tserver.api.service.PluginServiceRegistry.Unsupported
            val base = contextFactory?.let { factory ->
                invokePlugin { factory.create(descriptor, capabilities, scopedResources) { lease.active } }
            } ?: object : PluginContext {
                override val dataDirectory: Path = directory.resolve(descriptor.id).also { Files.createDirectories(it) }
                override val logger: Logger = Logger.getLogger("tserver.plugin.${descriptor.id}")
                override val commands: PluginCommands = this@RoomCompositionPluginHost.commands?.pluginCommands(descriptor.id) { lease.active }
                    ?: PluginCommands.Unsupported
                override val messages: PluginMessages = notifications?.pluginServices(descriptor.id, descriptor.messageAccess) { lease.active }?.messages
                    ?: PluginMessages.Unsupported
            }
            val context = object : PluginContext by base {
                override fun supports(capability: HostCapability): Boolean = when (capability) {
                    HostCapability.IO -> lease.ioOwner != null
                    HostCapability.SCHEDULER -> lease.ioOwner?.scheduler !== tserver.api.schedule.PluginScheduler.Unsupported
                    HostCapability.STORAGE -> lease.ioOwner != null && nativeServices?.hasStorage(descriptor) == true
                    HostCapability.POLICIES -> policyRuntime != null
                    HostCapability.AUTOMATIC_END_PROTECTION, HostCapability.AUTOMATIC_END_INTENTS -> policyRuntime != null
                    HostCapability.CONNECTION_ADMISSION -> this@RoomCompositionPluginHost.connectionAdmission?.supported == true
                    HostCapability.COMMANDS -> base.commands !== PluginCommands.Unsupported
                    HostCapability.MESSAGES -> base.messages !== PluginMessages.Unsupported
                    HostCapability.EVENTS -> base.events !== PluginEvents.Unsupported
                    HostCapability.ANNOUNCEMENTS -> base.announcements !== PluginAnnouncements.Unsupported
                    HostCapability.GAMEPLAY -> base.gameplay !== tserver.api.gameplay.PluginGameplay.Unsupported
                    HostCapability.UNIT_OPERATIONS -> base.unitOperations !== tserver.api.gameplay.PluginUnitOperations.Unsupported
                    HostCapability.SERVICES -> serviceRegistry !== tserver.api.service.PluginServiceRegistry.Unsupported
                    HostCapability.RESOURCES -> true
                    HostCapability.ROOM_CONTEXT, HostCapability.ROOM_CAPABILITIES, HostCapability.ROOM_VIEW -> true
                    HostCapability.ROOM_AUTOMATION -> base.roomAutomation !== PluginRoomAutomation.Unsupported
                    HostCapability.APPLICATION_CONTEXT, HostCapability.WEB, HostCapability.SERVER -> false
                }
                override val services: tserver.api.service.PluginServiceRegistry = serviceRegistry
                override val connectionAdmission: tserver.api.policy.PluginConnectionAdmission =
                    this@RoomCompositionPluginHost.connectionAdmission?.forOwner(descriptor.id) { lease.active } ?: tserver.api.policy.PluginConnectionAdmission.Unsupported
                override val policies: tserver.api.policy.PluginPolicies =
                    policyRuntime?.forOwner(descriptor.id) { lease.active } ?: tserver.api.policy.PluginPolicies.Unsupported
                override val automaticEndProtection: tserver.api.policy.AutomaticEndProtectionRegistry =
                    policyRuntime?.forOwnerProtection(descriptor.id) { lease.active }
                        ?: tserver.api.policy.AutomaticEndProtectionRegistry.Unsupported
                override val automaticEndIntents: tserver.api.policy.AutomaticEndIntents =
                    policyRuntime?.forOwnerIntents(descriptor.id) { lease.active } ?: tserver.api.policy.AutomaticEndIntents.Unsupported
                override val roomCapabilities: PluginRoomCapabilities = capabilities
                override val resources: PluginResources = scopedResources
                override val io: tserver.api.io.PluginIo get() = lease.ioOwner ?: tserver.api.io.PluginIo.Unsupported
                override val scheduler: tserver.api.schedule.PluginScheduler get() = lease.ioOwner?.scheduler ?: tserver.api.schedule.PluginScheduler.Unsupported
                override val storage: tserver.api.storage.PluginStorage get() =
                    lease.ioOwner?.let { nativeServices?.storage(descriptor, it) } ?: tserver.api.storage.PluginStorage.Unsupported
            }
            lease.enableAttempted = true
            invokePlugin { timing.measure("plugin ${descriptor.id} onEnable") { lease.plugin.onEnable(context) } }
            check(lease.active) { "Plugin was revoked during activation" }
            lease.enabled = true
            catalog.diagnostics.enabled(descriptor)
        } catch (error: Throwable) {
            policyRuntime?.revokeOwner(descriptor.id)
            connectionAdmission?.revokeOwner(descriptor.id)
            nativeServices?.revokeOwner(descriptor.id)
            lease.active = false
            val cause = pluginFailureCause(error)
            catalog.diagnostics.failed(descriptor, error)
            // 必需性按选中组件图判定：本房未选中其组件的插件失败只记录诊断。
            if (isFatalPluginError(cause) || cause is InterruptedException || descriptor.id in required || descriptor.id in plan.owners) throw cause
            logger.log(Level.WARNING, "Plugin activation failed: ${descriptor.id}", error)
        }
    }

    /** 先停止业务，再经 RoomHost 确认组件全部释放，最后才释放提供者与加载器。 */
    override fun close() {
        checkThread()
        if (state == State.CLOSED) return
        check(callbackDepth == 0) { "Cannot reenter room plugin shutdown from a plugin callback" }
        state = State.CLOSING
        loaded.forEach { it.active = false }
        var failure: Throwable? = null
        fun remember(error: Throwable) {
            val cause = pluginFailureCause(error)
            if (cause is InterruptedException) Thread.currentThread().interrupt()
            val previous = failure
            if (previous == null) failure = cause
            else if (previous !== cause) {
                if (isFatalPluginError(cause) && !isFatalPluginError(previous)) {
                    cause.addSuppressed(previous); failure = cause
                } else previous.addSuppressed(cause)
            }
        }
        for (lease in loaded.asReversed()) {
            catalog.diagnostics.closing(lease.descriptor)
            if (lease.enableAttempted && !lease.disableCalled) {
                lease.disableCalled = true
                try { invokePlugin { timing.measure("plugin ${lease.descriptor.id} onDisable") { lease.plugin.onDisable() } } }
                catch (error: Throwable) { remember(error) }
            }
            try { lease.ioOwner?.close() } catch (error: Throwable) { remember(error) }
            try { lease.resources.close() } catch (error: Throwable) { remember(error) }
        }
        // 资源仍有待重试项时不能物理释放它依赖的组件或 ClassLoader。
        if (loaded.any { !it.resources.isEmpty() }) throw failure ?: IllegalStateException("Plugin resources are not released")
        failure?.takeIf(::isFatalPluginError)?.let { throw it }
        try {
            val result = roomHost?.shutdown()
            check(result == null || result is RoomResult.Value) { "Room component cleanup is not confirmed" }
        } catch (error: Throwable) {
            remember(error)
            throw requireNotNull(failure) // 保留全部加载器、贡献者和宿主供显式 close 重试。
        }
        for (lease in loaded.asReversed().toList()) {
            try {
                lease.contribution?.close()
                lease.contribution = null
                lease.loader.close()
                loaded.remove(lease)
                catalog.diagnostics.closing(lease.descriptor, complete = true)
            } catch (error: Throwable) { remember(error) }
        }
        for (loader in unclaimedLoaders.toList()) {
            try { loader.close(); unclaimedLoaders.remove(loader) } catch (error: Throwable) { remember(error) }
        }
        try { if (loaded.isEmpty() && unclaimedLoaders.isEmpty()) builder.close() } catch (error: Throwable) { remember(error) }
        if (loaded.isEmpty() && unclaimedLoaders.isEmpty() && failure == null) state = State.CLOSED
        failure?.let { throw it }
    }

    private fun cleanupAfterOpenFailure(primary: Throwable? = null) {
        try { close() } catch (cleanup: Throwable) {
            val cleanupCause = pluginFailureCause(cleanup)
            if (isFatalPluginError(cleanupCause) && primary?.let(::isFatalPluginError) != true) {
                if (primary != null && primary !== cleanupCause) cleanupCause.addSuppressed(primary)
                throw cleanupCause
            }
            if (primary != null) {
                if (cleanup !== primary) primary.addSuppressed(cleanup)
            } else logger.log(Level.WARNING, "Room open failed and cleanup requires an explicit retry", cleanup)
        }
    }

    private fun <T> invokePlugin(action: () -> T): T {
        callbackDepth++
        return try { action() } finally { callbackDepth-- }
    }

    private fun checkThread() { check(Thread.currentThread() === ownerThread) { "Room plugin lifecycle requires its owner thread" } }

    private class Lease(
        val descriptor: PluginDescriptor,
        val plugin: Plugin,
        val loader: URLClassLoader,
        val grants: RoomPluginGrants,
    ) {
        var active = true
        var enabled = false
        var enableAttempted = false
        var disableCalled = false
        val resources = PluginResourceScope()
        var contribution: AutoCloseable? = null
        var ioOwner: tserver.runtime.io.PluginIoRuntime.Owner? = null
    }
}
