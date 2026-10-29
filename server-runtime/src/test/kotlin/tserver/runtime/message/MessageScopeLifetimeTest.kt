package tserver.runtime.message

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.game.*
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit

class MessageScopeLifetimeTest {
    private val session = SessionId("session-a")
    private val instance = "instance-a"
    private val generation = MatchGeneration(1)

    private class FakeTransport(var room: MessageRoomSnapshot?) : MessageTransport {
        val sent = mutableListOf<Pair<MessageConnectionRef, String>>()
        override fun snapshot(): MessageRoomSnapshot? = room
        override fun send(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult {
            sent += target to frame.text
            return ChatSendResult.Submitted
        }
    }

    private fun ref(name: String, instance: String = this.instance) =
        MessageConnectionRef(session, instance, PlayerId(name))

    private fun room(
        recipients: List<MessageConnectionRef> = listOf(ref("p1")),
        phase: EnginePhase = EnginePhase.IN_MATCH,
        generation: MatchGeneration = this.generation,
        instance: String = this.instance,
    ) = MessageRoomSnapshot(session, instance, generation, phase, recipients)

    private fun scope(phase: RoomPhase = RoomPhase.IN_MATCH, generation: Long = 1, instance: String = this.instance) =
        MessageScope(session.value, instance, generation, phase)

    private fun completion(stage: CompletionStage<MessageDispatchReport>) =
        stage.toCompletableFuture().get(3, TimeUnit.SECONDS)

    @Test
    fun `stage scope stops remaining frames after phase change and never revives`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2))
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val message = sender.submit(MessageRequest("abcd", MessageAudience.Broadcast,
            lifetime = MessageLifetime.Stage(scope()))) as MessageSubmission.Accepted
        assertEquals(1, service.drain(1))
        assertEquals(listOf("cd"), transport.sent.map { it.second })

        // 同一代的阶段回到战役室：旧阶段作用域立即失效。
        transport.room = room(phase = EnginePhase.LOBBY)
        assertEquals(0, service.drain(1))
        val report = completion(message.completion)
        assertEquals(MessageDispatchStatus.PARTIAL, report.status)
        assertEquals(MessageFailure.STALE_MATCH, report.failure)
        assertEquals(1, report.targets.single().submittedFrames)

        // 再回到同一代的对局也不能让旧消息复活。
        transport.room = room()
        assertEquals(0, service.drain(1))
        assertEquals(listOf("cd"), transport.sent.map { it.second })
        service.close()
    }

    @Test
    fun `stage scope expires across generations even when the phase repeats`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val queued = sender.submit(MessageRequest("公告", MessageAudience.Broadcast,
            lifetime = MessageLifetime.Stage(scope()))) as MessageSubmission.Accepted
        // 返厅后再次开局：代次推进、阶段同样是 IN_MATCH，旧作用域不能复活。
        transport.room = room(generation = MatchGeneration(2))
        assertEquals(0, service.drain())
        val report = completion(queued.completion)
        assertEquals(MessageDispatchStatus.REJECTED, report.status)
        assertEquals(MessageFailure.STALE_MATCH, report.failure)
        assertTrue(transport.sent.isEmpty())
        service.close()
    }

    @Test
    fun `stage scope validates session and instance and direct target stays in scope`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(direct = true, broadcast = true))
        // 其他实例的作用域结构有效，但派发前的快照比对必须拒绝。
        val otherInstance = sender.submit(MessageRequest("x", MessageAudience.Broadcast,
            lifetime = MessageLifetime.Stage(scope(instance = "other-instance")))) as MessageSubmission.Accepted
        assertEquals(MessageFailure.STALE_TARGET,
            (sender.submit(MessageRequest("x", MessageAudience.Direct(ref("p1", "other-instance")),
                lifetime = MessageLifetime.Stage(scope())))
                as MessageSubmission.Rejected).reason)
        assertEquals(MessageFailure.STALE_MATCH,
            (sender.submit(MessageRequest("x", MessageAudience.Broadcast,
                lifetime = MessageLifetime.Stage(scope(instance = ""))))
                as MessageSubmission.Rejected).reason)
        assertEquals(0, service.drain())
        assertEquals(MessageFailure.STALE_MATCH, completion(otherInstance.completion).failure)
        assertTrue(transport.sent.isEmpty())
        service.close()
    }

    @Test
    fun `connection lifetime still binds the acceptor connection and instance`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 2))
        val sender = service.sender("plugin", MessageGrants(direct = true))
        // 省略作用域（默认连接寿命）跨阶段仍可发送，但目标重连后旧连接必须失效。
        val connection = sender.send(ref("p1"), "hello") as MessageSubmission.Accepted
        transport.room = room(phase = EnginePhase.LOBBY, instance = "new-instance",
            recipients = listOf(ref("p1", "new-instance")))
        assertEquals(0, service.drain())
        assertEquals(MessageFailure.STALE_TARGET, completion(connection.completion).failure)
        assertTrue(transport.sent.isEmpty())
        service.close()
    }
}
