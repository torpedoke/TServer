package tserver.runtime.room

import tserver.api.Registration
import tserver.api.room.PluginRoomComponentRegistrar
import tserver.api.room.RoomComponentContributor
import tserver.api.room.RoomComponentDefinition
import tserver.api.room.RoomComponentFactory
import tserver.room.RoomCapabilityId

/** 宿主在装配阶段持有的插件租约；关闭先撤销再清理全部注册。 */
internal class RoomComponentContributorLease(
    registry: RoomComponentRegistry,
    owner: String,
    grants: Set<RoomCapabilityId>,
    contributor: RoomComponentContributor,
    private val parentActive: () -> Boolean = { true },
    consumeGrants: Set<RoomCapabilityId> = emptySet(),
) : AutoCloseable {
    private val thread = RoomThread()
    private var active = true
    private var acceptingRegistrations = true
    private val registrations = mutableListOf<Registration>()

    private fun leaseActive(): Boolean {
        thread.check()
        if (active && !parentActive()) active = false
        return active
    }

    private val registrar = registry.pluginRegistrar(owner, ::leaseActive, grants, consumeGrants)

    init {
        try {
            contributor.registerRoomComponents(object : PluginRoomComponentRegistrar {
                override fun register(definition: RoomComponentDefinition, factory: RoomComponentFactory): Registration {
                    thread.check()
                    check(acceptingRegistrations && leaseActive()) { "Plugin assembly registration is closed" }
                    val registration = registrar.register(definition, factory)
                    registrations += registration
                    return registration
                }
            })
        } catch (error: Throwable) {
            try { close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        } finally {
            // registrar 仅在同步回调中可写，组件租约则延续到显式撤销。
            acceptingRegistrations = false
        }
    }

    override fun close() {
        thread.check()
        active = false
        acceptingRegistrations = false
        var failure: Throwable? = null
        for (registration in registrations.asReversed().toList()) {
            try {
                registration.close()
                registrations.remove(registration)
            } catch (error: Throwable) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
}
