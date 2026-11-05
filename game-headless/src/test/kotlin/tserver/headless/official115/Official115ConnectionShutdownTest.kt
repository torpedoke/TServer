package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/**
 * 测试夹具模拟官方 1.15 `j.c` 的连接线程与 `c.a(boolean, boolean, String)` 收尾语义：
 * 字段 `d` 为 Socket、`H` 为接收线程、`I` 为发送线程；`a` 置位后收尾仍会置 `J/K` 并 `socket.close()`、
 * 最后清空 `H/I`。线程与真实 socket 一起验证，不只看 mock 调用。
 */
internal class ShutdownFixtureConnection(
    private val socket: Socket,
    private val group: ThreadGroup,
    private val events: MutableList<String>,
    private val failFinalize: Boolean = false,
    private val stubbornSendJoinMillis: Long = 0,
) {
    @Volatile var a = false
    @Volatile var disconnecting = false
    @Volatile var J = false
    @Volatile var K = false
    @Volatile var d: Socket? = socket
    @Volatile var H: Thread? = null
    @Volatile var I: Thread? = null
    private val startedThreads = mutableListOf<Thread>()

    fun start() {
        val owner = this
        H = Thread(group, {
            val input = DataInputStream(socket.getInputStream())
            try {
                while (!a && !socket.isClosed) input.readInt()
            } catch (_: SocketTimeoutException) {
                // 真实实现会在这里走 a(true, false)；夹具保持存活由测试显式结束。
            } catch (_: SocketException) {
            } catch (_: IOException) {
            }
        }, "ReceiveWorker-fixture").apply { isDaemon = true; start() }
        I = Thread(group, {
            synchronized(owner) {
                while (!owner.disconnecting) (owner as Object).wait()
            }
            if (stubbornSendJoinMillis > 0) Thread.sleep(stubbornSendJoinMillis)
        }, "SendWorker-fixture").apply { isDaemon = true; start() }
        startedThreads += listOf(requireNotNull(H), requireNotNull(I))
        while (!H!!.isAlive || !I!!.isAlive) Thread.onSpinWait()
    }

    /** 等接收线程进入阻塞 readInt：官方 111 只置状态，不会让它返回，与真实 SO_TIMEOUT 行为一致。 */
    fun awaitReceiveBlocked(timeoutMillis: Long = 2_000) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            // JDK 21 的阻塞读栈在 NioSocketImpl.timedRead/implRead（Runtime 可能标为 RUNNABLE）。
            if (receiveWorker().stackTrace.any { it.className.startsWith("sun.nio.ch.NioSocketImpl") }) return
            Thread.sleep(2)
        }
        error("接收线程未进入阻塞读：" + receiveWorker().stackTrace.joinToString(" | "))
    }

    /** 无论官方字段是否已被置空，都能取到本次启动的接收/发送线程。 */
    fun receiveWorker(): Thread = startedThreads[0]
    fun sendWorker(): Thread = startedThreads[1]

    fun interruptWorkers() {
        startedThreads.forEach { it.interrupt() }
    }

    /** 官方 `c.a(String)`：只发 111、置断开请求并唤醒发送线程；不关 socket、不等接收线程。 */
    fun a(reason: String) {
        synchronized(this) {
            events += "111:$reason"
            disconnecting = true
            (this as Object).notifyAll()
        }
    }

    /** 官方 `c.a(boolean, boolean, String)`：置 `J/K`，二者齐全时关 socket，最后清空 `H/I`。 */
    fun a(first: Boolean, second: Boolean, reason: String) {
        synchronized(this) {
            if (failFinalize) {
                events += "finalize-failed:$first:$second:$reason"
                throw IllegalStateException("finalize failed")
            }
            events += if (a) "finalize-repeat:$first:$second:$reason" else "finalize:$first:$second:$reason"
            if (second) J = true
            if (first) K = true
            a = true
            if (J && K) {
                runCatching { closeSocket() }
                // 真实官方在 socket.close 之后立即清空 I/H；socket 关闭后两个 worker 会自行退出。
                I = null
                H = null
            }
        }
    }

    /**
     * 官方 `c.a(ZZString)` 的 socket.close()。JDK 21 的 NioSocketImpl.close 只把 socket 从 poller 移除，
     * 不唤醒已阻塞的读；因此夹具用 shutdown 唤醒阻塞读，在其返回后立即 close。仍只作用于本连接自己的 socket。
     */
    private fun closeSocket() {
        val socket = requireNotNull(d)
        runCatching { socket.shutdownInput() }
        runCatching { socket.shutdownOutput() }
        if (receiveWorker() !== Thread.currentThread()) {
            // 不 join 仍在阻塞读上的接收线程（JDK 21 的阻塞读不响应 interrupt）：只做有界轮询。
            val deadline = System.nanoTime() + 1_000_000_000
            while (receiveWorker().isAlive && System.nanoTime() < deadline) Thread.sleep(1)
            socket.close()
            return
        }
        // 官方收尾在接收线程上执行（读循环退出后调用 a(true, false)）：close 可能抢在阻塞读返回之前，
        // 因此由旁观线程延后 close，模拟原生 close 唤醒阻塞读。
        Thread {
            try { Thread.sleep(1) } catch (_: InterruptedException) {}
            runCatching { socket.close() }
        }.apply { isDaemon = true; start() }.join(1_000)
    }

    fun socketClosed(): Boolean = requireNotNull(d).isClosed
}

internal class ShutdownFixtureNetwork(val connections: MutableList<Any>)

internal class Official115ConnectionShutdownTest {
    private fun fixture(
        events: MutableList<String> = mutableListOf(),
        readTimeoutMillis: Int = 15_000,
        failFinalize: Boolean = false,
        stubbornSendJoinMillis: Long = 0,
    ): Pair<ShutdownFixtureConnection, Socket> {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = Socket(InetAddress.getLoopbackAddress(), server.localPort).apply { soTimeout = 2_000 }
        val accepted = server.accept().apply { soTimeout = readTimeoutMillis }
        server.close()
        // 每个用例独占一个线程组：官方收尾可能把其他用例的连接线程置成中断，
        // 线程组让"已退出"在竞争窗口内也稳定可见（线程状态不会被其他用例改写回可运行）。
        val group = ThreadGroup("official115-shutdown-fixture")
        return ShutdownFixtureConnection(accepted, group, events, failFinalize, stubbornSendJoinMillis) to client
    }

    private fun helper(
        naturalGraceMillis: Long = 150,
        joinTimeoutMillis: Long = 4_000,
        pollMillis: Long = 5,
    ) = Official115ConnectionShutdown(
        ShutdownFixtureConnection::class.java,
        naturalGraceMillis = naturalGraceMillis,
        joinTimeoutMillis = joinTimeoutMillis,
        pollMillis = pollMillis,
    )

    private fun blockedConnection(
        events: MutableList<String>,
        failFinalize: Boolean = false,
        stubbornSendJoinMillis: Long = 0,
    ): Pair<ShutdownFixtureConnection, Socket> {
        val pair = fixture(events, readTimeoutMillis = 60_000, failFinalize = failFinalize, stubbornSendJoinMillis = stubbornSendJoinMillis)
        pair.first.start()
        pair.first.awaitReceiveBlocked()
        return pair
    }

    @Test
    fun `direct serialized finalizer failure does not skip other tracked connections or retry ownership`() {
        val first = blockedConnection(mutableListOf())
        val second = blockedConnection(mutableListOf())
        val attempted = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        var failFirst = true
        val shutdown = Official115ConnectionShutdown(ShutdownFixtureConnection::class.java,
            naturalGraceMillis = 0, joinTimeoutMillis = 100, pollMillis = 1,
            finalizeConnection = { raw, reason ->
                attempted += raw
                if (raw === first.first && failFirst) throw IllegalStateException("direct finalizer failure")
                (raw as ShutdownFixtureConnection).a(true, true, reason)
            })
        try {
            first.first.a("close"); second.first.a("close")
            shutdown.track(first.first); shutdown.track(second.first)
            assertThrows(IOException::class.java) { shutdown.closeAll("close") }
            assertEquals(2, attempted.size, "A direct exception cannot skip the remaining connections")
            assertTrue(second.first.socketClosed()); assertFalse(second.first.receiveWorker().isAlive)
            assertFalse(first.first.socketClosed()); assertTrue(shutdown.trackedCount() > 0)
            failFirst = false
            shutdown.closeAll("retry")
            assertTrue(first.first.socketClosed()); assertEquals(0, shutdown.trackedCount())
        } finally {
            first.second.close(); second.second.close()
            first.first.a("cleanup"); second.first.a("cleanup")
            first.first.a(true, true, "cleanup"); second.first.a(true, true, "cleanup")
        }
    }

    @Test
    fun `already finalized connection closes quickly without a second finalize`() {
        val events = mutableListOf<String>()
        val (connection, client) = fixture(events)
        try {
            connection.start()
            val shutdown = helper()
            shutdown.track(connection)
            connection.a("TServer shutdown")
            connection.a(true, true, "official")
            connection.receiveWorker().join(2_000)

            val started = System.nanoTime()
            val result = shutdown.closeAll("TServer shutdown")

            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMillis < 1_000, "自然收尾后应快速返回，实际 ${elapsedMillis}ms")
            assertEquals(0, result.forceFinalized)
            assertEquals(1, result.tracked)
            assertEquals(listOf("111:TServer shutdown", "finalize:true:true:official"), events)
            assertEquals(0, shutdown.trackedCount())
            assertTrue(connection.socketClosed())
        } finally {
            client.close()
        }
    }

    @Test
    fun `blocked receive is closed by official finalize and workers join without waiting the socket timeout`() {
        val events = mutableListOf<String>()
        // SO_TIMEOUT 远大于 closeAll 总预算：成功必须来自官方收尾关 socket，而不是超时自愈。
        val (connection, client) = fixture(events, readTimeoutMillis = 60_000)
        try {
            connection.start()
            connection.awaitReceiveBlocked()
            val shutdown = helper(naturalGraceMillis = 100, joinTimeoutMillis = 3_000)
            connection.a("TServer shutdown")
            // a 只置断开请求；接收线程保持阻塞，H/I 的活引用先登记。
            Thread.sleep(50)
            shutdown.track(connection)
            Thread.sleep(50)
            assertTrue(connection.receiveWorker().isAlive, "111 不应让阻塞 read 的接收线程退出")

            val started = System.nanoTime()
            val result = shutdown.closeAll("TServer shutdown")
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000

            assertTrue(elapsedMillis < 3_000, "不应等待 60 秒 SO_TIMEOUT，实际 ${elapsedMillis}ms")
            assertEquals(1, result.forceFinalized)
            // 只发一次 111，强制收尾不再发 111，也不额外发 150。
            assertEquals(listOf("111:TServer shutdown", "finalize:true:true:TServer shutdown"), events)
            assertTrue(connection.socketClosed())
            assertFalse(connection.receiveWorker().isAlive)
            assertFalse(connection.sendWorker().isAlive)
            assertEquals(0, shutdown.trackedCount())
        } finally {
            client.close()
        }
    }

    @Test
    fun `captured worker references survive the official finalize clearing fields`() {
        val events = mutableListOf<String>()
        val (connection, client) = fixture(events, readTimeoutMillis = 60_000)
        try {
            connection.start()
            connection.awaitReceiveBlocked()
            val shutdown = helper(naturalGraceMillis = 50, joinTimeoutMillis = 3_000)
            shutdown.track(connection)
            val receive = connection.receiveWorker()
            val send = connection.sendWorker()
            connection.a("TServer shutdown")
            connection.a(true, true, "official")
            assertEquals(null, connection.H, "官方收尾会置空 H")
            assertEquals(null, connection.I, "官方收尾会置空 I")

            // 接收线程可能已在关 socket 前观察到状态并退出；发送线程仍在等待 111。join 依据已捕获的引用。
            shutdown.closeAll("TServer shutdown")
            assertFalse(receive.isAlive)
            assertFalse(send.isAlive)
        } finally {
            client.close()
        }
    }

    @Test
    fun `track keeps live references and ignores cleared fields`() {
        val events = mutableListOf<String>()
        val (connection, client) = fixture(events, readTimeoutMillis = 60_000)
        try {
            connection.start()
            connection.awaitReceiveBlocked()
            val shutdown = helper(naturalGraceMillis = 50, joinTimeoutMillis = 3_000)
            shutdown.track(connection)
            assertEquals(2, shutdown.capturedThreadCount())

            // 官方一次性置空 H/I（收尾时）后，重复 track 不能丢掉已捕获的引用。
            connection.H = null
            connection.I = null
            shutdown.track(connection)
            assertEquals(2, shutdown.capturedThreadCount())

            // 旧 worker 仍存活时，即使官方字段指向别的线程也不能替换捕获的引用。
            connection.H = thread(isDaemon = true, name = "ReceiveWorker-other") { Thread.sleep(10_000) }
            shutdown.track(connection)
            assertEquals(2, shutdown.capturedThreadCount())
        } finally {
            connection.H?.interrupt()
            connection.I?.interrupt()
            client.close()
        }
    }

    @Test
    fun `ended worker references are replaced by new ones`() {
        val events = mutableListOf<String>()
        val (connection, client) = fixture(events, readTimeoutMillis = 60_000)
        val newReceive = thread(isDaemon = true, name = "ReceiveWorker-new") { Thread.sleep(10_000) }
        val newSend = thread(isDaemon = true, name = "SendWorker-new") { Thread.sleep(10_000) }
        try {
            connection.start()
            connection.awaitReceiveBlocked()
            val shutdown = helper(naturalGraceMillis = 50, joinTimeoutMillis = 3_000)
            shutdown.track(connection)
            val oldReceive = connection.receiveWorker()
            val oldSend = connection.sendWorker()

            // 旧 worker 结束（官方收尾后读循环/发送线程退出），track 补上官方给出的新引用。
            connection.a("TServer shutdown")
            Thread.sleep(50)
            connection.a(true, true, "official")
            awaitFixtureWorkers(connection)
            connection.H = newReceive
            connection.I = newSend
            while (!newReceive.isAlive || !newSend.isAlive) Thread.onSpinWait()
            shutdown.track(connection)

            assertEquals(2, shutdown.capturedThreadCount())
            assertFalse(oldReceive.isAlive)
            assertFalse(oldSend.isAlive)

            // 新引用的线程不结束，closeAll 必须按有界 join 如实失败并保留记录。
            val failure = assertThrows(IOException::class.java) { shutdown.closeAll("TServer shutdown") }
            assertTrue(failure.message!!.contains("ReceiveWorker-new") && failure.message!!.contains("SendWorker-new"))
            assertEquals(1, shutdown.trackedCount())
        } finally {
            newReceive.interrupt()
            newSend.interrupt()
            client.close()
        }
    }

    @Test
    fun `naturally ended connection is dropped after closeAll`() {
        val events = mutableListOf<String>()
        val (connection, client) = fixture(events, readTimeoutMillis = 60_000)
        try {
            connection.start()
            connection.awaitReceiveBlocked()
            val shutdown = helper()
            shutdown.track(connection)
            connection.a("TServer shutdown")
            Thread.sleep(50)
            connection.a(true, true, "official")
            awaitFixtureWorkers(connection)

            // 未经本收尾器强制收尾的记录不推定状态；后续 closeAll 会自然确认并清理。
            val result = shutdown.closeAll("TServer shutdown")
            assertEquals(0, result.forceFinalized)
            assertEquals(0, shutdown.trackedCount(), "已自然结束且 socket 已关闭的记录应在 closeAll 后清理")
        } finally {
            client.close()
        }
    }

    @Test
    fun `track ignores foreign connection types`() {
        val shutdown = helper()
        shutdown.track(null)
        shutdown.track(ShutdownFixtureNetwork(mutableListOf()))
        assertEquals(0, shutdown.trackedCount())
        val result = shutdown.closeAll("TServer shutdown")
        assertEquals(0, result.tracked)
        assertEquals(0, result.forceFinalized)
    }

    @Test
    fun `stubborn send worker fails the close and a retry succeeds after recovery`() {
        val events = mutableListOf<String>()
        val (connection, client) = blockedConnection(events, stubbornSendJoinMillis = 10_000)
        try {
            val shutdown = helper(naturalGraceMillis = 50, joinTimeoutMillis = 200)
            shutdown.track(connection)
            connection.a("TServer shutdown")
            val send = connection.sendWorker()

            // 官方收尾已关闭 socket，但发送线程未退出：有界 join 后必须如实失败。
            val started = System.nanoTime()
            val failure = assertThrows(IOException::class.java) { shutdown.closeAll("TServer shutdown") }
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(failure.message!!.contains("SendWorker-fixture"), failure.message)
            assertTrue(failure.message!!.contains("尚未退出"), failure.message)
            assertTrue(elapsedMillis < 5_000, "有界 join 不应等顽固线程结束，实际 ${elapsedMillis}ms")
            assertEquals(1, shutdown.trackedCount(), "失败后必须保留追踪记录供重试")
            assertTrue(send.isAlive)

            // 恢复：顽固线程结束后重试成功（官方已在收尾时置空 H/I）。
            send.join(10_000)
            val result = shutdown.closeAll("TServer shutdown")
            assertEquals(1, result.tracked)
            assertEquals(0, shutdown.trackedCount())
        } finally {
            connection.interruptWorkers()
            client.close()
        }
    }

    @Test
    fun `finalize exception is a failure and the record is kept for retry`() {
        val events = mutableListOf<String>()
        val (connection, client) = blockedConnection(events, failFinalize = true)
        try {
            val shutdown = helper(naturalGraceMillis = 50, joinTimeoutMillis = 200)
            shutdown.track(connection)
            connection.a("TServer shutdown")

            val failure = assertThrows(IOException::class.java) { shutdown.closeAll("TServer shutdown") }
            assertTrue(failure.message!!.contains("官方连接收尾失败"), failure.message)
            assertEquals(1, shutdown.trackedCount())
            assertTrue(events.none { it.startsWith("finalize:") }, "抛错的收尾不能算成功")
            assertTrue(connection.receiveWorker().isAlive)
            assertFalse(connection.socketClosed())
        } finally {
            connection.interruptWorkers()
            client.close()
        }
    }

    @Test
    fun `binding rejects a non official finalize signature`() {
        val failure = assertThrows(ReflectiveOperationException::class.java) {
            Official115ConnectionShutdown(ShutdownFixtureNetwork::class.java)
        }
        assertTrue(failure is NoSuchMethodException)
    }

    /** 等夹具的两个 worker 退出（官方收尾后的自然结果，不经过本收尾器的 join 逻辑）。 */
    private fun awaitFixtureWorkers(connection: ShutdownFixtureConnection, timeoutMillis: Long = 2_000) {
        listOf(connection.receiveWorker(), connection.sendWorker()).forEach { worker ->
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000
            while (worker.isAlive && System.nanoTime() < deadline) Thread.sleep(1)
            check(!worker.isAlive) { "夹具线程未退出：${worker.name}" }
        }
    }
}
