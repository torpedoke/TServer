package tserver.runtime.message

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageColor
import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.PluginMessageFailure
import tserver.api.PluginMessageStatus
import tserver.api.PluginMessageSubmission
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.game.*
import java.util.concurrent.CompletionStage
import java.util.concurrent.TimeUnit

class PluginMessageBridgeTest {
    private val session = SessionId("session-a")
    private val instance = "instance-a"
    private val generation = MatchGeneration(1)

    private class FakeTransport(var room: MessageRoomSnapshot?) : MessageTransport {
        data class Sent(val target: MessageConnectionRef, val frame: ChatFrame)
        val sent = mutableListOf<Sent>()
        var rejectOn: (MessageConnectionRef, String) -> ChatSendFailure? = { _, _ -> null }
        override fun snapshot(): MessageRoomSnapshot? = room
        override fun send(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult {
            rejectOn(target, frame.text)?.let { return ChatSendResult.Rejected(it) }
            sent += Sent(target, frame)
            return ChatSendResult.Submitted
        }
    }

    private fun ref(name: String, instance: String = this.instance) =
        MessageConnectionRef(session, instance, PlayerId(name))

    private fun room(
        recipients: List<MessageConnectionRef> = listOf(ref("p1")),
        phase: EnginePhase = EnginePhase.LOBBY,
        generation: MatchGeneration = this.generation,
        instance: String = this.instance,
    ) = MessageRoomSnapshot(session, instance, generation, phase, recipients)

    private fun scope(phase: RoomPhase = RoomPhase.LOBBY, generation: Long = 1, instance: String = this.instance) =
        MessageScope(session.value, instance, generation, phase)

    private fun accepted(submission: PluginMessageSubmission): PluginMessageSubmission.Accepted =
        submission as PluginMessageSubmission.Accepted

    private fun completion(stage: CompletionStage<tserver.api.PluginMessageReport>) =
        stage.toCompletableFuture().get(3, TimeUnit.SECONDS)

    @Test
    fun `plugin blocks preserve reading order after splitting for newest first display`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 3))
        val bridge = PluginMessageBridge(service.sender("plugin", MessageGrants(direct = true, broadcast = true)),
            MessageGrants(direct = true, broadcast = true), { scope() }) { true }
        try {
            val request = accepted(bridge.toPlayer(MessageTarget(session.value, instance, "p1"), RoomMessage("abcdef\n结束", null)))
            service.drain()
            assertEquals(listOf("abc", "def", "结束"), transport.sent.map { it.frame.text }.asReversed())
            assertEquals(PluginMessageStatus.SUBMITTED, completion(request.completion).status)
        } finally { bridge.close(); service.close() }
    }

    @Test
    fun `custom labels propagate to every frame and malformed labels are rejected`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport, MessageLimits(maxFrameLength = 3))
        val bridge = PluginMessageBridge(service.sender("labels", MessageGrants(direct = true, broadcast = true)),
            MessageGrants(direct = true, broadcast = true), { scope() }) { true }
        try {
            val direct = accepted(bridge.toPlayer(MessageTarget(session.value, instance, "p1"),
                RoomMessage("abcdef", null, MessageColor.GREEN, "领取成功")))
            val broadcast = accepted(bridge.toRoom(RoomMessage("xyz", null, senderLabel = "公告")))
            for (bad in listOf("", "   ", "a\nb", "a\u202Eb", "x".repeat(65), "\uD800")) {
                assertEquals(PluginMessageFailure.INVALID_CONTENT,
                    (bridge.toRoom(RoomMessage("body", null, senderLabel = bad)) as PluginMessageSubmission.Rejected).reason)
            }
            service.drain()
            assertEquals(listOf("领取成功", "领取成功", "公告"),
                transport.sent.map { (it.frame.appearance as MessageAppearance.ServerLabel).label })
            assertEquals(PluginMessageStatus.SUBMITTED, completion(direct.completion).status)
            assertEquals(PluginMessageStatus.SUBMITTED, completion(broadcast.completion).status)
        } finally { bridge.close(); service.close() }
    }

    @Test
    fun `metadata grants default to none and reject unknown or empty items`() {
        assertEquals(MessageGrants(), PluginMessageAccess.parse(null))
        assertEquals(MessageGrants(), PluginMessageAccess.parse("  "))
        assertEquals(MessageGrants(direct = true, broadcast = true), PluginMessageAccess.parse("direct,broadcast"))
        assertEquals(MessageGrants(broadcast = true), PluginMessageAccess.parse(" broadcast "))
        assertThrows(IllegalArgumentException::class.java) { PluginMessageAccess.parse("admin") }
        assertThrows(IllegalArgumentException::class.java) { PluginMessageAccess.parse("direct,") }
    }

    @Test
    fun `plugin messages use server label explicit colors and api targets only`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(direct = true, broadcast = true))
        val bridge = PluginMessageBridge(sender, MessageGrants(direct = true, broadcast = true), { scope() }) { true }
        try {
            val broadcast = accepted(bridge.toRoom(RoomMessage("公告", null, MessageColor.GREEN)))
            val direct = accepted(bridge.toPlayer(MessageTarget(session.value, instance, "p1"),
                RoomMessage("欢迎", scope = scope())))
            assertEquals(2, service.drain())
            assertEquals(listOf("公告", "欢迎"), transport.sent.map { it.frame.text })
            assertEquals(MessageAppearance.ServerLabel(ChatColor.GREEN), transport.sent.first().frame.appearance)
            assertEquals(MessageAppearance.ServerLabel(ChatColor.DEFAULT), transport.sent.last().frame.appearance)
            val report = completion(direct.completion)
            assertEquals(PluginMessageStatus.SUBMITTED, report.status)
            assertEquals(MessageTarget(session.value, instance, "p1"), report.targets.single().target)
            assertNotNull(completion(broadcast.completion))
        } finally {
            bridge.close()
            service.close()
        }
    }

    @Test
    fun `missing grants unknown scope and other instance are rejected before queueing`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport)
        val noAccess = service.sender("readonly", MessageGrants())
        val bridge = PluginMessageBridge(noAccess, MessageGrants(), { scope() }) { true }
        val granted = service.sender("plugin", MessageGrants(direct = true, broadcast = true))
        val full = PluginMessageBridge(granted, MessageGrants(direct = true, broadcast = true), { scope() }) { true }
        try {
            assertEquals(PluginMessageFailure.DENIED,
                (bridge.toRoom(RoomMessage("x", null)) as PluginMessageSubmission.Rejected).reason)
            assertEquals(PluginMessageFailure.DENIED,
                (bridge.toPlayer(MessageTarget(session.value, instance, "p1"), RoomMessage("x", null))
                    as PluginMessageSubmission.Rejected).reason)
            assertEquals(PluginMessageFailure.STALE_MATCH,
                (full.toRoom(RoomMessage("x", scope = scope(RoomPhase.IN_MATCH)))
                    as PluginMessageSubmission.Rejected).reason)
            // 省略 scope 仍绑定当前实例：换实例后的目标不会被扩大成广播。
            assertEquals(PluginMessageFailure.STALE_TARGET,
                (full.toPlayer(MessageTarget(session.value, "old-instance", "p1"), RoomMessage("x", null))
                    as PluginMessageSubmission.Rejected).reason)
            assertEquals(0, service.drain())
            assertTrue(transport.sent.isEmpty())
        } finally {
            bridge.close()
            full.close()
            service.close()
        }
    }

    @Test
    fun `expired direct target reports stale without any broadcast fallback`() {
        var liveInstance = instance
        val transport = FakeTransport(room())
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(direct = true))
        val bridge = PluginMessageBridge(sender, MessageGrants(direct = true),
            { scope(instance = liveInstance) }) { true }
        try {
            // 受理时目标连接仍有效；随后目标重连，旧连接引用必须失效。
            val submission = accepted(bridge.toPlayer(MessageTarget(session.value, instance, "p1"), RoomMessage("hi", null)))
            liveInstance = "new-instance"
            transport.room = room(listOf(ref("p1", "new-instance")), instance = "new-instance")
            assertEquals(0, service.drain())
            val stale = completion(submission.completion)
            assertEquals(PluginMessageStatus.REJECTED, stale.status)
            assertEquals(PluginMessageFailure.STALE_TARGET, stale.failure)
            assertTrue(transport.sent.isEmpty(), "私信失效不能退化为广播或发给新连接")
        } finally {
            bridge.close()
            service.close()
        }
    }

    @Test
    fun `failure enums and partial reports map explicitly to the plugin api`() {
        val first = ref("p1")
        val second = ref("p2")
        val transport = FakeTransport(room(listOf(first, second)))
        transport.rejectOn = { target, _ -> if (target == first) ChatSendFailure.ENGINE_FAILURE else null }
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(broadcast = true))
        val bridge = PluginMessageBridge(sender, MessageGrants(broadcast = true), { scope() }) { true }
        try {
            val submission = accepted(bridge.toRoom(RoomMessage("hello", null)))
            service.drain()
            val report = completion(submission.completion)
            assertEquals(PluginMessageStatus.PARTIAL, report.status)
            assertEquals(PluginMessageFailure.SEND_FAILED, report.failure)
            assertEquals(PluginMessageFailure.SEND_FAILED,
                report.targets.first { it.target.playerId == "p1" }.failure)
            assertNull(report.targets.first { it.target.playerId == "p2" }.failure)
        } finally {
            bridge.close()
            service.close()
        }
    }

    @Test
    fun `missing host scope is not ready while a known stale scope is stale match`() {
        val transport = FakeTransport(room())
        val service = SessionMessages(transport)
        val sender = service.sender("plugin", MessageGrants(direct = true, broadcast = true))
        var current: MessageScope? = null
        val bridge = PluginMessageBridge(sender, MessageGrants(direct = true, broadcast = true), { current }) { true }
        try {
            assertEquals(PluginMessageFailure.NOT_READY,
                (bridge.toRoom(RoomMessage("x", null)) as PluginMessageSubmission.Rejected).reason)
            current = scope()
            assertEquals(PluginMessageFailure.STALE_MATCH,
                (bridge.toRoom(RoomMessage("x", scope(RoomPhase.IN_MATCH)))
                    as PluginMessageSubmission.Rejected).reason)
            assertTrue(transport.sent.isEmpty())
        } finally {
            bridge.close()
            service.close()
        }
    }
}
