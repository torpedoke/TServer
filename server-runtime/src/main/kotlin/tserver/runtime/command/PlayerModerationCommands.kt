package tserver.runtime.command

import tserver.game.EnginePhase
import tserver.game.LobbyAction
import tserver.game.LobbyRequest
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

/** players 列表里的编号属于同一份 joinSequence 序列；不同命令只接受各自的在线目标。 */
private enum class JoinTarget(private val label: String) {
    /** kick 仍只认远程真人，AI 与内部宿主不可踢。 */
    HUMAN("在线真人玩家") {
        override fun matches(player: PlayerView): Boolean = player.remoteHuman && player.ai != true
    },
    /** removeai 只认 AI，明确排除远程真人，避免误删同名/同号真人。 */
    AI("在线 AI") {
        override fun matches(player: PlayerView): Boolean = player.ai == true && !player.remoteHuman
    },
    ;

    abstract fun matches(player: PlayerView): Boolean

    fun missingMessage(sequence: Long): String = "找不到$label #$sequence，请先输入 players 查看"
}

internal fun registerPlayerModerationCommands(registry: CommandRegistry, session: GameSession) {
    val playerNumber = joinSequencePlayer(session, JoinTarget.HUMAN)
    val aiNumber = joinSequencePlayer(session, JoinTarget.AI)
    val kickReason = kickReasonText()

    registry.register("tserver", command("redirect") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE)
        phases = setOf(EnginePhase.LOBBY)
        text = "跳转玩家"
        description = "让指定在线玩家连接到另一个服务器；仅限控制台和战役室"
        permission = "tserver.room.redirect"
        examples("redirect 2 example.com 5123")
        val target = required("编号", playerNumber, example = "2")
        val host = required("地址", CommandTypes.text, example = "example.com")
        val port = required("端口", CommandTypes.integer(1, 65535), example = "5123")
        execute { context ->
            val scope = context.invocation.scope
                ?: return@execute CommandMessage(CommandStatus.STALE, "跳转请求已过期。")
            val snapshot = session.snapshot()
            if (snapshot.sessionId != scope.sessionId || snapshot.generation != scope.generation ||
                snapshot.players.none { it.id == context[target] && it.generation == scope.generation &&
                    it.connected && it.remoteHuman && it.ai != true }) {
                return@execute CommandMessage(CommandStatus.STALE, "跳转目标已离线或发生变化。")
            }
            val endpoint = try { tserver.room.RedirectEndpoint(context[host], context[port]) }
                catch (_: IllegalArgumentException) {
                    return@execute CommandMessage(CommandStatus.INVALID_ARGUMENT, "服务器地址或端口无效。")
                }
            val messages = session.messageSnapshot()
            val connection = messages?.takeIf { it.sessionId == scope.sessionId && it.generation == scope.generation }
                ?.recipients?.singleOrNull { it.player == context[target] }
                ?: return@execute CommandMessage(CommandStatus.STALE, "目标连接已离线或无法唯一确认。")
            when (val result = session.redirectConnection(tserver.game.ConnectionRedirectRequest(connection, endpoint))) {
                tserver.room.RedirectSubmission.Submitted -> CommandMessage(CommandStatus.ACCEPTED, "已提交跳转指令，尚未确认目标房接纳。")
                tserver.room.RedirectSubmission.Unknown -> CommandMessage(CommandStatus.FAILED, "跳转发送结果未知，请先核实玩家状态。")
                is tserver.room.RedirectSubmission.Rejected -> CommandMessage(CommandStatus.FAILED, "跳转未提交：${result.reason}。")
            }
        }
    })

    registry.register("tserver", command("players") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
        phases = setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)
        text = "在线玩家"
        description = "列出在线真人玩家与 AI 及其加入编号"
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
                        (it.remoteHuman || it.ai == true)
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
                    if (player.ai == true) append(" [AI]")
                    if (player.id == controller) append(" [管理员]")
                    if (player.spectator == true) append(" [观战]")
                    append(" 槽位：").append(if (player.slot >= 0) player.slot + 1 else UNKNOWN_SLOT)
                }
                if (players.isEmpty()) append("\n当前没有在线真人玩家或 AI。")
            })
        }
    })

    registry.register("tserver", command("removeai") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
        phases = setOf(EnginePhase.LOBBY)
        text = "移除 AI"
        description = "按 players 列表中的加入编号移除一名在线 AI（仅战役室）"
        permission = "tserver.room.removeai"
        examples("removeai 4", "removeai #4")
        val target = required("编号", aiNumber,
            purpose = "players 列表中标有 [AI] 的加入编号，可省略 #；不是槽位",
            example = "4")

        execute { context ->
            val scope = context.invocation.scope
                ?: return@execute CommandMessage(CommandStatus.STALE, "移除 AI 请求已过期，请重新输入。")
            val snapshot = session.snapshot()
            if (snapshot.sessionId != scope.sessionId || snapshot.generation != scope.generation) {
                return@execute CommandMessage(CommandStatus.STALE, "移除 AI 请求已过期，请重新查看 players。")
            }
            val targetId = context[target]
            // 排队期间目标可能被替换：解析只绑定入队时的 AI，执行前再用同一份快照复查。
            val stillRemovableAi = snapshot.players.any {
                it.id == targetId &&
                    it.generation == scope.generation &&
                    it.connected &&
                    JoinTarget.AI.matches(it)
            }
            if (!stillRemovableAi) {
                return@execute CommandMessage(
                    CommandStatus.INVALID_ARGUMENT,
                    "移除 AI 失败：目标已离线或不再是可移除的在线 AI。",
                )
            }
            val actor = when (val source = context.invocation.source) {
                CommandSource.Console -> RoomActor.Server
                is CommandSource.Player -> RoomActor.Player(source.id)
            }
            val request = LobbyRequest(
                actor = actor,
                generation = scope.generation,
                action = LobbyAction.RemovePlayer(targetId),
            )
            removeAiReply(session.applyTrustedLobbyAction(request))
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
            kickReply(session.kickTrustedPlayer(submitted))
        }
    })
}

private fun joinSequencePlayer(
    session: GameSession,
    target: JoinTarget,
): CommandArgumentType<PlayerId> =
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
                    target.matches(it) &&
                    it.joinSequence == sequence
            }
            return when (matches.size) {
                1 -> ArgumentResult.Value(matches.single().id)
                0 -> ArgumentResult.Invalid(target.missingMessage(sequence))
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

private fun removeAiReply(result: OperationResult): CommandMessage = when (result) {
    OperationResult.Accepted -> CommandMessage(CommandStatus.ACCEPTED, "已提交移除 AI 请求。")
    is OperationResult.Rejected -> when (result.reason) {
        RejectReason.NOT_AUTHORIZED ->
            CommandMessage(CommandStatus.DENIED, "移除 AI 失败：当前身份无权移除该 AI。")
        RejectReason.STALE_GENERATION ->
            CommandMessage(CommandStatus.STALE, "移除 AI 失败：会话或对局代次已过期，请重新输入。")
        RejectReason.INVALID_ARGUMENT ->
            CommandMessage(CommandStatus.INVALID_ARGUMENT, "移除 AI 失败：目标已离线或不再是可移除的在线 AI。")
        RejectReason.INVALID_STATE ->
            CommandMessage(CommandStatus.DENIED, "移除 AI 失败：当前房间状态不允许移除 AI。")
        RejectReason.DESTROYED ->
            CommandMessage(CommandStatus.STALE, "移除 AI 失败：服务端已关闭。")
        RejectReason.UNSUPPORTED ->
            CommandMessage(CommandStatus.FAILED, "移除 AI 失败：当前游戏适配器不支持移除 AI。")
        RejectReason.INVALID_CONFIGURATION,
        RejectReason.LOAD_FAILED,
        RejectReason.RELEASE_FAILED,
        RejectReason.OPEN_FAILED ->
            CommandMessage(CommandStatus.FAILED, "移除 AI 失败：当前游戏未就绪。")
    }
}
