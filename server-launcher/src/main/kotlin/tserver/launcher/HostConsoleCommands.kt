package tserver.launcher

import tserver.game.OperationResult
import tserver.runtime.command.*

/** 应用级命令只接收本机控制台；玩家和插件仍只有各自的房间能力。 */
internal class HostConsoleCommands<R : HostedRoom>(
    private val host: RoomHost<R>,
    private val currentScope: () -> CommandScope?,
) : AutoCloseable {
    private val registry = CommandRegistry()
    private val definitions = listOf(
        operation("room open", "创建新房", "旧房已关闭时，创建全新引擎与房间", host::open),
        operation("room close", "关闭当前房间", "断开连接并释放引擎，控制台继续运行", host::close),
        operation("room restart", "重建房间", "确认旧房清理成功后创建新房，玩家需要重新连接", host::restart),
        operation("shutdown", "关闭服务端", "清理当前房间并退出服务端；清理失败时保留控制台", host::shutdown),
        command("host status") {
            text = "宿主状态"
            description = "查看应用状态和房间重建序号"
            permission = "tserver.host.control"
            execute { status() }
        },
    )
    val dispatcher = CommandDispatcher(registry,
        CommandPermissionPolicy { invocation, _ -> invocation.source == CommandSource.Console },
        CommandExecutionGuard { invocation ->
            if (invocation.scope == null || invocation.scope != currentScope())
                CommandMessage(CommandStatus.STALE, "房间或对局已改变，请重新输入命令") else null
        }, CommandRateLimit())

    init {
        install(registry)
        registry.register("tserver", command("help") {
            description = "无房间时查看控制台命令"
            permission = "tserver.host.control"
            execute { CommandMessage(CommandStatus.SUCCESS, definitions.joinToString("\n") { "${it.usage()}：${it.description}" }) }
        })
        registry.register("tserver", command("status") {
            description = "无房间时查看宿主状态"
            permission = "tserver.host.control"
            execute { status() }
        })
    }

    /** 安装到当前房间帮助列表，权限仍限定控制台。 */
    fun install(target: CommandRegistry) { definitions.forEach { target.register("tserver", it) } }

    fun handles(text: String): Boolean = text.trimStart().takeWhile { !it.isWhitespace() }
        .lowercase(java.util.Locale.ROOT).removePrefix("tserver:") in setOf("room", "shutdown", "host")

    private fun status() = CommandMessage(CommandStatus.SUCCESS,
        "宿主状态：${host.state.chinese()}；房间序号：${host.revision}。" +
            if (host.state == HostState.CLOSED) "使用 room open 创建新房，shutdown 关服。" else "")

    private fun operation(name: String, title: String, detail: String, action: () -> OperationResult) = command(name) {
        text = title
        description = detail
        permission = "tserver.host.control"
        execute {
            when (val result = action()) {
                OperationResult.Accepted -> CommandMessage(CommandStatus.SUCCESS, "$title：已完成；宿主状态：${host.state.chinese()}。")
                is OperationResult.Rejected -> CommandMessage(CommandStatus.FAILED,
                    "$title：未完成（${result.reason}）；宿主状态：${host.state.chinese()}。" +
                        if (host.state == HostState.CLEANUP_FAILED) "旧房资源尚未确认释放，可显式重试 room close 或 shutdown。" else "")
            }
        }
    }

    override fun close() { dispatcher.close(); registry.unregisterOwner("tserver") }
}

private fun HostState.chinese(): String = when (this) {
    HostState.CLOSED -> "无房间"
    HostState.OPEN -> "房间运行中"
    HostState.CLEANUP_FAILED -> "清理失败，禁止创建新房"
    HostState.STOPPED -> "已关服"
}
