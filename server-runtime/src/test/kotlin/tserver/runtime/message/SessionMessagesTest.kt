package tserver.runtime.message

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import java.util.concurrent.CompletionStage

class SessionMessagesTest {
    private val session = SessionId("session-a")
    private val generation = MatchGeneration(1L)

    private class FakeTransport(var room: MessageRoomSnapshot?) : MessageTransport {
        data class Sent(val target: MessageConnectionRef, val text: String)
        val sent = mutableListOf<Sent>()
        var snapshotCalls = 0
        var throwOn: (MessageConnectionRef, String) -> Boolean = { _, _ -> false }
        var rejectOn: (MessageConnectionRef, String) -> ChatSendFailure? = { _, _ -> null }
        override fun snapshot(): MessageRoomSnapshot? { snapshotCalls++; return room }
        override fun send(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult {
            if (throwOn(target, frame.text)) throw IllegalStateException("private engine details")
            rejectOn(target, frame.text)?.let { return ChatSendResult.Rejected(it) }
            sent += Sent(target, frame.text)
            return ChatSendResult.Submitted
        }
    }

    private fun ref(name: String, instance: String = "instance-a") =
        MessageConnectionRef(session, instance, PlayerId(name))

    private fun room(
        recipients: List<MessageConnectionRef> = listOf(ref("p1")),
        phase: EnginePhase = EnginePhase.LOBBY,
        generation: MatchGeneration = this.generation,
        instance: String = "instance-a",
    ) = MessageRoomSnapshot(session, instance, generation, phase, recipients)

    private fun accepted(sender: MessageSender, text: String, lifetime: MessageLifetime = MessageLifetime.Connection) =
        sender.submit(MessageRequest(text, MessageAudience.Broadcast, lifetime = lifetime)) as MessageSubmission.Accepted

    private fun completion(stage: CompletionStage<MessageDispatchReport>) =
        stage.toCompletableFuture().get(3, java.util.concurrent.TimeUnit.SECONDS)

    @Test
    fun `normal capacity leaves core reserve and one fifo preserves arrival order`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(
            capacity = 3, reservedCoreCapacity = 1, pendingPerOwner = 3,
            requestsPerSecond = 10, maxFrameLength = 20,
        ))
        val normal = service.sender("plugin", MessageGrants(broadcast = true))
        val core = service.sender("core", MessageGrants(broadcast = true), MessageLane.CORE)

        val first = accepted(normal, "first")
        val second = accepted(normal, "second")
        assertEquals(0, transport.snapshotCalls, "submit must not call transport")
        assertEquals(MessageFailure.QUEUE_FULL,
            (normal.broadcast("normal cannot consume reserve") as MessageSubmission.Rejected).reason)
        val third = accepted(core, "core")
        assertEquals(3, service.drain())
        assertEquals(listOf("first", "second", "core"), transport.sent.map { it.text })
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(first.completion).status)
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(third.completion).status)
        service.close()
    }

    @Test
    fun `owner close and re-registration invalidate only old generation`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport)
        val oldSender = service.sender("plugin", MessageGrants(broadcast = true))
        val old = accepted(oldSender, "old")
        oldSender.close()
        assertEquals(MessageFailure.OWNER_CLOSED,
            (oldSender.broadcast("denied") as MessageSubmission.Rejected).reason)
        val newSender = service.sender("plugin", MessageGrants(broadcast = true))
        val fresh = accepted(newSender, "new")

        service.drain()
        assertEquals(MessageFailure.OWNER_CLOSED, completion(old.completion).failure)
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(fresh.completion).status)
        assertEquals(listOf("new"), transport.sent.map { it.text })
        service.close()
    }

    @Test
    fun `closing a sender between drains stops its unfinished message`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2))
        val oldSender = service.sender("plugin", MessageGrants(broadcast = true))
        val old = accepted(oldSender, "abcd")
        assertEquals(1, service.drain(1))
        oldSender.close()
        val current = service.sender("plugin", MessageGrants(broadcast = true))
        val fresh = accepted(current, "new")
        service.drain()

        val oldReport = completion(old.completion)
        assertEquals(MessageDispatchStatus.PARTIAL, oldReport.status)
        assertEquals(MessageFailure.OWNER_CLOSED, oldReport.failure)
        assertEquals(1, oldReport.targets.single().submittedFrames)
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(fresh.completion).status)
        assertEquals(listOf("cd", "w", "ne"), transport.sent.map { it.text })
        service.close()
    }

    @Test
    fun `service close completes queued work with closed result`() {
        val service = SessionMessages(FakeTransport(room()))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val queued = accepted(sender, "pending")
        service.close()
        assertEquals(MessageFailure.SERVICE_CLOSED, completion(queued.completion).failure)
        assertEquals(MessageFailure.SERVICE_CLOSED,
            (sender.broadcast("after close") as MessageSubmission.Rejected).reason)
    }

    @Test
    fun `service close keeps already submitted target progress`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val pending = accepted(sender, "abcd")
        assertEquals(1, service.drain(1))
        service.close()
        val report = completion(pending.completion)
        assertEquals(MessageDispatchStatus.PARTIAL, report.status)
        assertEquals(MessageFailure.SERVICE_CLOSED, report.failure)
        assertEquals(1, report.targets.single().submittedFrames)
        assertEquals(listOf("cd"), transport.sent.map { it.text })
    }

    @Test
    fun `owner quota rate limit and active owner bound are enforced`() {
        var now = 10L
        val service = SessionMessages(FakeTransport(room()), MessageLimits(
            capacity = 4, reservedCoreCapacity = 1, pendingPerOwner = 1,
            maxOwners = 1, requestsPerSecond = 1,
        )) { now }
        val sender = service.sender("one", MessageGrants(broadcast = true))
        val first = accepted(sender, "first")
        assertEquals(MessageFailure.QUEUE_FULL,
            (sender.broadcast("pending limit") as MessageSubmission.Rejected).reason)
        assertThrows(IllegalStateException::class.java) {
            service.sender("two", MessageGrants(broadcast = true))
        }
        service.drain()
        assertEquals(MessageFailure.RATE_LIMITED,
            (sender.broadcast("rate limited") as MessageSubmission.Rejected).reason)
        now += 1_000_000_000L
        val second = accepted(sender, "next window")
        service.drain()
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(first.completion).status)
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(second.completion).status)
        service.close()
    }

    @Test
    fun `accepted completion is a read only view and empty broadcast is not a delivery`() {
        val transport = FakeTransport(room(emptyList()))
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val accepted = accepted(sender, "hello")
        val forged = accepted.completion.toCompletableFuture()
        assertTrue(forged.complete(MessageDispatchReport(accepted.id,
            MessageDispatchStatus.SUBMITTED, emptyList())))
        assertFalse(accepted.completion.toCompletableFuture().isDone)
        assertEquals(0, service.drain())
        assertEquals(MessageDispatchStatus.EMPTY, completion(accepted.completion).status)
        service.close()
    }

    @Test
    fun `drain work budget bounds empty batches that enqueue their successors`() {
        val service = SessionMessages(FakeTransport(room(emptyList())), MessageLimits(
            capacity = 8, reservedCoreCapacity = 1, requestsPerSecond = 1_000,
        ))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        var completed = 0
        fun enqueueNext() {
            val next = sender.broadcast("hello")
            if (next is MessageSubmission.Accepted) {
                next.completion.whenComplete { _, _ ->
                    completed++
                    if (completed < 300) enqueueNext()
                }
            }
        }
        enqueueNext()

        assertEquals(0, service.drain(maxFrames = 1))
        assertTrue(completed in 1..8, "一次 drain 不能因回调续队而无限推进")
        service.close()
    }

    @Test
    fun `newlines remain separate control free output lines`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 5, maxFramesPerMessage = 3))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val pending = accepted(sender, "help\r\nmap\nlist")
        assertEquals(3, service.drain())
        assertEquals(listOf("list", "map", "help"), transport.sent.map { it.text })
        assertTrue(transport.sent.all { frame -> frame.text.none { Character.isISOControl(it) } })
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(pending.completion).status)
        service.close()
    }

    @Test
    fun `other display orders can explicitly retain forward frame submission`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val request = sender.submit(MessageRequest("abcd", MessageAudience.Broadcast, newestFirstDisplay = false)) as MessageSubmission.Accepted
        service.drain()
        assertEquals(listOf("ab", "cd"), transport.sent.map { it.text })
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(request.completion).status)
        service.close()
    }

    @Test
    fun `only lobby and in match phases may send`() {
        val transport = FakeTransport(room(phase = EnginePhase.READY))
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val pending = accepted(sender, "hello")
        service.drain()
        assertEquals(MessageFailure.NOT_READY, completion(pending.completion).failure)
        assertTrue(transport.sent.isEmpty())
        service.close()
    }

    @Test
    fun `broadcast freezes recipients and reports partial target failures without blocking peers`() {
        val first = ref("p1")
        val second = ref("p2")
        val late = ref("p3")
        val transport = FakeTransport(room(listOf(first, second)))
        transport.rejectOn = { target, text ->
            if (target == first && text == "ab") ChatSendFailure.ENGINE_FAILURE else null
        }
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2, maxFramesPerMessage = 3))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val sent = accepted(sender, "abcd")
        assertEquals(1, service.drain(1))
        // 目标在首次分发时冻结；之后加入的连接才应被排除。
        transport.room = room(listOf(first, second, late))
        assertEquals(1, service.drain(1))
        assertEquals(1, service.drain(1))
        assertEquals(1, service.drain(1))
        val report = completion(sent.completion)
        assertEquals(MessageDispatchStatus.PARTIAL, report.status)
        assertEquals(listOf("cd", "cd", "ab"), transport.sent.map { it.text })
        assertEquals(1, report.targets.first { it.target == first }.submittedFrames)
        assertEquals(MessageFailure.SEND_FAILED, report.targets.first { it.target == first }.failure)
        assertTrue(report.targets.none { it.target == late })
        service.close()
    }

    @Test
    fun `match lifetime checks generation per drain but connection lifetime survives a new match`() {
        val target = ref("p1")
        val transport = FakeTransport(room(listOf(target)))
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val matchMessage = accepted(sender, "abcd", MessageLifetime.Match(generation))
        assertEquals(1, service.drain(1))
        transport.room = room(listOf(target), generation = MatchGeneration(2L))
        assertEquals(0, service.drain(1))
        val matchReport = completion(matchMessage.completion)
        assertEquals(MessageDispatchStatus.PARTIAL, matchReport.status)
        assertEquals(MessageFailure.STALE_MATCH, matchReport.failure)
        assertEquals(listOf("cd"), transport.sent.map { it.text })

        val connectionMessage = accepted(sender, "wxyz")
        assertEquals(1, service.drain(1))
        transport.room = room(listOf(target), generation = MatchGeneration(3L))
        assertEquals(1, service.drain(1))
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(connectionMessage.completion).status)
        assertEquals(listOf("cd", "yz", "wx"), transport.sent.map { it.text })
        service.close()
    }

    @Test
    fun `direct target checks current session instance and recipient identity`() {
        val old = ref("p1", "old-instance")
        val current = ref("p1", "new-instance")
        val transport = FakeTransport(room(listOf(current), instance = "new-instance"))
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(direct = true))
        val rejected = sender.send(old, "hello") as MessageSubmission.Accepted
        service.drain()
        assertEquals(MessageFailure.STALE_TARGET, completion(rejected.completion).failure)
        assertTrue(transport.sent.isEmpty())
        service.close()
    }

    @Test
    fun `frame budget is strict and same target messages remain fifo across drains`() {
        val target = ref("p1")
        val transport = FakeTransport(room(listOf(target)))
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val first = accepted(sender, "abcd")
        val second = accepted(sender, "xy")
        assertEquals(1, service.drain(1))
        assertEquals(listOf("cd"), transport.sent.map { it.text })
        assertEquals(1, service.drain(1))
        assertEquals(1, service.drain(1))
        assertEquals(listOf("cd", "ab", "xy"), transport.sent.map { it.text })
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(first.completion).status)
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(second.completion).status)
        service.close()
    }

    @Test
    fun `one batch reuses one room sample within a drain instead of scanning per frame`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        accepted(sender, "abcdef")
        assertEquals(3, service.drain())
        assertEquals(1, transport.snapshotCalls)
        service.close()
    }

    @Test
    fun `unicode code points stay whole and invalid or over fragmented text is rejected atomically`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxTextLength = 20, maxFrameLength = 2, maxFramesPerMessage = 3))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val unicode = accepted(sender, "😀a\tb")
        assertEquals(MessageFailure.INVALID_CONTENT,
            (sender.broadcast("bad\uD800") as MessageSubmission.Rejected).reason)
        assertEquals(MessageFailure.INVALID_CONTENT,
            (sender.broadcast("bad\u0001") as MessageSubmission.Rejected).reason)
        assertEquals(MessageFailure.INVALID_CONTENT,
            (sender.broadcast("abcdefgh") as MessageSubmission.Rejected).reason)
        assertEquals(3, service.drain())
        assertEquals(listOf("b", "a ", "😀"), transport.sent.map { it.text })
        assertTrue(transport.sent.all { frame -> frame.text.length <= 2 && frame.text.none { Character.isISOControl(it) } })
        assertEquals(MessageDispatchStatus.SUBMITTED, completion(unicode.completion).status)
        service.close()
    }

    @Test
    fun `transport exceptions are redacted and mapped to send failure`() {
        val target = ref("p1")
        val transport = FakeTransport(room(listOf(target)))
        transport.throwOn = { _, _ -> true }
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val pending = accepted(sender, "secret text")
        service.drain()
        val report = completion(pending.completion)
        assertEquals(MessageFailure.SEND_FAILED, report.failure)
        assertFalse(report.toString().contains("private engine details"))
        assertFalse(report.toString().contains("secret text"))
        service.close()
    }
}
