package tserver.runtime.command

import tserver.game.EnginePhase
import tserver.runtime.GameSession

/** 每会话一个实例。submit/drain 由会话编排器调用，不从网络回调查询引擎。 */
class SessionCommands(private val session: GameSession) : AutoCloseable {
    val registry = CommandRegistry()
    private val permissions = CommandPermissionPolicy { invocation, permission ->
        when (val source = invocation.source) {
            CommandSource.Console -> true
            is CommandSource.Player -> {
                val snapshot = session.snapshot()
                val online = snapshot.players.any { it.id == source.id && it.remoteHuman && it.connected }
                online && when (permission) {
                    "tserver.command.help", "tserver.room.view" -> true
                    "tserver.room.map.list", "tserver.room.map.set" -> snapshot.controller == source.id
                    else -> false
                }
            }
        }
    }
    private val guard = CommandExecutionGuard { invocation ->
        val report = session.report()
        when {
            report.phase == EnginePhase.DESTROYED -> CommandMessage(CommandStatus.STALE, "服务端已关闭")
            invocation.scope == null || invocation.scope != CommandScope(report.sessionId, report.generation) ->
                CommandMessage(CommandStatus.STALE, "会话或对局代次已过期，请重新输入")
            else -> null
        }
    }
    val dispatcher = CommandDispatcher(registry, permissions, guard, CommandRateLimit())

    fun submitPlayer(input: tserver.game.PlayerTextCommand): CommandMessage = dispatcher.submit(input.text,
        CommandInvocation(CommandSource.Player(input.player), CommandScope(input.sessionId, input.generation),
            CommandReply { message ->
                // 限制回执总量并按官方聊天长度分段。目标失效即停止，不转广播。
                val lines = message.text.lineSequence().take(8).flatMap { line ->
                    line.codePoints().toArray().toList().chunked(180).asSequence().map {
                        String(it.toIntArray(), 0, it.size)
                    }
                }.take(12)
                for (line in lines) {
                    if (line.isNotBlank() && session.sendPrivateChat(input.player, input.generation, line)
                            is tserver.game.OperationResult.Rejected) break
                }
            },
        ))

    init {
        registry.register("tserver", command("help") {
            text = "命令帮助"
            description = "查看当前来源可用的命令"
            aliases("帮助")
            permission = "tserver.command.help"
            val page = optional("页码", CommandTypes.integer(1), default = 1)
            execute { context ->
                val commands = registry.visible(context.invocation, permissions)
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
            text = "房间状态"
            description = "查看阶段、人数和对局 tick"
            aliases("状态")
            permission = "tserver.room.view"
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
    }
}
