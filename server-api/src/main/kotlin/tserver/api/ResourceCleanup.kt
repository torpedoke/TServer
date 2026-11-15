package tserver.api

/** 只执行调用者给定的清理顺序，不获得资源所有权，不自动重复关闭。 */
object ResourceCleanup {
    /**
     * 快照资源列表后逐个 close；普通失败不阻断后续项，结束时通过 suppressed 汇总抛出。
     * 需要逆序时由调用者传入 asReversed()。集合枚举失败时尚未开始 close。
     * 中断在整轮结束后恢复；VirtualMachineError/ThreadDeath 立即传播，不作为普通清理错误吞掉。
     */
    @JvmStatic
    fun closeAll(resources: Iterable<AutoCloseable>) {
        val snapshot = resources.toList()
        var failure: IllegalStateException? = null
        var interrupted = false
        try {
            for (resource in snapshot) {
                try {
                    resource.close()
                } catch (error: Throwable) {
                    if (error is VirtualMachineError || error is ThreadDeath) throw error
                    if (error is InterruptedException) interrupted = true
                    val aggregate = failure ?: IllegalStateException("One or more resources failed to close").also { failure = it }
                    aggregate.addSuppressed(error)
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
        failure?.let { throw it }
    }
}
