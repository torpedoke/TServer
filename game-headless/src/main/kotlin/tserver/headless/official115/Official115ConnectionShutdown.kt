package tserver.headless.official115

import java.io.IOException
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.net.Socket
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

/** 一次 closeAll 的结果：追踪数、是否执行过官方强制收尾，以及失败时的可重试说明。 */
internal data class Official115ConnectionShutdownResult(
    val tracked: Int,
    val forceFinalized: Int,
    val failures: List<String>,
)

/**
 * 关房时按官方关闭语义收尾本引擎见过的官方连接（官方 1.15 `j.c`）。
 *
 * 官方 `ad.q(String)`（`ad.b(String)` 内部调用）只对 `aM` 中每个连接发 111 并清表，
 * 不关闭 socket、不等待接收线程；接收线程 `H` 阻塞在 `read` 上，最多要等 15 秒 SO_TIMEOUT。
 * 普通 Socket 阻塞读不保证响应 `interrupt`，因此这里只使用官方自身的
 * `c.a(boolean, boolean, String)`：它在 `a` 已为 true 时跳过通知段，仍执行 `J/K` 置位与 `socket.close()`，
 * 并在之后清空 `H/I/F/G` 引用。
 *
 * 规则：
 * - 只处理构造时绑定的 connectionType 实例；线程引用只来自这些连接对象，不按线程名杀或放行任何线程。
 * - track 只持短锁记录，不在锁内调用官方或等待；官方收尾会置空 `H/I` 字段，已捕获的引用继续保留。
 * - closeAll 先给官方 111/自然收尾一个共享宽限，再对仍未关闭的连接执行一次官方强制收尾，
 *   最后对已捕获的线程做共享 deadline 的有界 join。任一连接线程仍存活或 socket 仍未关闭即抛 IOException。
 */
internal class Official115ConnectionShutdown(
    private val connectionType: Class<*>,
    private val naturalGraceMillis: Long = DEFAULT_NATURAL_GRACE_MILLIS,
    private val joinTimeoutMillis: Long = DEFAULT_JOIN_TIMEOUT_MILLIS,
    private val pollMillis: Long = DEFAULT_POLL_MILLIS,
    /** Runtime serializes native cleanup; binding-only tests may invoke it directly. */
    private val finalizeConnection: ((Any, String) -> Unit)? = null,
) {
    private val finalizeMethod: Method = connectionType.getMethod(
        "a", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java,
    )
    private val socketField: Field = connectionType.getDeclaredField("d").apply { check(trySetAccessible()) }
    private val receiveThreadField: Field = connectionType.getDeclaredField("H").apply { check(trySetAccessible()) }
    private val sendThreadField: Field = connectionType.getDeclaredField("I").apply { check(trySetAccessible()) }

    private class Tracked {
        var receiveThread: Thread? = null
        var sendThread: Thread? = null
    }

    private val lock = Any()
    private val tracked = IdentityHashMap<Any, Tracked>()

    init {
        require(Modifier.isPublic(finalizeMethod.modifiers)) { "官方连接收尾方法不可见：$finalizeMethod" }
        require(finalizeMethod.returnType == Void.TYPE) { "官方连接收尾方法返回类型不匹配：$finalizeMethod" }
        require(Socket::class.java.isAssignableFrom(socketField.type)) { "官方连接 socket 字段类型不匹配：$socketField" }
        require(Thread::class.java.isAssignableFrom(receiveThreadField.type)) { "官方连接接收线程字段类型不匹配：$receiveThreadField" }
        require(Thread::class.java.isAssignableFrom(sendThreadField.type)) { "官方连接发送线程字段类型不匹配：$sendThreadField" }
        require(naturalGraceMillis >= 0 && joinTimeoutMillis >= 0 && pollMillis >= 1)
    }

    /** 记录一条连接及其当前可见的 `H/I`；重复记录保留旧线程引用并补新引用。 */
    fun track(connection: Any?) {
        if (connection == null || !connectionType.isInstance(connection)) return
        synchronized(lock) {
            val entry = tracked.getOrPut(connection) { Tracked() }
            mergeThread(entry, true, connection) { entry.receiveThread = it }
            mergeThread(entry, false, connection) { entry.sendThread = it }
            // 清理已确认自然结束的记录，避免把早已结束的连接一直留到关房。
            if (isNatural(connection, entry)) tracked.remove(connection)
        }
    }

    /** 当前追踪的连接数（不含已清理的自然结束记录）。 */
    fun trackedCount(): Int = synchronized(lock) { tracked.size }

    /** 已捕获的接收/发送线程引用数（用于验证字段置空后仍保留引用）。 */
    fun capturedThreadCount(): Int = synchronized(lock) {
        tracked.values.sumOf { (if (it.receiveThread != null) 1 else 0) + (if (it.sendThread != null) 1 else 0) }
    }

    /**
     * 收尾全部已追踪连接。
     *
     * 正常场景（官方 disconnect 已让连接自然结束）毫秒级返回；需要强制收尾时最多
     * [naturalGraceMillis] 共享宽限后再 [joinTimeoutMillis] 共享等待。失败时保留追踪记录，供再次 close 重试。
     */
    fun closeAll(reason: String): Official115ConnectionShutdownResult {
        // 游戏线程上的 111 可能刚发出：先重新采样尚未被官方收尾的连接所持有的线程引用。
        for (connection in snapshot()) syncFromConnection(connection)

        awaitNatural(deadlineAfter(naturalGraceMillis))

        val pending = synchronized(lock) { IdentityHashMap(tracked) }
        val failures = LinkedHashSet<String>()
        val forceCandidates = pending.keys.filterNot { isNatural(it, pending[it]) }
        for (connection in forceCandidates) {
            try {
                // a=true：已发出 111，官方跳过通知段，但仍执行 J/K 置位与 socket.close。
                val finalize = finalizeConnection
                if (finalize == null) finalizeMethod.invoke(connection, true, true, reason) else finalize(connection, reason)
            } catch (error: InvocationTargetException) {
                failures += "官方连接收尾失败 ${describe(connection)}：${error.cause ?: error}"
            } catch (error: IllegalAccessException) {
                failures += "官方连接收尾无法调用 ${describe(connection)}：$error"
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                failures += "官方连接串行收尾未确认 ${describe(connection)}：${error.javaClass.simpleName}"
            }
        }
        // 即便官方收尾抛错，也先给已捕获线程一个共享的有界了结机会，再如实判定失败。
        awaitThreads(pending.values.flatMap { listOfNotNull(it.receiveThread, it.sendThread) }, deadlineAfter(joinTimeoutMillis))

        for ((connection, entry) in pending) {
            if (socketOf(connection) == null || !isNatural(connection, entry)) {
                failures += "官方连接尚未关闭 ${describe(connection)}"
            }
            for (thread in listOfNotNull(entry.receiveThread, entry.sendThread)) {
                if (thread.isAlive) failures += "官方连接线程尚未退出 ${describe(connection)}：${thread.name}"
            }
        }
        if (failures.isNotEmpty()) throw IOException(failures.joinToString("；"))

        val closed = pending.keys
        synchronized(lock) { closed.forEach { if (isNatural(it, tracked[it])) tracked.remove(it) } }
        return Official115ConnectionShutdownResult(pending.size, forceCandidates.size, emptyList())
    }

    private fun snapshot(): List<Any> = synchronized(lock) { tracked.keys.toList() }

    private fun syncFromConnection(connection: Any) {
        synchronized(lock) {
            // 尚未登记的连接只观察不记录：自然结束的连接不应被留到关房时才清理。
            val entry = tracked[connection] ?: return
            mergeThread(entry, true, connection) { entry.receiveThread = it }
            mergeThread(entry, false, connection) { entry.sendThread = it }
        }
    }

    /** 读取连接当前的 `H`（接收）或 `I`（发送）线程；官方收尾后字段为 null，此时保留旧引用。 */
    private fun mergeThread(entry: Tracked, receive: Boolean, connection: Any, assign: (Thread) -> Unit) {
        val fresh = (if (receive) receiveThreadField else sendThreadField).get(connection) as? Thread ?: return
        val previous = if (receive) entry.receiveThread else entry.sendThread
        // 旧引用仍存活时优先保留；旧引用已结束或尚未捕获时才采用官方当前给出的线程。
        if (previous != null && previous.isAlive) return
        assign(fresh)
    }

    private fun socketOf(connection: Any): Socket? = socketField.get(connection) as? Socket

    private fun isNatural(connection: Any, entry: Tracked?): Boolean {
        val socket = try { socketOf(connection) } catch (_: IllegalAccessException) { null }
        if (socket == null || !socket.isClosed) return false
        val receive = entry?.receiveThread
        val send = entry?.sendThread
        return (receive == null || !receive.isAlive) && (send == null || !send.isAlive)
    }

    private fun awaitNatural(deadline: Long) {
        while (true) {
            val pending = synchronized(lock) { IdentityHashMap(tracked) }
            val remaining = pending.entries.filterNot { (connection, entry) -> isNatural(connection, entry) }
            if (remaining.isEmpty()) return
            for ((connection, _) in remaining) syncFromConnection(connection)
            if (deadline - System.nanoTime() <= 0) return
            Thread.sleep(pollMillis)
        }
    }

    private fun awaitThreads(threads: List<Thread>, deadline: Long) {
        val current = Thread.currentThread()
        for (thread in threads.toSet()) {
            if (thread === current || !thread.isAlive) continue
            val remaining = deadline - System.nanoTime()
            if (remaining > 0) thread.join(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
            if (thread.isAlive) return
        }
    }

    private fun describe(connection: Any): String = try {
        val socket = socketOf(connection)
        val remote = socket?.remoteSocketAddress?.toString()
        if (remote.isNullOrEmpty()) connection.javaClass.simpleName else "${connection.javaClass.simpleName}@$remote"
    } catch (_: Exception) {
        connection.javaClass.simpleName
    }

    private fun deadlineAfter(millis: Long): Long = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis)

    companion object {
        const val DEFAULT_NATURAL_GRACE_MILLIS = 2_000L
        const val DEFAULT_JOIN_TIMEOUT_MILLIS = 5_000L
        const val DEFAULT_POLL_MILLIS = 10L
    }
}
