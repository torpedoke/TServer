package tserver.plugins.room

import tserver.api.*

/** 普通插件：只编译依赖 server-api，作者与默认分发不赋予额外权限。 */
class RoomCommandsPlugin : Plugin {
    override fun onEnable(context: PluginContext) {
        context.commands.register(PluginCommand(
            name = "return",
            description = "让整局返回战役室，默认 15 秒；延迟可写 0、0s 或其他整数秒",
            access = CommandAccess.ROOM_CONTROLLER,
            phases = setOf(RoomPhase.IN_MATCH),
            aliases = listOf("returnRoom", "回房", "返回战役室"),
            arguments = listOf(TextArgument(
                name = "延迟",
                optional = true,
                defaultValue = "15s",
                type = TextArgumentType.INTEGER_SECONDS,
                purpose = "返厅延迟秒数；0 表示立即返回",
                example = "15s",
            )),
            examples = listOf("return 15s"),
        )) { call ->
            val delay = parseDelay(call.argument("延迟") ?: "15s")
            if (delay == null) return@register CommandResponse(ReplyStatus.REJECTED,
                "延迟必须为 0 到 3600 的整数秒，例如 return 15s；0 或 0s 表示立即返回。")
            when (call.room.requestReturnToLobby(delay)) {
                RoomReturnResult.ACCEPTED -> CommandResponse(ReplyStatus.ACCEPTED,
                    if (delay == 0) "已请求整局立即返回战役室。" else "已请求整局在 $delay 秒后返回战役室。")
                RoomReturnResult.NOT_ALLOWED -> CommandResponse(ReplyStatus.REJECTED, "没有返厅权限，或服务端已关闭房主返厅。")
                RoomReturnResult.WRONG_PHASE -> CommandResponse(ReplyStatus.REJECTED, "当前阶段或已有结束操作不允许此返厅请求。")
                RoomReturnResult.INVALID_ARGUMENT -> CommandResponse(ReplyStatus.REJECTED, "返厅延迟无效。")
                RoomReturnResult.STALE -> CommandResponse(ReplyStatus.REJECTED, "本次命令已失效，请重新输入。")
                RoomReturnResult.UNAVAILABLE -> CommandResponse(ReplyStatus.REJECTED, "当前引擎不支持返回战役室。")
                RoomReturnResult.FAILED -> CommandResponse(ReplyStatus.REJECTED, "返厅请求失败，请查看服务端日志。")
            }
        }
    }

    private fun parseDelay(text: String): Int? {
        if (!text.matches(Regex("[0-9]+[sS]?"))) return null
        return text.removeSuffix("s").removeSuffix("S").toIntOrNull()?.takeIf { it in 0..3600 }
    }
}
