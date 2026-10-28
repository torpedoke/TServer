package tserver.web.transport

/**
 * JDK 自带 HttpServer 在进入 handler 前解析请求头和请求行，单靠 handler 内的
 * requestTimeout 无法限制慢头/慢请求行。这里只补“未显式设置”的 JVM 属性。
 *
 * 重要：这些属性是 **process-wide**，JDK 在 `sun.net.httpserver.ServerConfig`
 * 首次初始化时读取一次；因此只有在进程内第一次 `HttpServer.create` 之前设置才生效，
 * 显式 `-D` 值优先且不会被覆盖。不通过反射访问内部类。
 *
 * 单位说明：本机 JDK 21.0.9 的 `ServerImpl.getTimeMillis` 会把 `getMaxReqTime`
 * 的原值乘以 1000，所以 `maxReqTime`/`maxRspTime` 在该版本按**秒**解释。
 */
object JvmHttpDefaults {
    private var applied = false
    private val defaults = listOf(
        "jdk.httpserver.maxConnections" to "128",
        "sun.net.httpserver.maxReqHeaders" to "64",
        "sun.net.httpserver.maxReqHeaderSize" to "16384",
        // 错误请求 close 时不自动 drain，避免慢正文把关闭流程拖住。
        "sun.net.httpserver.drainAmount" to "0",
        "sun.net.httpserver.maxReqTime" to "30",
        "sun.net.httpserver.maxRspTime" to "30",
    )

    /**
     * 整个初始化在同一把锁内完成，结束后才标记 applied：
     * 否则另一个线程可能在属性只设置了一半时就 `HttpServer.create`，
     * 让 `ServerConfig` 用部分默认值完成一次性初始化。
     */
    @Synchronized
    fun applyOnce() {
        if (applied) return
        for ((name, value) in defaults) {
            if (System.getProperty(name) == null) System.setProperty(name, value)
        }
        applied = true
    }
}
