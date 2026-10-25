package example.plugin

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext

/**
 * 静态初始化抛出普通断言错误的应用插件 fixture。
 * 反射加载会把它包进 `ExceptionInInitializerError`；宿主要解包后仍按普通插件失败隔离。
 */
class ApplicationStaticInitPlugin : ApplicationPlugin {
    override fun onEnable(context: ApplicationPluginContext) {
        System.setProperty(LOADED, "true")
    }

    companion object {
        const val LOADED = "tserver.test.staticInit.loaded"

        init {
            if (System.getProperty(FAIL) == "true") throw AssertionError("测试静态初始化断言失败")
        }

        const val FAIL = "tserver.test.staticInit.fail"
    }
}
