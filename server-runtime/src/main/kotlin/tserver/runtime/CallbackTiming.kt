package tserver.runtime

import java.util.logging.Logger

/**
 * 记录串行回调/编排的耗时；不跨线程执行或强制中断业务。每个监视器最多每 30 秒告警一次。
 * 永不返回的可信插件仍能阻塞宿主，须由插件遵守后台 IO 契约，不能把此告警当作硬超时。
 */
class CallbackTiming(
    private val logger: Logger,
    private val nanoTime: () -> Long = System::nanoTime,
    private val thresholdNanos: Long = 100_000_000L,
    private val warningIntervalNanos: Long = 30_000_000_000L,
) {
    init { require(thresholdNanos > 0 && warningIntervalNanos > 0) }
    private var lastWarning: Long? = null

    fun <T> measure(operation: String, action: () -> T): T {
        val started = nanoTime()
        try {
            return action()
        } finally {
            val now = nanoTime()
            val elapsed = now - started
            if (elapsed >= thresholdNanos &&
                (lastWarning == null || now - requireNotNull(lastWarning) >= warningIntervalNanos)) {
                lastWarning = now
                logger.warning("宿主串行操作耗时过长：$operation，${elapsed / 1_000_000} ms；请将阻塞 IO 移至后台，结果回投宿主线程")
            }
        }
    }
}
