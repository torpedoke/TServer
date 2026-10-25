package tserver.web.transport

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HTTP 请求的独立有界执行环境。
 *
 * - 固定 [workerCount] 个工作线程从容量为 [queueCapacity] 的队列取任务；这是全局排队上限。
 * - 队列满或已停止时不阻塞 JDK 的派发线程：任务转到单个“拒绝线程”，由处理器直接写 429/503。
 *   拒绝线程队列也有界，极端过载时抛 [RejectedExecutionException]，由 JDK 关闭连接。
 * - 处理器通过 [currentAdmission] 读取当前线程的准入结果，因此不需要反射 JDK 内部类。
 * - 关闭有界：停止接收、唤醒并限时等待工作线程、丢弃残留任务（对应 exchange 已由服务器关闭）。
 */
internal class RequestDispatcher(
    private val workerCount: Int,
    private val queueCapacity: Int,
    threadNamePrefix: String = "tserver-web",
) : Executor, AutoCloseable {

    enum class Admission { ACCEPTED, QUEUE_FULL, STOPPING }

    private val queue = ArrayBlockingQueue<Runnable>(queueCapacity)
    private val accepting = AtomicBoolean(true)
    private val closed = AtomicBoolean(false)
    private val workers = ArrayList<Thread>(workerCount)
    private val admission = ThreadLocal<Admission>()
    private val overflow = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue<Runnable>(OVERFLOW_QUEUE_CAPACITY),
        { runnable -> daemonThread("$threadNamePrefix-reject", runnable) },
    )

    init {
        require(workerCount > 0) { "workerCount 必须为正数" }
        require(queueCapacity > 0) { "queueCapacity 必须为正数" }
        repeat(workerCount) { index ->
            val thread = daemonThread("$threadNamePrefix-worker-$index", ::workerLoop)
            workers += thread
            thread.start()
        }
    }

    /** 当前线程的准入结果；普通工作线程视为 [Admission.ACCEPTED]。 */
    fun currentAdmission(): Admission = admission.get() ?: Admission.ACCEPTED

    override fun execute(command: Runnable) {
        if (!accepting.get()) {
            reject(command, Admission.STOPPING)
            return
        }
        if (!queue.offer(command)) reject(command, Admission.QUEUE_FULL)
    }

    /** 停止接收新任务；已经排队或执行中的任务由调用方负责关闭其 exchange。 */
    fun stopAccepting() {
        accepting.set(false)
    }

    private fun reject(command: Runnable, state: Admission) {
        overflow.execute {
            val previous = admission.get()
            admission.set(state)
            try {
                command.run()
            } finally {
                if (previous == null) admission.remove() else admission.set(previous)
            }
        }
    }

    private fun workerLoop() {
        while (true) {
            val task = try {
                queue.poll(POLL_MILLIS, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                if (!accepting.get()) return
                continue
            }
            if (task == null) {
                if (!accepting.get() && queue.isEmpty()) return
                continue
            }
            admission.set(Admission.ACCEPTED)
            try {
                task.run()
            } catch (fatal: Error) {
                throw fatal
            } catch (_: Throwable) {
                // 处理器内部已把普通异常映射为响应；这里只兜住线程池任务边界。
            } finally {
                admission.remove()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        accepting.set(false)
        workers.forEach { it.interrupt() }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_WAIT_MILLIS)
        for (thread in workers) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) break
            try {
                thread.join(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        queue.clear()
        overflow.shutdownNow()
    }

    private companion object {
        const val POLL_MILLIS = 200L
        const val SHUTDOWN_WAIT_MILLIS = 2000L
        const val OVERFLOW_QUEUE_CAPACITY = 8

        fun daemonThread(name: String, runnable: Runnable): Thread =
            Thread(runnable, name).apply { isDaemon = true }
    }
}
