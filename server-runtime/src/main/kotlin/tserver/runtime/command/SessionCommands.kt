package tserver.runtime.command

import tserver.game.EnginePhase
import tserver.game.MessageAppearance
import tserver.game.MessageConnectionRef
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.MessageLane
import tserver.runtime.message.MessageSender
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import java.util.logging.Logger
import tserver.runtime.GameSession

/** 每会话一个实例。submit/drain 由会话编排器调用，不从网络回调查询引擎。 */
class SessionCommands private constructor(
    private val session: GameSession,
    private val messages: SessionMessages,
    private val ownsMessages: Boolean,
) : AutoCloseable {
    constructor(session: GameSession) : this(session, SessionMessages(SessionMessageTransport(session)), true)
    constructor(session: GameSession, messages: SessionMessages) : this(session, messages, false)

    private val replies: MessageSender = messages.sender("core-commands", MessageGrants(direct = true), MessageLane.CORE)
    private val connectionReplies = mutableMapOf<MessageConnectionRef, MessageSender>()
    val registry = CommandRegistry()
    private val permissions = CommandPermissionPolicy { invocation, permission ->
        when (val source = invocation.source) {
            CommandSource.Console -> true
            is CommandSource.Player -> {
                val snapshot = session.snapshot()
                val online = snapshot.players.any { it.id == source.id && it.remoteHuman && it.connected }
                online && when (permission) {
                    "tserver.command.help", "tserver.room.view", "tserver.room.map.list" -> true
                    "tserver.room.map.set" -> snapshot.controller == source.id
                    else -> false
                }
            }
        }
    }
    private val guard = object : CommandExecutionGuard {
        override fun rejection(invocation: CommandInvocation): CommandMessage? {
            val report = session.report()
            return when {
            report.phase == EnginePhase.DESTROYED -> CommandMessage(CommandStatus.STALE, "服务端已关闭")
            invocation.scope == null || invocation.scope != CommandScope(report.sessionId, report.generation) ->
                CommandMessage(CommandStatus.STALE, "会话或对局代次已过期，请重新输入")
            else -> null
            }
        }
        override fun rejection(invocation: CommandInvocation, definition: CommandDefinition): CommandMessage? {
            rejection(invocation)?.let { return it }
            if (definition.phases.isEmpty() || session.phase() in definition.phases) return null
            val where = definition.phases.joinToString("或") {
                if (it == EnginePhase.IN_MATCH) "对局内" else "战役室内"
            }
            return CommandMessage(CommandStatus.DENIED, "${definition.name}不可用：该命令只能在${where}使用。")
        }
    }
    val dispatcher = CommandDispatcher(registry, permissions, guard, CommandRateLimit())

    fun submitPlayer(input: tserver.game.PlayerTextCommand): CommandMessage {
        // Capture the currently authenticated connection at acceptance time. A reply may cross
        // match generations, but can never be redirected to a later reconnect.
        val recipients = session.messageSnapshot()?.recipients.orEmpty()
        connectionReplies.keys.filter { it !in recipients }.forEach {
            connectionReplies.remove(it)?.takeIf { sender -> sender !== replies }?.close()
        }
        val target = recipients.firstOrNull { it.player == input.player }
        val sender = target?.let { connection ->
            connectionReplies.getOrPut(connection) {
                try {
                    messages.sender("core-commands:${connection.instanceId}:${connection.player.value}",
                        MessageGrants(direct = true), MessageLane.CORE)
                } catch (_: IllegalStateException) {
                    // 达到全局发送者上限时使用保留的有界回执通道；不改为公开广播。
                    replies
                }
            }
        }
        return dispatcher.submit(input.text,
            CommandInvocation(CommandSource.Player(input.player), CommandScope(input.sessionId, input.generation),
                CommandReply { message -> if (target != null && sender != null) enqueueReply(sender, target, message.text) },
            ))
    }

    /** Compatibility-constructor tests can explicitly drive the private message queue. */
    fun flushMessages(maxFrames: Int = 24): Int = if (ownsMessages) messages.drain(maxFrames) else 0

    private fun enqueueReply(sender: MessageSender, target: MessageConnectionRef, text: String) {
        when (val submission = sender.send(target, text, MessageAppearance.ServerLabel())) {
            is tserver.runtime.message.MessageSubmission.Rejected -> logger.warning("命令回执入队失败：${submission.reason}")
            is tserver.runtime.message.MessageSubmission.Accepted -> submission.completion.whenComplete { report, error ->
                if (error != null) logger.warning("命令回执发送失败：${error.javaClass.simpleName}")
                else if (report.failure != null) logger.warning("命令回执发送失败：${report.failure}")
            }
        }
    }

    init {
        registry.register("tserver", command("help") {
            domain = CommandDomain.ROOM
            sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
            text = "命令帮助"
            description = "查看当前来源可用的命令"
            aliases("帮助")
            permission = "tserver.command.help"
            examples("help 2", "help")
            val page = optional("页码", CommandTypes.integer(1), default = 1,
                purpose = "帮助页码，从 1 开始，每页 5 项",
                example = "2")
            execute { context ->
                val commands = registry.visible(context.invocation, permissions).filter {
                    it.phases.isEmpty() || session.phase() in it.phases
                }
                val pages = maxOf(1, (commands.size + 4) / 5)
                val number = context[page]
                if (number > pages) CommandMessage(CommandStatus.INVALID_ARGUMENT, "页码超出范围：1 到 $pages")
                else CommandMessage(CommandStatus.SUCCESS, buildString {
                    append("命令帮助 $number/$pages")
                    commands.drop((number - 1) * 5).take(5).forEach {
                        append('\n').append(it.usage()).append("：").append(it.description)
                    }
                })
            }
        })
        registry.register("tserver", command("status") {
            domain = CommandDomain.ROOM
            sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
            text = "房间状态"
            description = "查看阶段、人数和对局 tick"
            aliases("状态")
            permission = "tserver.room.view"
            examples("status")
            execute {
                val report = session.report()
                val snapshot = session.snapshot()
                val phase = when (report.phase) {
                    EnginePhase.ABSENT -> "未加载"
                    EnginePhase.READY -> "已就绪"
                    EnginePhase.LOBBY -> "战役室"
                    EnginePhase.IN_MATCH -> "对局中"
                    EnginePhase.DESTROYED -> "已关闭"
                }
                CommandMessage(CommandStatus.SUCCESS,
                    "阶段：$phase；人数：${snapshot.players.count { it.connected && it.remoteHuman }}；" +
                        "代次：${report.generation.value}；tick：${report.tick ?: "-"}")
            }
        })
        registerMapCommands(registry, session)
    }

    override fun close() {
        dispatcher.close()
        registry.unregisterOwner("tserver")
        connectionReplies.values.filter { it !== replies }.distinct().forEach { it.close() }
        connectionReplies.clear()
        replies.close()
        if (ownsMessages) messages.close()
    }

    private companion object { val logger = Logger.getLogger(SessionCommands::class.java.name) }
}
