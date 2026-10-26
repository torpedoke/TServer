package tserver.runtime.notification

import tserver.api.Registration

/** 会话线程独占接管；注册按对象身份释放，过期的 close 不能撤销新的提供者。 */
internal class ReturnAnnouncementRegistry(private val changed: (Boolean) -> Unit) {
    private val ownerThread = Thread.currentThread()
    private var claim: Any? = null

    @Synchronized
    fun claim(): Registration {
        check(Thread.currentThread() === ownerThread) { "返厅提示接管必须在宿主线程注册" }
        check(claim == null) { "已有插件接管返厅提示" }
        val token = Any()
        claim = token
        try {
            changed(true)
        } catch (error: Throwable) {
            claim = null
            try { changed(false) } catch (cleanup: Throwable) {
                if (cleanup !== error) error.addSuppressed(cleanup)
            }
            throw error
        }
        return Registration {
            // shutdown hook 在入口锁下也可撤销；不得要求清理线程就是注册线程。
            synchronized(this) {
                if (claim === token) {
                    changed(false)
                    claim = null
                }
            }
        }
    }
}
