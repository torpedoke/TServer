package tserver.launcher.entry

import tserver.api.room.*
import tserver.room.*
import tserver.headless.official115.Official115RegistrationMetadataCodec as RegistrationMetadataCodec
import java.io.*
import java.net.*
import java.util.UUID
import java.util.concurrent.*

internal class ProtocolEntryBackend(
    private val port: Int, private val capacity: Int,
    private val heartbeatNanos: Long = TimeUnit.SECONDS.toNanos(15),
    private val idleNanos: Long = TimeUnit.SECONDS.toNanos(60),
    private val serverNamespace: String = UUID.randomUUID().toString(),
) : RoomComponent {
    init { require(capacity > 0 && heartbeatNanos > 0 && idleNanos > heartbeatNanos) }
    private val owner = Thread.currentThread()
    private fun checkThread() { check(Thread.currentThread() === owner) }
    private class Answer(val id: Int, val text: String)
    private class Client(val socket: Socket, val ref: ConnectionRef) {
        val outgoing = ArrayBlockingQueue<ByteArray>(16)
        val incoming = ArrayBlockingQueue<Answer>(4)
        @Volatile var identity: ConnectionIdentity? = null
        val registered: Boolean get() = identity != null
        @Volatile var closing = false
        var redirected = false
        var nextId = 1L
        var pending: RoomQuestionTicket? = null
    }
    private class Question(val id: Int, val limits: RoomAnswerLimits) {
        var result: RoomQuestionState = RoomQuestionState.Pending
        var completed = 0L
    }
    private val clients = ConcurrentHashMap<ConnectionRef, Client>()
    private val questions = linkedMapOf<RoomQuestionTicket, Question>()
    private val pool = ThreadPoolExecutor(0, capacity + 1, 15, TimeUnit.SECONDS, SynchronousQueue(),
        ThreadFactory { Thread(it, "protocol-entry").apply { isDaemon = true } })
    private var listener: ServerSocket? = null
    private lateinit var context: RoomComponentContext
    private var started = false
    @Volatile private var closed = false
    private var cached: List<ConnectionRef>? = null
    val isOpen: Boolean get() { checkThread(); return !closed && listener?.isClosed == false }

    /** Safe on any thread; publishes one immutable snapshot only after complete packet-110 validation. */
    fun identity(ref: ConnectionRef): ConnectionIdentity? =
        if (closed) null else clients[ref]?.takeUnless { it.closing }?.identity

    private val connectionCapability = object : RoomConnectionCapability {
        override fun connections(): List<ConnectionRef>? { checkThread(); return cached }
        override fun disconnect(connection: ConnectionRef, reason: RoomDisconnectReason): RoomResult<Unit> {
            checkThread()
            val client = client(connection) ?: return RoomResult.Rejected(RoomFailure.STALE_CONNECTION)
            client.closing = true
            return RoomResult.Value(Unit)
        }
    }
    private val questionCapability = object : RoomQuestionCapability {
        override fun ask(connection: ConnectionRef, prompt: RoomQuestionPrompt): RoomQuestionSubmission {
            checkThread()
            if (!context.isAdmissionOpen || closed) return RoomQuestionSubmission.Rejected(RoomQuestionFailure.NOT_READY)
            val client = client(connection)?.takeUnless { it.redirected }
                ?: return RoomQuestionSubmission.Rejected(RoomQuestionFailure.STALE_CONNECTION)
            if (client.pending != null) return RoomQuestionSubmission.Rejected(RoomQuestionFailure.QUESTION_OUTSTANDING)
            if (client.nextId > Int.MAX_VALUE) {
                client.closing = true
                return RoomQuestionSubmission.Rejected(RoomQuestionFailure.IDS_EXHAUSTED)
            }
            val id = client.nextId++.toInt()
            val bytes = packet(117) { writeByte(1); writeInt(id); writeUTF(prompt.text) }
            if (!client.outgoing.offer(bytes)) return RoomQuestionSubmission.Rejected(RoomQuestionFailure.QUEUE_FULL)
            val ticket = RoomQuestionTicket(connection, UUID.randomUUID().toString())
            questions[ticket] = Question(id, prompt.limits)
            client.pending = ticket
            return RoomQuestionSubmission.Asked(ticket)
        }
        override fun poll(ticket: RoomQuestionTicket): RoomQuestionState {
            checkThread()
            val question = questions[ticket] ?: return RoomQuestionState.Closed(RoomQuestionClosure.UNKNOWN_TICKET)
            val result = question.result
            if (result != RoomQuestionState.Pending) questions.remove(ticket)
            return result
        }
        override fun withdraw(ticket: RoomQuestionTicket) {
            checkThread()
            if (ticket !in questions) return
            finish(ticket, RoomQuestionState.Closed(RoomQuestionClosure.WITHDRAWN))
        }
    }
    private val redirectCapability = object : RoomRedirectCapability {
        override fun redirect(connection: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission {
            checkThread()
            val client = client(connection)?.takeUnless { it.redirected }
                ?: return RedirectSubmission.Rejected(RoomFailure.STALE_CONNECTION)
            if (!client.outgoing.offer(packet(178) { writeByte(0); writeInt(3); writeBoolean(false); writeInt(1); writeUTF(endpoint.wireAddress()) }))
                return RedirectSubmission.Rejected(RoomFailure.LIMIT_REACHED)
            client.redirected = true
            client.pending?.let { finish(it, RoomQuestionState.Closed(RoomQuestionClosure.REDIRECTED)) }
            return RedirectSubmission.Submitted
        }
    }
    val transport: ConnectionTransport = object : ConnectionTransport {
        override val capabilities = setOf(RoomCapability.REDIRECT, RoomCapability.ENTRY_QUESTION)
        override fun snapshot(): List<ConnectionState>? { checkThread(); return cached?.map { ConnectionState(it, RoomRole.ENTRY, null) } }
        override fun connection(ref: ConnectionRef): ConnectionState? { checkThread(); return client(ref)?.let { ConnectionState(ref, RoomRole.ENTRY, null) } }
        override fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint) = redirectCapability.redirect(ref, endpoint)
    }

    override fun start(context: RoomComponentContext) {
        checkThread()
        this.context = context
        listener = ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(port), 32); soTimeout = 200 }
        context.publish(StandardRoomCapabilityContracts.CONNECTION, connectionCapability)
        context.publish(StandardRoomCapabilityContracts.QUESTION, questionCapability)
        context.publish(StandardRoomCapabilityContracts.REDIRECT, redirectCapability)
        context.publish(StandardRoomCapabilityContracts.CONNECTION_IDENTITY, object : RoomConnectionIdentityCapability {
            override fun identity(connection: ConnectionRef): ConnectionIdentity? { checkThread(); return this@ProtocolEntryBackend.identity(connection) }
        })
    }

    override fun step() {
        checkThread()
        if (closed) return
        if (!started && context.isAdmissionOpen) {
            started = true
            val room = context.room
            pool.execute {
                while (!closed) try {
                    val socket = requireNotNull(listener).accept()
                    if (clients.size >= capacity) { socket.close(); continue }
                    socket.soTimeout = 200
                    socket.tcpNoDelay = true
                    val client = Client(socket, ConnectionRef(room, ConnectionId(UUID.randomUUID().toString())))
                    clients[client.ref] = client
                    try { pool.execute { serve(client) } }
                    catch (_: RejectedExecutionException) { clients.remove(client.ref); socket.close() }
                } catch (_: SocketTimeoutException) { }
                catch (_: SocketException) { break }
            }
        }
        check(listener?.isClosed == false) { "Entry listener unavailable" }
        val now = System.nanoTime()
        if (!context.isAdmissionOpen) {
            clients.values.forEach { it.closing = true }
            cached = null
            return
        }
        clients.values.forEach { client ->
            repeat(4) {
                val answer = client.incoming.poll() ?: return@repeat
                val ticket = client.pending ?: return@repeat
                val question = questions[ticket] ?: return@repeat
                if (answer.id != question.id) return@repeat
                val text = answer.text
                val invalid = text.length > question.limits.maxChars || text.toByteArray(Charsets.UTF_8).size > question.limits.maxUtf8Bytes ||
                    text.any { Character.isISOControl(it) } || text.indices.any { index ->
                        val char = text[index]
                        Character.isHighSurrogate(char) && (index + 1 == text.length || !Character.isLowSurrogate(text[index + 1])) ||
                            Character.isLowSurrogate(char) && (index == 0 || !Character.isHighSurrogate(text[index - 1]))
                    }
                finish(ticket, if (invalid) RoomQuestionState.Closed(RoomQuestionClosure.REJECTED_INPUT) else RoomQuestionState.Answered(text))
            }
        }
        questions.entries.toList().forEach { (ticket, question) ->
            if (client(ticket.connection) == null && question.result !is RoomQuestionState.Closed)
                finish(ticket, RoomQuestionState.Closed(RoomQuestionClosure.DISCONNECTED))
        }
        questions.entries.removeIf { it.value.result != RoomQuestionState.Pending && now - it.value.completed > TimeUnit.SECONDS.toNanos(30) }
        cached = java.util.Collections.unmodifiableList(clients.values.filter { it.registered && !it.closing }.map { it.ref })
    }

    private fun client(ref: ConnectionRef) = clients[ref]?.takeIf { it.registered && !it.closing }
    private fun finish(ticket: RoomQuestionTicket, result: RoomQuestionState) {
        val question = questions[ticket] ?: return
        question.result = result
        question.completed = System.nanoTime()
        clients[ticket.connection]?.takeIf { it.pending == ticket }?.pending = null
        val completed = questions.entries.filter { it.key.connection == ticket.connection && it.value.result != RoomQuestionState.Pending }
        completed.dropLast(4).forEach { questions.remove(it.key) }
    }

    private fun serve(client: Client) {
        val socket = client.socket
        try {
            val input = socket.getInputStream()
            val output = BufferedOutputStream(socket.getOutputStream())
            val pending = ByteArrayOutputStream()
            val scratch = ByteArray(8192)
            var preregistered = false
            var last = System.nanoTime()
            var lastPing = last
            while (!closed && !client.closing && System.nanoTime() - last < idleNanos) {
                val now = System.nanoTime()
                if (client.registered && now - lastPing >= heartbeatNanos) {
                    if (!client.outgoing.offer(packet(108) { writeLong(System.currentTimeMillis()); writeByte(0) })) return
                    lastPing = now
                }
                repeat(16) { client.outgoing.poll()?.let { output.write(it); output.flush() } }
                val count = try { input.read(scratch) } catch (_: SocketTimeoutException) { continue }
                if (count < 0) break
                pending.write(scratch, 0, count)
                var bytes = pending.toByteArray()
                var offset = 0
                while (bytes.size - offset >= 8) {
                    val header = DataInputStream(ByteArrayInputStream(bytes, offset, bytes.size - offset))
                    val length = header.readInt()
                    val type = header.readInt()
                    require(length in 0..65536)
                    if (!client.registered || type == 110) require(length <= RegistrationMetadataCodec.MAX_PACKET_BYTES)
                    if (bytes.size - offset < length + 8) break
                    val payload = DataInputStream(ByteArrayInputStream(bytes, offset + 8, length))
                    last = System.nanoTime()
                    when (type) {
                        160 -> {
                            require(!preregistered)
                            payload.readUTF()
                            require(payload.readInt() in 1..4)
                            preregistered = true
                            if (!client.outgoing.offer(packet(161) {
                                writeUTF("com.corrodinggames.rts"); writeInt(1); writeInt(176); writeInt(176)
                                writeUTF("com.corrodinggames.rts.server"); writeUTF(serverNamespace); writeInt(0)
                            })) return
                        }
                        110 -> {
                            require(preregistered && !client.registered)
                            val metadata = RegistrationMetadataCodec.decode(bytes.copyOfRange(offset + 8, offset + 8 + length))
                            client.identity = ConnectionIdentity(metadata.claimedName, metadata.clientFingerprint)
                        }
                        118 -> {
                            require(client.registered)
                            require(payload.readUnsignedByte() == 1)
                            val answer = Answer(payload.readInt(), payload.readUTF())
                            require(payload.available() == 0)
                            if (!client.incoming.offer(answer)) return
                        }
                        108 -> if (!client.outgoing.offer(packet(109) { writeLong(payload.readLong()); writeByte(1); writeByte(60) })) return
                        109 -> payload.readLong()
                        111 -> return
                    }
                    offset += length + 8
                }
                if (offset > 0) { bytes = bytes.copyOfRange(offset, bytes.size); pending.reset(); pending.write(bytes) }
                require(pending.size() <= 65544)
            }
        } catch (_: IOException) { } catch (_: IllegalArgumentException) { }
        finally {
            client.closing = true
            client.identity = null
            client.incoming.clear()
            client.outgoing.clear()
            clients.remove(client.ref)
            socket.close()
        }
    }

    override fun close(context: RoomCleanupContext) {
        checkThread()
        closed = true
        listener?.close()
        clients.values.forEach { it.socket.close() }
        pool.shutdownNow()
        if (!pool.isTerminated) throw RoomComponentClosePendingException()
        clients.clear()
        questions.clear()
        cached = null
    }
    companion object {
        val DEFINITION = RoomComponentDefinition(StandardRoomComponents.ENTRY_PROTOCOL,
            setOf(StandardRoomCapabilityContracts.CONNECTION, StandardRoomCapabilityContracts.QUESTION, StandardRoomCapabilityContracts.REDIRECT, StandardRoomCapabilityContracts.CONNECTION_IDENTITY), admissionCritical = true)
        internal fun packet(type: Int, payload: DataOutputStream.() -> Unit): ByteArray {
            val body = ByteArrayOutputStream().also { DataOutputStream(it).use(payload) }.toByteArray()
            return ByteArrayOutputStream().also { DataOutputStream(it).use { out -> out.writeInt(body.size); out.writeInt(type); out.write(body) } }.toByteArray()
        }
    }
}
