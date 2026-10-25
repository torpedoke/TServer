package example.plugin

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext

/** 记录应用插件加载器能看到哪些宿主命名空间，用于验证 ApiParent 隔离。 */
class ApplicationProbePlugin : ApplicationPlugin {
    override fun onEnable(context: ApplicationPluginContext) {
        val loader = javaClass.classLoader
        val api = load(loader, "tserver.api.application.ApplicationPlugin")
        System.setProperty(API_VISIBLE, (api != null).toString())
        // 公共 API 必须来自父加载器，而不是插件 jar 自带副本。
        System.setProperty(API_FROM_PARENT, (api != null && api.classLoader !== loader).toString())
        System.setProperty(WEB_API_VISIBLE, canLoad(loader, "tserver.api.web.PluginWeb").toString())
        System.setProperty(RUNTIME_VISIBLE, canLoad(loader, "tserver.runtime.plugin.PluginCatalog").toString())
        System.setProperty(
            RUNTIME_APPLICATION_VISIBLE,
            canLoad(loader, "tserver.runtime.application.PluginResourceScope").toString(),
        )
        System.setProperty(GAME_VISIBLE, canLoad(loader, "tserver.game.GameSession").toString())
    }

    private fun load(loader: ClassLoader, name: String): Class<*>? =
        try {
            Class.forName(name, false, loader)
        } catch (error: ClassNotFoundException) {
            null
        }

    private fun canLoad(loader: ClassLoader, name: String): Boolean =
        load(loader, name) != null

    companion object {
        const val API_VISIBLE = "tserver.test.probe.apiVisible"
        const val API_FROM_PARENT = "tserver.test.probe.apiFromParent"
        const val WEB_API_VISIBLE = "tserver.test.probe.webApiVisible"
        const val RUNTIME_VISIBLE = "tserver.test.probe.runtimeVisible"
        const val RUNTIME_APPLICATION_VISIBLE = "tserver.test.probe.runtimeApplicationVisible"
        const val GAME_VISIBLE = "tserver.test.probe.gameVisible"
    }
}
