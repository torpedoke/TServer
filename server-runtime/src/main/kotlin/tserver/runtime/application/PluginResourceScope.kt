package tserver.runtime.application

import tserver.api.Registration
import tserver.api.application.PluginResources
import java.util.IdentityHashMap
import java.util.concurrent.locks.ReentrantLock

/**
 * 一次插件启用租约内的可关闭资源归属表。
 *
 * 契约：
 * - 每次 [own] 都产生独立登记租约；资源按对象身份区分，同一对象重复登记会被拒绝，
 *   拒绝时既不会关闭已持有的对象，也不会关闭调用者传入的对象；
 * - [own] 正常返回后才转移所有权；作用域关闭后拒绝接管，且不关闭调用者资源；
 * - 登记租约的 [Registration.close] 立即关闭对应资源，关闭成功后才从作用域移除；
 *   成功后的重复关闭是幂等的，关闭失败时保留租约供再次重试；
 * - [close] 先停止接收新资源，再按登记逆序释放；单项 [Exception] 不阻止其余资源，
 *   失败项保留供后续 [close] 重试，最后汇总抛出（首个异常为主，其余作为 suppressed）；
 * - 不在内部锁下调用资源的 `close`；同一资源不会被并发重复关闭；重入关闭不会死锁；
 * - [Error] 等 JVM 致命错误不被吞掉，直接向调用者传播。
 *
 * 本类线程安全：可从多个线程登记和关闭资源。
 */
class PluginResourceScope : PluginResources, AutoCloseable {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    /** 按登记顺序保存，关闭时逆序处理。 */
    private val leases = ArrayList<Lease>()

    /** 以对象身份去重：`equals` 相等但实际不同的资源仍是两次独立登记。 */
    private val byResource = IdentityHashMap<AutoCloseable, Lease>()

    /** 一旦关闭即不再接收新资源，失败重试也不会重新打开。 */
    private var closed = false

    /** 正在执行 [close] 的线程，用于识别同线程重入并避免并发关闭互相等待。 */
    private var closingThread: Thread? = null

    override fun own(resource: AutoCloseable): Registration {
        val lease = Lease(resource)
        lock.lock()
        try {
            check(!closed) { "资源作用域已关闭，拒绝接管新资源" }
            require(!byResource.containsKey(resource)) {
                "同一资源对象已经由本作用域持有，拒绝重复登记"
            }
            byResource[resource] = lease
            leases += lease
        } finally {
            lock.unlock()
        }
        return Registration { closeLease(lease) }
    }

    override fun close() {
        val thread = Thread.currentThread()
        val targets = beginClose(thread) ?: return
        val failures = ArrayList<Exception>()
        try {
            // 快照为逆序；重入时已关闭的租约会被跳过，失败项留给下一次 close。
            for (lease in targets) {
                try {
                    closeLease(lease)
                } catch (failure: Exception) {
                    failures += failure
                }
            }
        } finally {
            finishClose(thread)
        }
        if (failures.isNotEmpty()) throw combine(failures)
    }

    /** 关闭完成后是否已没有保留待重试的资源。 */
    internal fun isEmpty(): Boolean {
        lock.lock()
        try {
            return leases.isEmpty()
        } finally {
            lock.unlock()
        }
    }

    /**
     * 标记作用域不再接收资源，并返回本轮要尝试的租约（登记逆序）。
     *
     * 同线程重入直接返回 null：外层 [close] 会继续处理其余租约，重入调用不再重复释放。
     * 若当前线程正在关闭本作用域的租约，也不能等待另一线程的 [close]：
     * 对方可能正等待该租约完成，由在途的作用域关闭负责后续收尾。
     * 其他线程的并发 [close] 等待当前关闭结束，然后对失败项再做一轮重试。
     */
    private fun beginClose(thread: Thread): List<Lease>? {
        lock.lock()
        try {
            if (closed && closingThread === thread) return null
            while (closingThread != null && closingThread !== thread) {
                if (leases.any { it.closingThread === thread }) return null
                changed.await()
            }
            closed = true
            closingThread = thread
            return leases.asReversed().toList()
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        } finally {
            lock.unlock()
        }
    }

    private fun finishClose(thread: Thread) {
        lock.lock()
        try {
            if (closingThread === thread) closingThread = null
            changed.signalAll()
        } finally {
            lock.unlock()
        }
    }

    /**
     * 关闭单个登记租约。
     *
     * 资源 `close` 在内部锁之外调用；同一租约同时只会有一个线程执行关闭，
     * 其余线程等待结果：成功则幂等返回，失败则继续重试。
     * 同线程重入（资源 close 中再次关闭自身或整个作用域）直接返回，避免自锁。
     */
    private fun closeLease(lease: Lease) {
        val thread = Thread.currentThread()
        lock.lock()
        try {
            var claimed = false
            while (!claimed) {
                when (lease.state) {
                    State.CLOSED -> return
                    State.OWNED -> {
                        lease.state = State.CLOSING
                        lease.closingThread = thread
                        claimed = true
                    }
                    State.CLOSING -> {
                        if (lease.closingThread === thread) return
                        changed.await()
                    }
                }
            }
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
            throw failure
        } finally {
            lock.unlock()
        }

        var failure: Throwable? = null
        try {
            lease.resource.close()
        } catch (thrown: Throwable) {
            // 先记录再在锁内恢复状态；Error 也会在下面重新抛出，不会被吞掉。
            failure = thrown
        }

        lock.lock()
        try {
            if (failure == null) {
                lease.state = State.CLOSED
                leases.remove(lease)
                if (byResource[lease.resource] === lease) byResource.remove(lease.resource)
            } else {
                // 失败引用保留，之后可通过登记租约或作用域 close 重试。
                lease.state = State.OWNED
            }
            lease.closingThread = null
            changed.signalAll()
        } finally {
            lock.unlock()
        }

        val thrown = failure
        if (thrown != null) throw thrown
    }

    private fun combine(failures: List<Exception>): Exception {
        val primary = failures.first()
        for (index in 1 until failures.size) {
            val other = failures[index]
            if (other !== primary) primary.addSuppressed(other)
        }
        return primary
    }

    private class Lease(val resource: AutoCloseable) {
        var state: State = State.OWNED
        var closingThread: Thread? = null
    }

    private enum class State { OWNED, CLOSING, CLOSED }
}
