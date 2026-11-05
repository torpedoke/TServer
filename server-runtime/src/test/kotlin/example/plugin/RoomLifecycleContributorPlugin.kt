package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.room.*
import tserver.room.RoomComponentId

class RoomLifecycleContributorPlugin : Plugin, RoomComponentContributor {
    override fun registerRoomComponents(registrar: PluginRoomComponentRegistrar) {
        listOf("first", "second").forEach { name ->
            registrar.register(RoomComponentDefinition(RoomComponentId("probe." + name), emptySet()), RoomComponentFactory {
                error("Factories must never start after a quota failure")
            })
        }
    }
    override fun onEnable(context: PluginContext) { error("Over-budget contributor must never enable") }
}
