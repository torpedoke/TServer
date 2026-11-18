package tserver.headless.official115

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.IdentityHashMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** 独立控制连接；调用时 8 字节 TXJSMD1 前缀已经消费，原版游戏连接不会进入此处理器。 */
fun interface Official115DirectModSyncHandler {
    fun handle(socket: Socket)
    fun handleV2(socket: Socket) { socket.close() }
    fun handleV3(socket: Socket) { socket.close() }
    fun handleV4(socket: Socket) { socket.close() }
}

/** 官方 accept 的窄接点：UDP 不动，TCP 只在安装处理器时使用独立入口。 */
internal object Official115DirectModSync {
    private data class Binding(val handler: Official115DirectModSyncHandler, val gateways: MutableMap<ServerSocket, GamePortModSyncIngress>)
    private val bindings = IdentityHashMap<Any, Binding>()

    fun install(owner: Any, handler: Official115DirectModSyncHandler) = synchronized(bindings) {
        check(!bindings.containsKey(owner)) { "Direct mod sync already installed" }
        bindings[owner] = Binding(handler, IdentityHashMap())
    }

    fun clear(owner: Any) {
        val old = synchronized(bindings) { bindings.remove(owner) }
        old?.gateways?.values?.forEach { it.close() }
    }

    @JvmStatic
    fun accept(server: ServerSocket, owner: Any, udp: Boolean): Socket {
        if (udp) return server.accept()
        val ingress = synchronized(bindings) {
            bindings[owner]?.let { binding ->
                binding.gateways.getOrPut(server) { GamePortModSyncIngress(server, binding.handler) }
            }
        }
        return ingress?.acceptGame() ?: server.accept()
    }
}

/** 接收、前缀分类与文件 IO 分离；慢速同步不会占用官方 accept/网络/游戏线程。 */
internal class GamePortModSyncIngress(
    private val server: ServerSocket,
    private val handler: Official115DirectModSyncHandler,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val stopped = java.util.concurrent.CountDownLatch(1)
    private val games = ArrayBlockingQueue<Socket>(32)
    private val pending = ConcurrentHashMap.newKeySet<Socket>()
    private fun workers(name: String, count: Int, queue: Int) = ThreadPoolExecutor(
        count, count, 0, TimeUnit.SECONDS, ArrayBlockingQueue(queue),
        { task -> Thread(task, name).apply { isDaemon = true; contextClassLoader = GamePortModSyncIngress::class.java.classLoader } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val classifiers = workers("tserver-modsync-classify", 4, 32)
    private val controls = workers("tserver-modsync-control", 2, 16)
    private val transfers = workers("tserver-modsync-direct", 4, 8)
    private val deadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1, { task ->
        Thread(task, "tserver-modsync-deadline").apply { isDaemon = true; contextClassLoader = GamePortModSyncIngress::class.java.classLoader }
    }).apply { removeOnCancelPolicy = true }
    private val receiver = Thread({
        try {
            while (!closed.get() && !server.isClosed) {
                val socket = server.accept()
                pending.add(socket)
                try { classifiers.execute { classify(socket) } }
                catch (_: java.util.concurrent.RejectedExecutionException) { discard(socket) }
            }
        } catch (_: java.io.IOException) {
            // The official listener owns shutdown. Wake the official accept loop below.
        } finally { close() }
    }, "tserver-modsync-accept").apply {
        isDaemon = true
        contextClassLoader = GamePortModSyncIngress::class.java.classLoader
    }
    init { receiver.start() }

    fun acceptGame(): Socket {
        while (!closed.get() && !server.isClosed) {
            val socket = try { games.poll(100, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw SocketException("Accept interrupted") }
            if (socket != null) { pending.remove(socket); return socket }
        }
        throw SocketException("Game listener closed")
    }

    private fun classify(socket: Socket) {
        try {
            val input = socket.getInputStream()
            val prefix = ByteArray(MAGIC.size)
            var count = 0
            var protocolVersion = 1
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            // A client that waits for the server's first packet still reaches the original handshake.
            socket.soTimeout = 1_000
            while (count < MAGIC.size) {
                val value = try { input.read() } catch (_: SocketTimeoutException) {
                    if (count == 0) { deliverGame(socket, prefix, 0); return }
                    if (System.nanoTime() >= until) { discard(socket); return }
                    continue
                }
                if (value < 0) { discard(socket); return }
                prefix[count] = value.toByte()
                count++
                if (count == 7 && value in '1'.code..'4'.code) protocolVersion = value - '0'.code
                else if (prefix[count - 1] != MAGIC[count - 1]) { deliverGame(socket, prefix, count); return }
                if (System.nanoTime() >= until) { discard(socket); return }
            }
            socket.soTimeout = 5_000
            socket.tcpNoDelay = true
            // Keep manifest/error control requests responsive while all file slots are busy.
            val header = ByteArray(8)
            for (index in header.indices) {
                val remaining = until - System.nanoTime()
                if (remaining <= 0) { discard(socket); return }
                socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1).toInt()
                val value = input.read()
                if (value < 0) { discard(socket); return }
                header[index] = value.toByte()
            }
            socket.soTimeout = 5_000
            val frame = java.nio.ByteBuffer.wrap(header)
            val length = frame.int
            val kind = frame.int
            val workers = if (kind == 3 && length == 40) transfers else controls
            val progress = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
            val expiry = deadlines.schedule({ discard(socket) }, 30, TimeUnit.MINUTES)
            val idle = deadlines.scheduleAtFixedRate({
                if (System.nanoTime() - progress.get() > TimeUnit.SECONDS.toNanos(60)) discard(socket)
            }, 15, 15, TimeUnit.SECONDS)
            try {
                workers.execute {
                    // Socket read timeouts do not bound blocked writes. Track actual output progress.
                    try {
                        val replay = ReplaySocket(socket, header)
                        val monitored = object : DelegatingSocket(replay) {
                            private val output = object : java.io.FilterOutputStream(replay.getOutputStream()) {
                                override fun write(value: Int) { out.write(value); progress.set(System.nanoTime()) }
                                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                                    out.write(bytes, offset, length); progress.set(System.nanoTime())
                                }
                            }
                            override fun getOutputStream() = output
                        }
                        monitored.use { when (protocolVersion) { 2 -> handler.handleV2(it); 3 -> handler.handleV3(it); 4 -> handler.handleV4(it); else -> handler.handle(it) } }
                    }
                    catch (_: Exception) { /* The protocol handler owns error frames; disconnected peers are normal. */ }
                    finally { expiry.cancel(false); idle.cancel(false); discard(socket) }
                }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                expiry.cancel(false)
                idle.cancel(false)
                val busyDeadline = deadlines.schedule({ discard(socket) }, 1, TimeUnit.SECONDS)
                try { socket.getOutputStream().write(BUSY_FRAME) }
                finally { busyDeadline.cancel(false); discard(socket) }
            }
        } catch (_: Exception) { discard(socket) }
    }

    private fun deliverGame(socket: Socket, bytes: ByteArray, count: Int) {
        socket.soTimeout = 0
        val replay = if (count == 0) socket else ReplaySocket(socket, bytes.copyOf(count))
        // Track the wrapper while queued so close reaches the actual socket.
        pending.remove(socket)
        pending.add(replay)
        if (closed.get() || !games.offer(replay)) discard(replay)
    }

    private fun discard(socket: Socket) { pending.remove(socket); runCatching { socket.close() } }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            try {
                // Kotlin toList() specializes size==1 then calls iterator.next(); this concurrent set may shrink between them.
                // The weakly consistent iterator supports concurrent removals and discard closes every observed socket.
                val sockets = pending.iterator()
                while (sockets.hasNext()) discard(sockets.next())
                games.clear()
                classifiers.shutdownNow()
                controls.shutdownNow()
                transfers.shutdownNow()
                deadlines.shutdownNow()
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                listOf(classifiers, controls, transfers, deadlines).forEach {
                    val remaining = until - System.nanoTime()
                    if (remaining > 0) it.awaitTermination(remaining, TimeUnit.NANOSECONDS)
                }
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            finally { stopped.countDown() }
        } else if (Thread.currentThread() !== receiver) {
            try { stopped.await(5, TimeUnit.SECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
    }

    companion object {
        val MAGIC = "TXJSMD1\n".toByteArray(Charsets.US_ASCII)
        val MAGIC_V2 = "TXJSMD2\n".toByteArray(Charsets.US_ASCII)
        val MAGIC_V3 = "TXJSMD3\n".toByteArray(Charsets.US_ASCII)
        private val BUSY_FRAME = java.nio.ByteBuffer.allocate(16).putInt(8).putInt(4).putInt(4)
            .put("BUSY".toByteArray(Charsets.US_ASCII)).array()
    }
}

/** Delegate all socket operations used by the official connection and its receive/send workers. */
private open class DelegatingSocket(protected val actual: Socket) : Socket() {
    override fun getInputStream(): InputStream = actual.getInputStream()
    override fun getOutputStream() = actual.getOutputStream()
    override fun getInetAddress(): InetAddress = actual.inetAddress
    override fun getLocalAddress(): InetAddress = actual.localAddress
    override fun getPort() = actual.port
    override fun getLocalPort() = actual.localPort
    override fun getRemoteSocketAddress(): SocketAddress = actual.remoteSocketAddress
    override fun getLocalSocketAddress(): SocketAddress = actual.localSocketAddress
    override fun setSoTimeout(timeout: Int) { actual.soTimeout = timeout }
    override fun getSoTimeout() = actual.soTimeout
    override fun setTcpNoDelay(on: Boolean) { actual.tcpNoDelay = on }
    override fun getTcpNoDelay() = actual.tcpNoDelay
    override fun setKeepAlive(on: Boolean) { actual.keepAlive = on }
    override fun getKeepAlive() = actual.keepAlive
    override fun setSendBufferSize(size: Int) { actual.sendBufferSize = size }
    override fun getSendBufferSize() = actual.sendBufferSize
    override fun setReceiveBufferSize(size: Int) { actual.receiveBufferSize = size }
    override fun getReceiveBufferSize() = actual.receiveBufferSize
    override fun isConnected() = actual.isConnected
    override fun isBound() = actual.isBound
    override fun isClosed() = actual.isClosed
    override fun isInputShutdown() = actual.isInputShutdown
    override fun isOutputShutdown() = actual.isOutputShutdown
    override fun shutdownInput() = actual.shutdownInput()
    override fun shutdownOutput() = actual.shutdownOutput()
    override fun close() = actual.close()
    override fun toString() = actual.toString()
}

private class ReplaySocket(actual: Socket, prefix: ByteArray) : DelegatingSocket(actual) {
    private val input = SequenceInputStream(ByteArrayInputStream(prefix), actual.getInputStream())
    override fun getInputStream(): InputStream = input
}
