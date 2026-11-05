package tserver.api

/**
 * API 6/7 兼容入口；新插件使用 presentation 的命名呈现槽位。
 * 旧插件成功接管后负责输出返厅文案，宿主始终保留返厅执行权。
 * 同一房间只允许一个提供者；关闭注册、启用失败或插件停用后恢复官方提示。
 */
fun interface PluginAnnouncements {
    @Deprecated("Use PluginContext.presentation with an explicitly selected return_to_lobby provider")
    fun claimReturnAnnouncements(): Registration

    companion object {
        val Unsupported: PluginAnnouncements = PluginAnnouncements {
            throw UnsupportedCapabilityException(HostCapability.ANNOUNCEMENTS)
        }
    }
}
