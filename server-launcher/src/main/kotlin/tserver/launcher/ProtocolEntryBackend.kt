package tserver.launcher

import tserver.room.*
import java.io.*
import java.net.*
import java.util.UUID
import java.util.concurrent.*

/** Minimal TCP entry: preregistration, selection dialog, keepalive and redirect. No game engine. */
internal class ProtocolEntryBackend(private val ref: RoomRef, port: Int, private val capacity: Int,
    private val defaultPool: String? = null,
    private val heartbeatNanos: Long = TimeUnit.SECONDS.toNanos(15),
    private val idleNanos: Long = TimeUnit.SECONDS.toNanos(60),
) : ConnectionTransport, AutoCloseable {
    init { require(heartbeatNanos > 0 && idleNanos > heartbeatNanos) }
    private val listener = ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(port), 32); soTimeout = 500 }
    private class Client(val socket: Socket, val id: ConnectionRef) {
        val outgoing = ArrayBlockingQueue<ByteArray>(16)
        @Volatile var registered = false
        @Volatile var selection: String? = null
        var waitingNotified = false
    }
    private val clients = ConcurrentHashMap<ConnectionRef, Client>()
    private val pool = ThreadPoolExecutor(0, capacity + 1, 15, TimeUnit.SECONDS, SynchronousQueue(),
        ThreadFactory { Thread(it, "protocol-entry").apply { isDaemon = true } })
    @Volatile private var closed = false
    val isOpen: Boolean get() = !closed && !listener.isClosed
    override val capabilities = setOf(RoomCapability.REDIRECT, RoomCapability.ENTRY_QUESTION)
    fun start() { pool.execute {
        while (!closed) try {
            val socket = listener.accept()
            if (clients.size >= capacity) { socket.close(); continue }
            socket.soTimeout = 200; socket.tcpNoDelay = true
            val client = Client(socket, ConnectionRef(ref, ConnectionId(UUID.randomUUID().toString())))
            clients[client.id] = client
            try { pool.execute { serve(client) } } catch (_: RejectedExecutionException) { clients.remove(client.id); socket.close() }
        } catch (_: SocketTimeoutException) { } catch (_: SocketException) { if (!closed) close() }
    } }
    private fun serve(client: Client) {
        val socket = client.socket
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        val output = BufferedOutputStream(socket.getOutputStream())
        var last = System.nanoTime()
        var lastPing = last
        var preregistered = false
        try {
            // Frame buffering survives socket timeouts occurring midway through a header or body.
            val pending = ByteArrayOutputStream()
            val scratch = ByteArray(8192)
            while (!closed && System.nanoTime() - last < idleNanos) {
                val now = System.nanoTime()
                if (client.registered && now - lastPing >= heartbeatNanos) {
                    if (!client.outgoing.offer(packet(108) { writeLong(System.currentTimeMillis()); writeByte(0) })) return
                    lastPing = now
                }
                while (true) { val bytes = client.outgoing.poll() ?: break; output.write(bytes); output.flush() }
                val count = try { input.read(scratch) } catch (_: SocketTimeoutException) { continue }
                if (count < 0) break
                pending.write(scratch, 0, count)
                var bytes = pending.toByteArray(); var offset = 0
                while (bytes.size - offset >= 8) {
                    val header = DataInputStream(ByteArrayInputStream(bytes, offset, bytes.size - offset))
                    val length = header.readInt(); val type = header.readInt()
                    require(length in 0..65536)
                    if (bytes.size - offset < length + 8) break
                    val payload = DataInputStream(ByteArrayInputStream(bytes, offset + 8, length))
                    last = System.nanoTime()
                    when (type) {
                        160 -> {
                            require(!preregistered)
                            payload.readUTF(); val version = payload.readInt(); require(version in 1..4)
                            preregistered = true
                            client.outgoing.offer(packet(161) {
                                writeUTF("com.corrodinggames.rts"); writeInt(1); writeInt(176); writeInt(176)
                                writeUTF("com.corrodinggames.rts.server"); writeUTF(UUID.randomUUID().toString()); writeInt(0)
                            })
                        }
                        110 -> {
                            require(preregistered && !client.registered)
                            client.registered = true
                            client.selection = defaultPool
                            if (defaultPool == null) question(client.id, "1", "输入目标房间池名称；输入 cancel 取消。")
                        }
                        118 -> {
                            require(client.registered); payload.readByte(); val questionId = payload.readInt()
                            val answer = payload.readUTF().trim()
                            when (questionId) {
                                1 -> if (defaultPool == null) {
                                    if (answer.equals("cancel", true)) return
                                    client.selection = PoolId(answer).value
                                }
                                WAITING_QUESTION_ID -> if (answer.equals("cancel", true)) return
                            }
                        }
                        108 -> client.outgoing.offer(packet(109) { writeLong(payload.readLong()); writeByte(1); writeByte(60) })
                        109 -> payload.readLong()
                        111 -> return
                    }
                    offset += length + 8
                }
                if (offset > 0) { bytes = bytes.copyOfRange(offset, bytes.size); pending.reset(); pending.write(bytes) }
                require(pending.size() <= 65544)
            }
        } catch (_: IOException) { } catch (_: IllegalArgumentException) { }
        finally { clients.remove(client.id); socket.close() }
    }
    /** 无可用目标时每个连接最多提示一次，失败后可在下一轮重试。 */
    fun notifyWaiting(ref: ConnectionRef, failure: RoomFailure?): RoomResult<Unit> {
        val client = clients[ref]?.takeIf { it.registered } ?: return RoomResult.Rejected(RoomFailure.STALE_CONNECTION)
        if (failure !in WAITABLE_FAILURES) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        synchronized(client) {
            if (client.waitingNotified) return RoomResult.Value(Unit)
            val result = question(ref, WAITING_QUESTION_ID.toString(), WAITING_TEXT)
            if (result is RoomResult.Value) client.waitingNotified = true
            return result
        }
    }

    fun selection(ref: ConnectionRef): String? = clients[ref]?.selection
    override fun snapshot(): List<ConnectionState> = clients.values.filter { it.registered }.map { ConnectionState(it.id, RoomRole.ENTRY, null) }
    override fun connection(ref: ConnectionRef): ConnectionState? = clients[ref]?.takeIf { it.registered }?.let { ConnectionState(ref, RoomRole.ENTRY, null) }
    override fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission {
        val client = clients[ref]?.takeIf { it.registered } ?: return RedirectSubmission.Rejected(RoomFailure.STALE_CONNECTION)
        return if (client.outgoing.offer(packet(178) { writeByte(0); writeInt(3); writeBoolean(false); writeInt(1); writeUTF(endpoint.wireAddress()) }))
            RedirectSubmission.Submitted else RedirectSubmission.Rejected(RoomFailure.LIMIT_REACHED)
    }
    override fun question(ref: ConnectionRef, questionId: String, text: String): RoomResult<Unit> {
        val client = clients[ref] ?: return RoomResult.Rejected(RoomFailure.STALE_CONNECTION)
        return if (client.outgoing.offer(packet(117) { writeByte(1); writeInt(questionId.toInt()); writeUTF(text) })) RoomResult.Value(Unit)
            else RoomResult.Rejected(RoomFailure.LIMIT_REACHED)
    }
    override fun close() {
        closed = true; listener.close(); clients.values.forEach { it.socket.close() }; clients.clear(); pool.shutdownNow()
    }
    companion object {
        internal const val WAITING_QUESTION_ID = 2
        internal const val WAITING_TEXT = "当前没有可加入的房间或服务暂不可用，正在自动等待。输入任意内容可关闭提示，输入 cancel 可退出。"
        private val WAITABLE_FAILURES = setOf(RoomFailure.NOT_READY, RoomFailure.NOT_FOUND, RoomFailure.FULL, RoomFailure.UNAVAILABLE,
            RoomFailure.INCOMPATIBLE, RoomFailure.STALE_ROOM, RoomFailure.EXPIRED)

        internal fun packet(type: Int, payload: DataOutputStream.() -> Unit): ByteArray {
            val body = ByteArrayOutputStream().also { DataOutputStream(it).use(payload) }.toByteArray()
            return ByteArrayOutputStream().also { DataOutputStream(it).use { out -> out.writeInt(body.size); out.writeInt(type); out.write(body) } }.toByteArray()
        }
    }
}
