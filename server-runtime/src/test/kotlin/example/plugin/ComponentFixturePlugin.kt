package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.room.*
import tserver.room.RoomCapabilityId
import tserver.room.RoomComponentId
import tserver.room.RoomRef

/** 独立加载器 fixture；只依赖宿主公共 API。 */
class ComponentFixturePlugin : Plugin, RoomComponentContributor {
    override fun onEnable(context: PluginContext) {}

    override fun registerRoomComponents(registrar: PluginRoomComponentRegistrar) {
        val key = RoomCapabilityKey(RoomCapabilityId("fixture.text"), Runnable::class.java)
        registrar.register(RoomComponentDefinition(RoomComponentId("example.text"), setOf(key)), object : RoomComponentFactory {
            override fun create(room: RoomRef): RoomComponent = object : RoomComponent {
                override fun start(context: RoomComponentContext) { context.publish(key, Runnable { System.setProperty("fixture.component.called", "yes") }) }
                override fun close(context: RoomCleanupContext) {}
            }
        })
    }
}
