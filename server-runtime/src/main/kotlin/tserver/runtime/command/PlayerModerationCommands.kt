package tserver.runtime.command

import tserver.game.EnginePhase
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.PlayerKickRequest
import tserver.game.PlayerView
import tserver.game.RejectReason
import tserver.game.RoomActor
import tserver.game.validKickReason
import tserver.runtime.GameSession

private const val PLAYERS_PER_PAGE = 5
private const val UNKNOWN_SLOT = "未知"

internal fun registerPlayerModerationCommands(registry: CommandRegistry, session: GameSession) {
    val playerNumber = joinSequencePlayer(session)
    val kickReason = kickReasonText()

    registry.register("tserver", command("players") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
        phases = setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)
        text = "在线玩家"
        description = "列出在线真人玩家及其加入编号"
        permission = "tserver.room.players.view"
        examples("players 2", "players")
        val page = optional("页码", CommandTypes.integer(1), default = 1,
            purpose = "玩家列表页码，从 1 开始，每页 5 人",
            example = "2")

        execute { context ->
            val scope = context.invocation.scope
                ?: return@execute CommandMessage(CommandStatus.STALE, "玩家列表已过期，请重新输入 players。")
            val snapshot = session.snapshot()
            if (snapshot.sessionId != scope.sessionId || snapshot.generation != scope.generation) {
                return@execute CommandMessage(CommandStatus.STALE, "玩家列表已过期，请重新输入 players。")
            }
            val players = snapshot.players
                .asSequence()
                .filter {
                    it.generation == scope.generation &&
                        it.connected &&
                        it.remoteHuman &&
                        it.ai != true
                }
                .sortedBy { it.joinSequence }
                .toList()
            val pages = maxOf(1, (players.size + PLAYERS_PER_PAGE - 1) / PLAYERS_PER_PAGE)
            val number = context[page]
            if (number > pages) {
                return@execute CommandMessage(
                    CommandStatus.INVALID_ARGUMENT,
                    "页码超出范围：1 到 $pages",
                )
            }
            val controller = snapshot.controller
            CommandMessage(CommandStatus.SUCCESS, buildString {
                append("在线玩家 ").append(number).append('/').append(pages)
                append("（").append(players.size).append(" 人，每页 ").append(PLAYERS_PER_PAGE).append(" 人）")
                players.drop((number - 1) * PLAYERS_PER_PAGE).take(PLAYERS_PER_PAGE).forEach { player ->
                    append('\n')
                    append('#').append(player.joinSequence)
                    append(' ').append(displayName(player))
                    if (player.id == controller) append(" [管理员]")
                    if (player.spectator == true) append(" [观战]")
                    append(" 槽位：").append(if (player.slot >= 0) player.slot + 1 else UNKNOWN_SLOT)
                }
                if (players.isEmpty()) append("\n当前没有在线真人玩家。")
            })
        }
    })

    registry.register("tserver", command("kick") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
        phases = setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)
        text = "踢出玩家"
        description = "按 players 列表中的加入编号踢出一名在线真人玩家"
        permission = "tserver.room.kick"
        examples("kick 2 恶意刷屏", "kick 2")
        val target = required("编号", playerNumber,
            purpose = "players 列表中的加入编号，可省略 #；不是槽位",
            example = "2")
        val reason = optional("原因", kickReason, remaining = true,
            purpose = "踢出原因，可包含空格；最多 256 个字符且不能含控制字符",
            example = "恶意刷屏")

        execute { context ->
            val scope = context.invocation.scope
                ?: return@execute CommandMessage(CommandStatus.STALE, "踢出请求已过期，请重新输入。")
            val snapshot = session.snapshot()
            if (snapshot.sessionId != scope.sessionId || snapshot.generation != scope.generation) {
                return@execute CommandMessage(CommandStatus.STALE, "踢出请求已过期，请重新查看 players。")
            }
            val actor = when (val source = context.invocation.source) {
                CommandSource.Console -> RoomActor.Server
                is CommandSource.Player -> RoomActor.Player(source.id)
            }
            val request = PlayerKickRequest(
                actor = actor,
                sessionId = scope.sessionId,
                generation = scope.generation,
                target = context[target],
            )
            val submitted = context[reason]?.let { request.copy(reason = it) } ?: request
            kickReply(session.kickPlayer(submitted))
        }
    })
}

private fun joinSequencePlayer(session: GameSession): CommandArgumentType<PlayerId> =
    object : CommandArgumentType<PlayerId> {
        override val label = "正整数编号"
        override val example = "2"

        override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<PlayerId> {
            val digits = text.removePrefix("#")
            val sequence = digits.takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }?.toLongOrNull()
                ?.takeIf { it > 0 }
                ?: return ArgumentResult.Invalid("需要正整数编号")
            val scope = invocation.scope
                ?: return ArgumentResult.Invalid("玩家列表已过期，请重新输入 players")
            val snapshot = session.snapshot()
            if (snapshot.sessionId != scope.sessionId || snapshot.generation != scope.generation) {
                return ArgumentResult.Invalid("玩家列表已过期，请重新输入 players")
            }
            val matches = snapshot.players.filter {
                it.generation == scope.generation &&
                    it.connected &&
                    it.remoteHuman &&
                    it.joinSequence == sequence
            }
            return when (matches.size) {
                1 -> ArgumentResult.Value(matches.single().id)
                0 -> ArgumentResult.Invalid("找不到在线玩家 #$sequence，请先输入 players 查看")
                else -> ArgumentResult.Invalid("加入编号 #$sequence 不唯一，请先输入 players 查看")
            }
        }
    }

private fun kickReasonText(): CommandArgumentType<String> =
    object : CommandArgumentType<String> {
        override val label = "不超过 256 个字符且不含控制字符的文本"
        override val example = "恶意刷屏"

        override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<String> =
            if (validKickReason(text)) ArgumentResult.Value(text)
            else ArgumentResult.Invalid("需要非空、不超过 256 个字符且不含控制字符的文本")
    }

private fun displayName(player: PlayerView): String {
    val raw = player.name?.takeIf { it.isNotBlank() } ?: player.id.value
    val sanitized = buildString {
        raw.codePoints().forEach { codePoint ->
            append(if (Character.isISOControl(codePoint)) ' ' else String(Character.toChars(codePoint)))
        }
    }
    if (sanitized.codePointCount(0, sanitized.length) <= 40) return sanitized
    return sanitized.substring(0, sanitized.offsetByCodePoints(0, 40)) + "…"
}

private fun kickReply(result: OperationResult): CommandMessage = when (result) {
    OperationResult.Accepted -> CommandMessage(CommandStatus.ACCEPTED, "已提交踢出请求。")
    is OperationResult.Rejected -> when (result.reason) {
        RejectReason.NOT_AUTHORIZED ->
            CommandMessage(CommandStatus.DENIED, "踢出失败：当前身份无权踢出该玩家。")
        RejectReason.STALE_GENERATION ->
            CommandMessage(CommandStatus.STALE, "踢出失败：会话或对局代次已过期，请重新输入。")
        RejectReason.INVALID_ARGUMENT ->
            CommandMessage(CommandStatus.INVALID_ARGUMENT, "踢出失败：目标已离线或不再是可踢出的在线真人玩家。")
        RejectReason.INVALID_STATE ->
            CommandMessage(CommandStatus.DENIED, "踢出失败：当前房间状态不允许踢出玩家。")
        RejectReason.DESTROYED ->
            CommandMessage(CommandStatus.STALE, "踢出失败：服务端已关闭。")
        RejectReason.UNSUPPORTED ->
            CommandMessage(CommandStatus.FAILED, "踢出失败：当前游戏适配器不支持踢出玩家。")
        RejectReason.INVALID_CONFIGURATION,
        RejectReason.LOAD_FAILED,
        RejectReason.RELEASE_FAILED,
        RejectReason.OPEN_FAILED ->
            CommandMessage(CommandStatus.FAILED, "踢出失败：当前游戏未就绪。")
    }
}
