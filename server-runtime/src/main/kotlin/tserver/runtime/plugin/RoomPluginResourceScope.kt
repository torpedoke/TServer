package tserver.runtime.plugin

import tserver.api.Registration
import tserver.api.application.PluginResources
import tserver.runtime.application.PluginResourceScope
import java.util.IdentityHashMap

/** One budget spans ordinary registrations and the early announcement cleanup scope. */
internal class RoomPluginResourceBudget(private val maximum: Int) {
    private val held = IdentityHashMap<AutoCloseable, Unit>()
    init { require(maximum > 0) }
    @Synchronized fun claim(resource: AutoCloseable) {
        require(!held.containsKey(resource)) { "Resource already belongs to this plugin lease" }
        check(held.size < maximum) { "Plugin resource quota exceeded" }
        held[resource] = Unit
    }
    @Synchronized fun release(resource: AutoCloseable) { held.remove(resource) }
}

internal class RoomPluginResourceScope(private val budget: RoomPluginResourceBudget) : PluginResources, AutoCloseable {
    private val resources = PluginResourceScope()
    override fun own(resource: AutoCloseable): Registration {
        budget.claim(resource)
        return try {
            resources.own(AutoCloseable {
                resource.close()
                budget.release(resource)
            })
        } catch (error: Throwable) {
            budget.release(resource)
            throw error
        }
    }
    override fun close() = resources.close()
    fun isEmpty(): Boolean = resources.isEmpty()
}
