package tserver.runtime.plugin

import tserver.api.application.ServerView
import tserver.api.web.PluginWeb
import tserver.runtime.message.MessageGrants
import java.nio.file.Path

enum class PluginLifecycle { ROOM, APPLICATION }

data class PluginDescriptor(
    val file: Path,
    val id: String,
    /** 单段网页入口；未配置时等于插件 ID。 */
    val webPath: String,
    val name: String,
    val author: String,
    val version: String,
    val main: String,
    val lifecycle: PluginLifecycle,
    val messageAccess: MessageGrants,
    val serverAccess: Set<String>,
    val storageNamespace: String? = null,
    val storageMigrations: String? = null,
    val storageImport: String? = null,
    /** 只有在 `mods.enabled` 中同时启用的 Mod；缺依赖时整个插件保持停用。 */
    val requiredMods: Set<String> = emptySet(),
    /** 组合式房间的能力依赖；声明与宿主授权分别校验。 */
    val requiredRoomCapabilities: Set<tserver.room.RoomCapabilityId> = emptySet(),
    val optionalRoomCapabilities: Set<tserver.room.RoomCapabilityId> = emptySet(),
    val contributesRoomComponents: Boolean = false,
    /** 公共宿主能力需求；声明不是调用授权。 */
    val requiredHostCapabilities: Set<tserver.api.HostCapability> = emptySet(),
    val apiVersion: Int = tserver.api.PluginApiLevel.CURRENT,
    val roomSpecMetadata: RoomPluginMetadata = RoomPluginMetadata(),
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
