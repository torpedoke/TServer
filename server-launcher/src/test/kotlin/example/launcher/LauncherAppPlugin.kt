package example.launcher

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext
import tserver.api.web.WebAccess
import tserver.api.web.WebResponse
import tserver.api.web.get

/**
 * 打包进独立测试 jar 的应用插件 fixture。
 *
 * 跨加载器只能用系统属性把观察结果交回测试；这里只登记一条受保护路由和一个资源挂载，
 * 不启动线程、不接触官方对象。
 */
class LauncherAppPlugin : ApplicationPlugin {
    override fun onEnable(context: ApplicationPluginContext) {
        bump(ENABLED_COUNT)
        context.web.get(PING_PATH, WebAccess.Permission("server.read")) { WebResponse.text("pong") }
        context.web.assets("/", "panel/", WebAccess.Public)
        context.resources.own(ProbeResource())
        @Suppress("UNCHECKED_CAST")
        val probe = System.getProperties()[ENABLE_PROBE] as? java.util.function.BiConsumer<ApplicationPluginContext, ClassLoader>
        probe?.accept(context, javaClass.classLoader)
    }

    override fun onDisable() {
        bump(DISABLED_COUNT)
    }

    private fun bump(key: String) {
        System.setProperty(key, ((System.getProperty(key)?.toIntOrNull() ?: 0) + 1).toString())
    }

    /** 可选地在首次关闭时失败，用于验证宿主清理失败后的重试。 */
    private class ProbeResource : AutoCloseable {
        private var attempts = 0

        override fun close() {
            attempts += 1
            System.setProperty(RESOURCE_ATTEMPTS, attempts.toString())
            if (System.getProperty(FATAL_RESOURCE_CLOSE) == "true") {
                throw OutOfMemoryError("测试资源致命关闭错误")
            }
            if (System.getProperty(FAIL_RESOURCE_CLOSE) == "true" && attempts == 1) {
                throw IllegalStateException("测试资源首次关闭失败")
            }
            System.setProperty(RESOURCE_CLOSED, "true")
        }
    }

    companion object {
        const val ID = "launcher-test-app"
        const val ENABLE_PROBE = "tserver.test.launcher.enableProbe"
        const val PING_PATH = "/ping"
        const val ENABLED_COUNT = "tserver.test.launcher.pluginEnabled"
        const val DISABLED_COUNT = "tserver.test.launcher.pluginDisabled"
        const val RESOURCE_ATTEMPTS = "tserver.test.launcher.resourceAttempts"
        const val RESOURCE_CLOSED = "tserver.test.launcher.resourceClosed"
        const val FAIL_RESOURCE_CLOSE = "tserver.test.launcher.failResourceClose"
        const val FATAL_RESOURCE_CLOSE = "tserver.test.launcher.fatalResourceClose"
    }
}
