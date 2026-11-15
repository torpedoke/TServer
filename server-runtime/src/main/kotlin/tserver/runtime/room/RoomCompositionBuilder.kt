package tserver.runtime.room

import tserver.api.Registration
import tserver.api.room.RoomComponentContributor
import tserver.api.room.RoomComponentDefinition
import tserver.api.room.RoomComponentFactory
import tserver.room.RoomCapabilityId
import tserver.room.RoomComponentId
import tserver.room.RoomTypeId

/**
 * 可信宿主的装配入口；不能通过网络或普通插件上下文取得。
 * 本对象只管理注册/访问租约，不拥有组件实例或插件加载器。调用方必须先由 RoomHost
 * 确认所有相关实例已关闭，再释放贡献者及其加载器；清理未确认时必须保留它们。
 */
class RoomCompositionBuilder(maxComponents: Int = 256, maxPerPlugin: Int = 32) : AutoCloseable {
    private val thread = RoomThread()
    private val registry = RoomComponentRegistry(maxComponents, maxPerPlugin)
    private val registrations = mutableListOf<AutoCloseable>()
    private val plans = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<RoomAssemblyPlan, Boolean>())
    private var closed = false

    /** launcher/runtime 安装自带适配器；插件使用受限 contributor 入口。 */
    fun registerHostComponent(definition: RoomComponentDefinition, factory: RoomComponentFactory): Registration {
        thread.check(); check(!closed) { "Room composition builder is closed" }
        val registration = registry.registerBuiltin(definition, factory)
        registrations += registration
        return registration
    }

    /** owner、授予与原插件租约必须由宿主确定，不能从网络请求或插件参数认领。 */
    fun registerContributor(
        owner: String,
        contributor: RoomComponentContributor,
        grantedProvides: Set<RoomCapabilityId>,
        pluginActive: () -> Boolean,
    ): AutoCloseable {
        thread.check(); check(!closed) { "Room composition builder is closed" }
        check(pluginActive()) { "Plugin lease is inactive" }
        val lease = RoomComponentContributorLease(registry, owner, grantedProvides, contributor, pluginActive)
        registrations += lease
        return lease
    }

    /** Explicit consume grants also guard privileged component dependencies, not only plugin lookups. */
    fun registerContributorWithGrants(
        owner: String,
        contributor: RoomComponentContributor,
        grantedProvides: Set<RoomCapabilityId>,
        grantedConsumes: Set<RoomCapabilityId>,
        pluginActive: () -> Boolean,
    ): AutoCloseable {
        thread.check(); check(!closed && pluginActive()) { "Plugin lease is inactive" }
        val lease = RoomComponentContributorLease(registry, owner, grantedProvides, contributor, pluginActive, grantedConsumes)
        registrations += lease
        return lease
    }

    /** 宿主为指定租约签发视图；声明、授权和 RoomRef 均从宿主上下文获取。 */
    fun capabilitiesForPlugin(
        room: ComposedRoom,
        expected: tserver.room.RoomRef,
        declared: Set<RoomCapabilityId>,
        granted: Set<RoomCapabilityId>,
        pluginActive: () -> Boolean,
    ): tserver.api.room.PluginRoomCapabilities {
        thread.check(); check(!closed) { "Room composition builder is closed" }
        require(room.plan in plans) { "Room plan belongs to another composition builder" }
        return room.pluginAccess(expected, declared, granted) { !closed && pluginActive() }
    }

    fun plan(
        type: RoomTypeId,
        components: Set<RoomComponentId> = emptySet(),
        includeDefaults: Boolean = true,
        excludedDefaults: Set<RoomComponentId> = emptySet(),
    ): RoomAssemblyPlan {
        thread.check(); check(!closed) { "Room composition builder is closed" }
        return RoomAssemblyPlanner(registry).plan(type, components, includeDefaults, excludedDefaults).also { plans += it }
    }

    override fun close() {
        thread.check()
        closed = true
        var failure: Exception? = null
        for (registration in registrations.asReversed().toList()) {
            try { registration.close(); registrations.remove(registration) }
            catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
}
