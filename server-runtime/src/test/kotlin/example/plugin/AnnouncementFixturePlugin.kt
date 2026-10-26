package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext

/** 使用非内置 ID，验证能力登记与插件名称无关。 */
class AnnouncementFixturePlugin : Plugin {
    override fun onEnable(context: PluginContext) {
        context.announcements.claimReturnAnnouncements()
        if (System.getProperty(FAIL) == "true") error("failure after claiming announcements")
    }

    override fun onDisable() {
        System.setProperty(DISABLE_STATE, System.getProperty(MANAGED, "unknown"))
    }

    companion object {
        const val FAIL = "tserver.test.failAnnouncementPlugin"
        const val MANAGED = "tserver.test.announcementManaged"
        const val DISABLE_STATE = "tserver.test.announcementAtDisable"
    }
}
