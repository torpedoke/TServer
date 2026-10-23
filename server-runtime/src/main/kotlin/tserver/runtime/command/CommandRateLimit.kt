package tserver.runtime.command

/** 有界的按来源固定窗口限流；时钟为单调纳秒。来源表满且无过期项时拒绝新来源。 */
class CommandRateLimit(
    private val requests: Int = 8,
    private val windowNanos: Long = 1_000_000_000L,
    private val maxSources: Int = 1024,
    private val nanoTime: () -> Long = System::nanoTime,
) : CommandAdmissionPolicy {
    private data class Window(val start: Long, var count: Int)
    private val windows = mutableMapOf<String, Window>()
    init { require(requests > 0 && windowNanos > 0 && maxSources > 0) }

    @Synchronized
    override fun allows(source: CommandSource): Boolean {
        val now = nanoTime()
        val current = windows[source.key]
        if (current != null && now - current.start < windowNanos) {
            if (current.count >= requests) return false
            current.count++
            return true
        }
        if (current == null && windows.size >= maxSources) {
            windows.entries.removeAll { now - it.value.start >= windowNanos }
            if (windows.size >= maxSources) return false
        }
        windows[source.key] = Window(now, 1)
        return true
    }
}
