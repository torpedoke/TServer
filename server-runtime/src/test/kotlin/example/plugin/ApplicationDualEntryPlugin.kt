package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext

/**
 * 同时实现房间与应用两种入口的 fixture。
 * 共享目录必须按 `lifecycle` 而不是“实现了哪个接口”选择宿主。
 */
class ApplicationDualEntryPlugin : Plugin, ApplicationPlugin {
    override fun onEnable(context: PluginContext) {
        System.setProperty(ROOM_ENABLED, "true")
    }

    override fun onEnable(context: ApplicationPluginContext) {
        System.setProperty(APP_ENABLED, "true")
    }

    override fun onDisable() {
        System.setProperty(DISABLED, "true")
    }

    companion object {
        const val ROOM_ENABLED = "tserver.test.dual.roomEnabled"
        const val APP_ENABLED = "tserver.test.dual.appEnabled"
        const val DISABLED = "tserver.test.dual.disabled"
    }
}
