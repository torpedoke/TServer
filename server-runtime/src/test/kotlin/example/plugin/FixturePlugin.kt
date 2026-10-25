package example.plugin

import tserver.api.*

/** 打包进独立测试 jar；加载器不能从测试 classpath 复用此类。 */
class FixturePlugin : Plugin, PluginCommandHandler {
    override fun onEnable(context: PluginContext) {
        context.commands.register(PluginCommand("return", "整局返厅", CommandAccess.ROOM_CONTROLLER,
            setOf(RoomPhase.IN_MATCH), listOf("returnRoom", "回房", "返回战役室"),
            listOf(TextArgument("延迟", setOf("0", "0s", "5", "5s"), true, "5"))), this)
        check(System.getProperty("tserver.test.failPlugin") != "true") { "测试部分启用失败" }
    }
    override fun execute(call: CommandCall): CommandResponse {
        val result = call.room.requestReturnToLobby((call.argument("延迟") ?: "5").removeSuffix("s").toInt())
        return CommandResponse(if (result == RoomReturnResult.ACCEPTED) ReplyStatus.ACCEPTED else ReplyStatus.REJECTED, result.name)
    }
}
