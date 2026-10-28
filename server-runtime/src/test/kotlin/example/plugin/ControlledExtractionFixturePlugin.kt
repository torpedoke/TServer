package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.plugins.extraction.room.ExtractionRoomPlugin

/** 仅打入测试 JAR：用受控时钟驱动真实插件，不改生产构造器或等待真实一分钟。 */
class ControlledExtractionFixturePlugin : Plugin {
    private val delegate = ExtractionRoomPlugin()
    override fun onEnable(context: PluginContext) {
        val clock: () -> Long = { System.getProperty("tserver.test.extraction.clock", "0").toLong() }
        ExtractionRoomPlugin::class.java.getDeclaredField("timeSource").apply { isAccessible = true }.set(delegate, clock)
        delegate.onEnable(context)
    }
    override fun onDisable() = delegate.onDisable()
}
