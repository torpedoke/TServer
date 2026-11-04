package tserver.runtime.command

import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.game.*
import tserver.runtime.GameSession
import tserver.runtime.message.*
import java.util.logging.Level
import java.util.logging.Logger

/** Only a trusted command registration owns this sender; player text cannot supply grants or actors. */
internal class AdminMessageCommands(registry: CommandRegistry, private val session: GameSession,
                                   private val messages: SessionMessages) : AutoCloseable {
    // Lazy so installing optional admin commands cannot exhaust the core reply sender reserve.
    private var sender: MessageSender? = null
    private var closed = false
    private data class Recipient(val member: AdminMemberTarget, val connection: MessageConnectionRef, val scope: MessageScope)

    init {
        registry.register("tserver", command("say") {
            domain = CommandDomain.ROOM
            sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
            phases = setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)
            permission = "tserver.room.message"
            text = "房间公告"
            description = "控制台/房主向房间消息队列提交公告；入队或传输提交不证明客户端收到"
            examples("say 请准备开始")
            val text = required("消息", messageText, remaining = true, purpose = "非空公告正文，最长900字符（含命令不超过1024字符），不含控制字符；不支持伪造发送身份", example = "请准备开始")
            execute { context ->
                val observed = adminObservation(session, context.invocation, lobbyOnly = false)
                if (observed is AdminObservation.Rejected) return@execute observed.reply
                val transport = session.messageSnapshot()
                    ?: return@execute CommandMessage(CommandStatus.FAILED, "消息通道未就绪，未入队")
                val scope = currentMessageScope(transport, context.invocation)
                    ?: return@execute CommandMessage(CommandStatus.STALE, "消息房间作用域已变化，未入队")
                submit(context, MessageRequest(context[text], MessageAudience.Broadcast,
                    lifetime = MessageLifetime.Stage(scope)), "房间公告")
            }
        })
        registry.register("tserver", command("tell") {
            domain = CommandDomain.ROOM
            sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
            phases = setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)
            permission = "tserver.room.message"
            text = "定向管理消息"
            description = "按players加入编号绑定精确真人连接；离线不转广播；入队不证明送达"
            examples("tell #2 请重新准备")
            val target = required("编号", recipientArgument(), purpose = "在线真人的#加入编号，不是槽位；绑定接收连接，不随重连转发", example = "#2")
            val text = required("消息", messageText, remaining = true, purpose = "最长900字符（含命令不超过1024字符）的非空正文；不能通过参数指定Server角色", example = "请重新准备")
            execute { context ->
                val observed = adminObservation(session, context.invocation, lobbyOnly = false)
                if (observed is AdminObservation.Rejected) return@execute observed.reply
                val targetRef = context[target]
                if (targetRef.member.current((observed as AdminObservation.Ready).snapshot) == null) return@execute staleAdminTarget()
                val transport = session.messageSnapshot()
                    ?: return@execute CommandMessage(CommandStatus.FAILED, "消息通道未就绪，未入队")
                if (currentMessageScope(transport, context.invocation) != targetRef.scope ||
                    transport.recipients.count { it == targetRef.connection } != 1) return@execute CommandMessage(CommandStatus.STALE,
                    "目标连接或消息阶段已变化；未入队，不会改为广播")
                submit(context, MessageRequest(context[text], MessageAudience.Direct(targetRef.connection),
                    lifetime = MessageLifetime.Stage(targetRef.scope)), "给 #" + targetRef.member.ref.joinSequence + " 的消息")
            }
        })
    }

    private fun recipientArgument(): CommandArgumentType<Recipient> = object : CommandArgumentType<Recipient> {
        private val member = adminMemberArgument(session, AdminMemberKind.HUMAN)
        override val label = "真人加入编号（#正整数）"
        override val example = "#2"
        override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<Recipient> {
            val parsed = member.parse(text, invocation)
            if (parsed is ArgumentResult.Invalid) return parsed
            val selected = (parsed as ArgumentResult.Value).value
            val transport = session.messageSnapshot() ?: return ArgumentResult.Invalid("消息通道未就绪")
            val scope = currentMessageScope(transport, invocation) ?: return ArgumentResult.Invalid("消息作用域已变化")
            val connection = transport.recipients.singleOrNull {
                it.player == selected.ref.player && it.sessionId == selected.scope.sessionId && it.instanceId == transport.instanceId
            } ?: return ArgumentResult.Invalid("无法唯一确认目标连接；不会广播")
            return ArgumentResult.Value(Recipient(selected, connection, scope))
        }
    }

    private fun currentMessageScope(snapshot: MessageRoomSnapshot, invocation: CommandInvocation): MessageScope? {
        val expected = invocation.scope ?: return null
        val report = session.report()
        if (snapshot.sessionId != expected.sessionId || snapshot.generation != expected.generation ||
            report.sessionId != expected.sessionId || report.generation != expected.generation || report.phase != snapshot.phase ||
            snapshot.instanceId.isBlank()) return null
        val phase = when (snapshot.phase) {
            EnginePhase.LOBBY -> RoomPhase.LOBBY
            EnginePhase.IN_MATCH -> RoomPhase.IN_MATCH
            else -> return null
        }
        return MessageScope(snapshot.sessionId.value, snapshot.instanceId, snapshot.generation.value, phase)
    }

    private fun submit(context: CommandContext, request: MessageRequest, label: String): CommandMessage {
        if (closed) return CommandMessage(CommandStatus.STALE, "管理员消息通道已关闭，未入队")
        val channel = sender ?: try {
            messages.sender("core-admin-messages", MessageGrants(direct = true, broadcast = true)).also { sender = it }
        } catch (error: IllegalStateException) {
            return CommandMessage(CommandStatus.BUSY, "消息服务已关闭或发送者容量不足，未入队")
        }
        return when (val result = channel.submit(request)) {
            is MessageSubmission.Rejected -> CommandMessage(when (result.reason) {
                MessageFailure.INVALID_CONTENT -> CommandStatus.INVALID_ARGUMENT
                MessageFailure.QUEUE_FULL, MessageFailure.RATE_LIMITED -> CommandStatus.BUSY
                MessageFailure.DENIED -> CommandStatus.DENIED
                MessageFailure.STALE_MATCH, MessageFailure.STALE_TARGET, MessageFailure.OWNER_CLOSED, MessageFailure.SERVICE_CLOSED -> CommandStatus.STALE
                else -> CommandStatus.FAILED
            }, label + "未入队：" + result.reason.name)
            is MessageSubmission.Accepted -> {
                // Completions occur when the owner thread drains/closes the queue, never a per-tick business poll.
                result.completion.whenComplete { report, error ->
                    val receipt = if (error != null || report == null) {
                        logger.log(Level.WARNING, "Admin message dispatch outcome unknown", error)
                        CommandMessage(CommandStatus.FAILED, "消息 #" + result.id + " UNKNOWN：传输结果未确认，勿盲重发")
                    } else dispatchReply(report)
                    try { context.invocation.reply.send(receipt) }
                    catch (error: Exception) { logger.log(Level.WARNING, "Admin message receipt reply failed", error) }
                }
                CommandMessage(CommandStatus.ACCEPTED, label + "已入队，消息 #" + result.id + "；尚未提交传输，不证明客户端收到；勿因等待盲重发")
            }
        }
    }

    private fun dispatchReply(report: MessageDispatchReport): CommandMessage {
        val frames = report.targets.sumOf { it.submittedFrames }
        val total = report.targets.sumOf { it.totalFrames }
        val submitted = report.status == MessageDispatchStatus.SUBMITTED
        val failures = (listOfNotNull(report.failure) + report.targets.mapNotNull { it.failure }).distinct().joinToString(",") { it.name }
        return CommandMessage(if (submitted) CommandStatus.ACCEPTED else CommandStatus.FAILED,
            "消息 #" + report.id + "：" + report.status.name + "；传输已提交 " + frames + "/" + total + " 帧（" + report.targets.size + " 个目标）" +
                (if (report.status == MessageDispatchStatus.EMPTY) "；无在线接收目标" else "") +
                (if (failures.isNotEmpty()) "；原因=" + failures else "") +
                "；此结果不证明客户端收到或显示，部分发送不自动重试。")
    }

    override fun close() {
        closed = true
        sender?.close()
        sender = null
    }

    private companion object {
        val logger: Logger = Logger.getLogger(AdminMessageCommands::class.java.name)
        val messageText = object : CommandArgumentType<String> {
            override val label = "非空消息（最多900字符）"
            override val example = "请准备开始"
            override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<String> =
                if (text.isNotBlank() && text.length <= 900 && text.none(Char::isISOControl)) ArgumentResult.Value(text)
                else ArgumentResult.Invalid("需要非空、最多900字符且不含控制字符的消息")
        }
    }
}
