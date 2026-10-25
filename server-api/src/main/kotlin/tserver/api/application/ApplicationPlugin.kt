package tserver.api.application

import tserver.api.Registration
import tserver.api.web.PluginWeb
import java.nio.file.Path
import java.util.logging.Logger

/**
 * 应用级插件契约草案：与房间级 Plugin 分开，关房不触发 onDisable。
 * 当前加载器尚未接入此入口；不能仅在描述文件中声明后就认为能够加载。
 */
interface ApplicationPlugin {
    fun onEnable(context: ApplicationPluginContext)
    fun onDisable() {}
}

interface ApplicationPluginContext {
    val pluginId: String
    val dataDirectory: Path
    val logger: Logger
    val web: PluginWeb
    val server: ServerView
    val resources: PluginResources
}

/**
 * 路由由宿主自动登记；额外资源可转交当前启用租约，关闭时逆序回收。
 * 关闭失败后会保留引用供显式重试；资源应支持重试，失败不代表尚未产生关闭副作用。
 */
interface PluginResources {
    /** 关闭后的租约必须拒绝接管；所有权仅在本方法正常返回后转移。 */
    fun own(resource: AutoCloseable): Registration
}
