package tserver.api

/**
 * 返厅提示接管。与事件订阅分开：成功注册后由插件负责输出返厅文案，宿主保留返厅执行权。
 * 同一房间只允许一个提供者；关闭注册、启用失败或插件停用后恢复官方提示。
 */
fun interface PluginAnnouncements {
    fun claimReturnAnnouncements(): Registration

    companion object {
        val Unsupported: PluginAnnouncements = PluginAnnouncements {
            throw UnsupportedCapabilityException(HostCapability.ANNOUNCEMENTS)
        }
    }
}
