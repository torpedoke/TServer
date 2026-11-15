package tserver.headless.official115

internal data class Official115QueryLimits(
    val scannedObjects: Int = 32768,
    val memoryEntries: Int = 8192,
    val tags: Int = 8192,
    val actions: Int = 8192,
    val outputBytes: Int = 4 * 1024 * 1024,
    val elapsedNanos: Long = 20_000_000,
    val resourceEntries: Int = 8192,
) {
    init { require(scannedObjects > 0 && memoryEntries > 0 && tags > 0 && actions > 0 && outputBytes > 0 && elapsedNanos > 0 && resourceEntries > 0) }
}

internal class Official115QueryBudgetExceeded : RuntimeException(null, null, false, false)

/** 游戏线程上的协作预算，不强杀官方调用；全部耗时由单调时钟计量。 */
internal class Official115QueryBudget(
    private val limits: Official115QueryLimits = Official115QueryLimits(),
    private val clock: () -> Long = System::nanoTime,
) {
    private val started = clock()
    private var scanned = 0
    private var resourceEntries = 0
    private var entries = 0
    private var tags = 0
    private var actions = 0
    private var bytes = 0L
    fun checkpoint() { if (clock() - started > limits.elapsedNanos) throw Official115QueryBudgetExceeded() }
    fun scan() { checkpoint(); if (++scanned > limits.scannedObjects) throw Official115QueryBudgetExceeded() }
    fun resourceEntry() { checkpoint(); if (++resourceEntries > limits.resourceEntries) throw Official115QueryBudgetExceeded(); bytes(32) }
    fun memoryEntry() { checkpoint(); if (++entries > limits.memoryEntries) throw Official115QueryBudgetExceeded(); bytes(32) }
    fun tag() { checkpoint(); if (++tags > limits.tags) throw Official115QueryBudgetExceeded() }
    fun action() { checkpoint(); if (++actions > limits.actions) throw Official115QueryBudgetExceeded() }
    fun unit() { checkpoint(); bytes(128) }
    private fun bytes(amount: Int) {
        bytes += amount
        if (bytes > limits.outputBytes) throw Official115QueryBudgetExceeded()
    }
    fun text(value: String?) {
        if (value == null) return
        checkpoint()
        // UTF-8字节数不会小于UTF-16 code-unit数，先拒绝巨值，避免创建巨型编码副本。
        if (value.length.toLong() > limits.outputBytes - bytes) throw Official115QueryBudgetExceeded()
        var i = 0
        while (i < value.length) {
            if (i % 256 == 0) checkpoint()
            val c = value[i]
            val amount = when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && i + 1 < value.length && Character.isLowSurrogate(value[i + 1]) -> { i++; 4 }
                Character.isSurrogate(c) -> 1 // JDK UTF-8默认替换非法surrogate为'?'
                else -> 3
            }
            bytes(amount)
            i++
        }
        checkpoint()
    }
}
