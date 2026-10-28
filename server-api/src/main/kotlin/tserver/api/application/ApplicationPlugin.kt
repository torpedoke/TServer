package tserver.api.application

import tserver.api.Registration
import tserver.api.service.PluginServiceRegistry
import tserver.api.web.PluginWeb
import java.nio.file.Path
import java.util.logging.Logger

/**
 * 应用级插件契约：描述文件声明 lifecycle=application，与房间级 Plugin 分开。
 * 应用启动时启用，关房不触发 onDisable；HTTP 是否监听由宿主配置独立控制。
 */
interface ApplicationPlugin {
    /** 编排线程短回调；禁止在此等待阻塞 IO 或后台任务完成。 */
    fun onEnable(context: ApplicationPluginContext)
    fun onDisable() {}
}

interface ApplicationPluginContext {
    val scheduler: tserver.api.schedule.PluginScheduler get() = tserver.api.schedule.PluginScheduler.Unsupported
    val io: tserver.api.io.PluginIo get() = tserver.api.io.PluginIo.Unsupported
    val storage: tserver.api.storage.PluginStorage get() = tserver.api.storage.PluginStorage.Unsupported
    /** 应用租约内可发布和发现官方服务；所有发布随本租约撤销。 */
    val services: PluginServiceRegistry get() = PluginServiceRegistry.Unsupported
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
