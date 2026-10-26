package tserver.runtime.plugin

import tserver.api.application.ServerView
import tserver.api.web.PluginWeb
import tserver.runtime.message.MessageGrants
import java.nio.file.Path

enum class PluginLifecycle { ROOM, APPLICATION }

data class PluginDescriptor(
    val file: Path,
    val id: String,
    val name: String,
    val author: String,
    val version: String,
    val main: String,
    val lifecycle: PluginLifecycle,
    val messageAccess: MessageGrants,
    val serverAccess: Set<String>,
    /** 插件声明的宿主 API 版本；1 为旧契约，2 起可使用 IO/storage 默认能力。 */
    val apiVersion: Int = 1,
)

/** 只读取当前插件 jar 中的精确条目；实现必须先限长再读取，不借用父加载器资源。 */
fun interface PluginAssets {
    fun read(resourceName: String, maxBytes: Int): ByteArray?
}

interface ApplicationPluginServices : AutoCloseable {
    val web: PluginWeb
    val server: ServerView
    /** 先撤销路由与操作能力；资源清理允许失败后再次调用。 */
    override fun close()
}

fun interface ApplicationPluginServiceFactory {
    fun create(descriptor: PluginDescriptor, assets: PluginAssets, active: () -> Boolean): ApplicationPluginServices
}
