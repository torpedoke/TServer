package tserver.runtime.command

import tserver.game.EnginePhase
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.runtime.GameSession

internal fun registerRoomStartCommands(registry: CommandRegistry, session: GameSession) {
    registry.register("tserver", command("start") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE)
        phases = setOf(EnginePhase.LOBBY)
        text = "开始对局"
        description = "从战役室开始对局（仅服务端控制台）"
        permission = "tserver.room.start"
        examples("start")
        execute {
            when (val result = session.startMatch()) {
                OperationResult.Accepted ->
                    CommandMessage(CommandStatus.SUCCESS, "已请求开始对局，请以房间状态确认加载完成。")
                is OperationResult.Rejected -> CommandMessage(when (result.reason) {
                    RejectReason.NOT_AUTHORIZED ->
                        CommandStatus.DENIED
                    RejectReason.STALE_GENERATION ->
                        CommandStatus.STALE
                    RejectReason.INVALID_STATE ->
                        CommandStatus.DENIED
                    RejectReason.DESTROYED ->
                        CommandStatus.STALE
                    RejectReason.INVALID_ARGUMENT ->
                        CommandStatus.INVALID_ARGUMENT
                    RejectReason.UNSUPPORTED,
                    RejectReason.INVALID_CONFIGURATION,
                    RejectReason.LOAD_FAILED,
                    RejectReason.RELEASE_FAILED,
                    RejectReason.OPEN_FAILED ->
                        CommandStatus.FAILED
                }, if (result.detail != null) "开始对局失败：" + tserver.runtime.operationRejectionText(result)
                    else startFailureMessage(result.reason))
            }
        }
    })
}

private fun startFailureMessage(reason: RejectReason): String = when (reason) {
    RejectReason.NOT_AUTHORIZED -> "开始对局失败：当前身份无权开始对局。"
    RejectReason.STALE_GENERATION -> "开始对局失败：会话或对局代次已过期，请重新输入。"
    RejectReason.INVALID_STATE -> "开始对局失败：当前房间状态不允许开始对局。"
    RejectReason.DESTROYED -> "开始对局失败：服务端已关闭。"
    RejectReason.INVALID_ARGUMENT -> "开始对局失败：房间参数无效。"
    RejectReason.UNSUPPORTED -> "开始对局失败：当前游戏适配器不支持开始对局。"
    RejectReason.INVALID_CONFIGURATION,
    RejectReason.LOAD_FAILED,
    RejectReason.RELEASE_FAILED,
    RejectReason.OPEN_FAILED -> "开始对局失败：当前游戏未就绪。"
}
