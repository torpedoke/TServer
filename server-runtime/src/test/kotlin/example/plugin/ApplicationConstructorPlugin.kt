package example.plugin

import tserver.api.application.ApplicationPlugin
import tserver.api.application.ApplicationPluginContext

/**
 * 构造器抛出 JVM 致命错误的应用插件 fixture。
 * `Constructor.newInstance` 会把它包进 `InvocationTargetException`；
 * 宿主须解包后继续传播，不能当成普通插件启用失败。
 */
class ApplicationConstructorPlugin : ApplicationPlugin {
    init {
        if (System.getProperty(FATAL) == "true") throw StackOverflowError("测试构造器致命错误")
    }

    override fun onEnable(context: ApplicationPluginContext) = Unit

    companion object {
        const val FATAL = "tserver.test.constructor.fatal"
    }
}
