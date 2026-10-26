package tserver.runtime.gameplay

/** 有界滑动窗口；由会话级与每插件租约分别持有，使用单调时钟而非游戏tick。 */
internal class UnitQueryRateLimiter(private val limit: Int, private val clock: () -> Long = System::nanoTime) {
    private val times = ArrayDeque<Long>()
    init { require(limit > 0) }
    @Synchronized fun acquire(): Boolean {
        val now = clock()
        while (times.isNotEmpty() && now - times.first() >= 1_000_000_000L) times.removeFirst()
        if (times.size >= limit) return false
        times.addLast(now)
        return true
    }
}
