package tserver.headless.official115

import java.lang.reflect.InvocationTargetException
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.logging.Logger

/** Serializes complete native retirement with guarded mutations on the game thread.
 * Network hooks only enqueue; they never wait while holding a connection monitor.
 * Normal cleanup failures poison write support and remain owned for explicit shutdown retry. */
internal class Official115ConnectionRetirements(
    private val gameThread: Thread,
    private val offer: (Runnable) -> Boolean,
    private val invokeLocal: (Any) -> Unit,
    private val invokeRemote: (Any, Boolean, Boolean, String?) -> Unit,
    private val maxPending: Int = 512,
) {
    private class Pending(val connection: Any) {
        var local = false
        var remote = false
        var first = false
        var second = false
        var reason: String? = null
        var queued = false
        var inFlight = false
        var failed = false
    }
    private data class Work(val entry: Pending, val local: Boolean, val remote: Boolean,
        val first: Boolean, val second: Boolean, val reason: String?)
    private val lock = Any()
    private val pending = IdentityHashMap<Any, Pending>()
    private val order = ArrayDeque<Pending>()
    private var scheduled = false
    private var draining = false
    @Volatile private var failed = false
    @Volatile private var closed = false
    val healthy: Boolean get() = !failed && !closed && gameThread.isAlive
    val pendingCount: Int get() = synchronized(lock) { pending.size }

    init { require(maxPending > 0) }

    fun local(connection: Any) = enqueue(connection, true, false, false, null)
    fun remote(connection: Any, first: Boolean, second: Boolean, reason: String?) =
        enqueue(connection, false, first, second, reason)

    private fun enqueue(connection: Any, localRequest: Boolean, first: Boolean, second: Boolean, reason: String?) {
        var schedule = false
        synchronized(lock) {
            check(!closed) { "Retirement lane is closed" }
            val entry = pending[connection] ?: run {
                if (pending.size >= maxPending) { failed = true; error("Retirement lane capacity exceeded") }
                Pending(connection).also { pending[connection] = it }
            }
            if (localRequest) entry.local = true else {
                entry.remote = true; entry.first = entry.first || first; entry.second = entry.second || second
                if (entry.reason == null) entry.reason = reason?.take(1024)
            }
            if (!entry.queued && !entry.inFlight && !entry.failed) {
                entry.queued = true; order.addLast(entry)
            }
            if (!scheduled && !draining && order.isNotEmpty() && gameThread.isAlive) {
                scheduled = true; schedule = true
            }
        }
        if (schedule) scheduleDrain()
    }

    /** Never call an injected queue function or native code while holding the lane lock. */
    private fun scheduleDrain() {
        val accepted = try {
            offer(Runnable {
                synchronized(lock) { scheduled = false }
                drainReady()
            })
        } catch (error: Throwable) {
            synchronized(lock) { scheduled = false; failed = true }
            throw error
        }
        if (!accepted) {
            synchronized(lock) { scheduled = false; failed = true }
            error("Retirement game-thread queue unavailable")
        }
    }

    /** Must run outside net/bC. A native failure is retained, not thrown through the engine event loop. */
    fun drainReady() {
        check(Thread.currentThread() === gameThread) { "Retirement requires the game thread" }
        drain(retryFailed = false, limit = 64)
    }

    /** Explicit shutdown only, outside net/bC and with no connection monitor held by the caller. */
    fun finish(connection: Any, reason: String) {
        check(Thread.currentThread() === gameThread || !gameThread.isAlive)
        // Make progress before adding a new connection to a full lane, including a dead game thread.
        drain(retryFailed = true, limit = maxPending)
        val capacityForThis = synchronized(lock) { pending.containsKey(connection) || pending.size < maxPending }
        if (!capacityForThis) {
            // Explicit shutdown already owns/tracks this connection outside the lane. A full lane of failed
            // entries must not prevent attempts to close other sockets; the tracker retains failures for retry.
            invokeRemote(connection, true, true, reason)
            return
        }
        remote(connection, true, true, reason)
        drainForShutdown()
    }

    /** One bounded retry pass; returns false without discarding failed cleanup ownership. */
    fun prepareShutdown(): Boolean {
        check(Thread.currentThread() === gameThread || !gameThread.isAlive)
        drain(retryFailed = true, limit = maxPending)
        return pendingCount == 0
    }

    fun drainForShutdown() {
        check(prepareShutdown()) { "Connection retirement remains unfinished" }
    }

    private fun drain(retryFailed: Boolean, limit: Int) {
        val count = synchronized(lock) {
            check(!closed && !draining) { "Retirement drain cannot reenter" }
            draining = true
            if (retryFailed) pending.values.filter { it.failed && !it.inFlight && !it.queued }.forEach {
                it.failed = false; it.queued = true; order.addLast(it)
            }
            minOf(order.size, limit)
        }
        var fatal: Throwable? = null
        try {
            repeat(count) {
                val work = synchronized(lock) {
                    order.pollFirst()?.let { entry ->
                        entry.queued = false; entry.inFlight = true
                        Work(entry, entry.local, entry.remote, entry.first, entry.second, entry.reason).also {
                            entry.local = false; entry.remote = false; entry.first = false; entry.second = false; entry.reason = null
                        }
                    }
                } ?: return@repeat
                var localDone = !work.local
                var remoteDone = !work.remote
                var error: Throwable? = null
                try {
                    if (work.local) { invokeLocal(work.entry.connection); localDone = true }
                    if (work.remote) { invokeRemote(work.entry.connection, work.first, work.second, work.reason); remoteDone = true }
                } catch (cause: Throwable) {
                    error = cause; failed = true
                    if (cause is InterruptedException) Thread.currentThread().interrupt()
                    if (cause is VirtualMachineError || cause is ThreadDeath) fatal = cause
                    LOG.warning("Official connection retirement incomplete: " + cause.javaClass.simpleName)
                } finally {
                    synchronized(lock) {
                        val entry = work.entry
                        entry.inFlight = false
                        if (error != null) {
                            entry.local = entry.local || !localDone
                            entry.remote = entry.remote || !remoteDone
                            if (!remoteDone) {
                                entry.first = entry.first || work.first; entry.second = entry.second || work.second
                                if (entry.reason == null) entry.reason = work.reason
                            }
                            entry.failed = true
                        }
                        if (!entry.local && !entry.remote) pending.remove(entry.connection)
                        else if (!entry.failed && !entry.queued) { entry.queued = true; order.addLast(entry) }
                    }
                }
                fatal?.let { throw it }
            }
        } finally {
            val schedule = synchronized(lock) {
                draining = false
                if (!scheduled && order.isNotEmpty() && gameThread.isAlive) { scheduled = true; true } else false
            }
            if (schedule) scheduleDrain()
        }
    }

    /** Does not discard accepted cleanup or an in-flight native callback. */
    fun close() = synchronized(lock) {
        check(pending.isEmpty() && !draining) { "Unfinished connection retirement" }
        closed = true
    }

    companion object {
        private val LOG = Logger.getLogger(Official115ConnectionRetirements::class.java.name)
        fun bound(connectionType: Class<*>, gameThread: Thread, offer: (Runnable) -> Boolean): Official115ConnectionRetirements {
            val local = connectionType.getDeclaredMethod(Official115ConnectionRetirementPatch.ORIGINAL_LOCAL).apply { check(trySetAccessible()) }
            val remote = connectionType.getDeclaredMethod(Official115ConnectionRetirementPatch.ORIGINAL_REMOTE,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java).apply { check(trySetAccessible()) }
            fun invoke(method: java.lang.reflect.Method, connection: Any, vararg args: Any?) {
                try { method.invoke(connection, *args) } catch (error: InvocationTargetException) { throw error.cause ?: error }
            }
            return Official115ConnectionRetirements(gameThread, offer,
                { invoke(local, it) }, { connection, a, b, reason -> invoke(remote, connection, a, b, reason) })
        }
    }
}

/** Patched connection wrappers use a parent-loader bridge; missing installation fails closed. */
internal object Official115ConnectionRetirementBridge {
    private val bindings = IdentityHashMap<Any, Official115ConnectionRetirements>()
    fun install(owner: Any, controller: Official115ConnectionRetirements) = synchronized(bindings) {
        check(!bindings.containsKey(owner)); bindings[owner] = controller
    }
    fun clear(owner: Any) {
        val controller = synchronized(bindings) { bindings[owner] } ?: return
        controller.close()
        synchronized(bindings) { check(bindings[owner] === controller); bindings.remove(owner) }
    }
    private fun controller(owner: Any) = synchronized(bindings) { bindings[owner] }
        ?: error("Official connection retirement bridge unavailable")
    @JvmStatic fun local(owner: Any, connection: Any) { controller(owner).local(connection) }
    @JvmStatic fun remote(owner: Any, connection: Any, first: Boolean, second: Boolean, reason: String?) {
        controller(owner).remote(connection, first, second, reason)
    }
}
