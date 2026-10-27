package tserver.api.application

enum class PluginState { DISCOVERED, DISABLED, ENABLED, FAILED, DRAINING, CLOSED }
/** 脱敏后的可查询状态。file 只包含文件名，detail 不包含插件异常原文。 */
data class PluginHealth(
    val id: String?,
    val file: String,
    val lifecycle: String?,
    val state: PluginState,
    val code: String,
    val detail: String,
)
