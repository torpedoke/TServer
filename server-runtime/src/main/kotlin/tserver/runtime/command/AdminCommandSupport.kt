package tserver.runtime.command

import tserver.game.*
import tserver.runtime.GameSession
import tserver.runtime.operationRejectionText
import java.util.logging.Level
import java.util.logging.Logger

internal const val ADMIN_MAX_MEMBERS = 1024
internal const val ADMIN_MAX_AI_BATCH = 64
internal const val TEAM_MODE_NOTICE = "若启用了持续编队，结果可能被重新调整；需保留手工编排时请先 teammode off，本命令不会关闭模式。"

/** A join number is never a slot or a player-supplied actor id. */
internal fun commandJoinSequence(text: String): Long? = text.removePrefix("#")
    .takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }
    ?.toLongOrNull()?.takeIf { it > 0 }

internal enum class AdminMemberKind(val label: String) {
    MEMBER("在线真人或 AI"), HUMAN("在线真人玩家");

    fun matches(player: PlayerView): Boolean = when (this) {
        MEMBER -> player.remoteHuman && player.ai == false || !player.remoteHuman && player.ai == true
        HUMAN -> player.remoteHuman && player.ai == false
    }
}

/** Detached at command admission; both incarnation and original slot survive queuing. */
internal data class AdminMemberTarget(
    val scope: CommandScope,
    val ref: LobbyMemberReference,
    val remoteHuman: Boolean,
    val ai: Boolean?,
) {
    fun current(snapshot: MatchSnapshot): PlayerView? = snapshot.takeIf {
        it.sessionId == scope.sessionId && it.generation == scope.generation
    }?.players?.singleOrNull {
        it.id == ref.player && it.generation == scope.generation && it.connected &&
            it.joinSequence == ref.joinSequence && it.slot == ref.slot &&
            it.remoteHuman == remoteHuman && it.ai == ai
    }
}

internal fun PlayerView.adminTarget(scope: CommandScope) =
    AdminMemberTarget(scope, LobbyMemberReference(id, joinSequence, slot), remoteHuman, ai)

internal fun adminMemberArgument(session: GameSession, kind: AdminMemberKind = AdminMemberKind.MEMBER): CommandArgumentType<AdminMemberTarget> =
    object : CommandArgumentType<AdminMemberTarget> {
        override val label = "加入编号（#正整数，不是槽位）"
        override val example = "#2"
        override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<AdminMemberTarget> {
            val number = commandJoinSequence(text) ?: return ArgumentResult.Invalid("需要正整数加入编号，可带 #；不是槽位")
            val scope = invocation.scope ?: return ArgumentResult.Invalid("会话已过期，请重新查看 players")
            val snapshot = session.snapshot()
            if (snapshot.sessionId != scope.sessionId || snapshot.generation != scope.generation) {
                return ArgumentResult.Invalid("会话或代次已过期，请重新查看 players")
            }
            if (!validAdminRoster(snapshot)) return ArgumentResult.Invalid("名册身份未完整确认，请重新查看 players")
            val member = snapshot.players.singleOrNull {
                it.connected && it.joinSequence == number && kind.matches(it)
            } ?: return ArgumentResult.Invalid("找不到身份已确认的" + kind.label + " #" + number + "，请先输入 players 查看")
            return ArgumentResult.Value(member.adminTarget(scope))
        }
    }

internal fun validAdminRoster(snapshot: MatchSnapshot): Boolean {
    if (snapshot.players.size > ADMIN_MAX_MEMBERS || snapshot.players.any { it.generation != snapshot.generation }) return false
    val online = snapshot.players.filter { it.connected }
    return online.all { it.slot >= 0 && it.joinSequence >= 0 && it.id.value.isNotBlank() } &&
        snapshot.players.map { it.id }.distinct().size == snapshot.players.size &&
        online.map { it.slot }.distinct().size == online.size &&
        online.map { it.joinSequence }.distinct().size == online.size
}

internal sealed interface AdminObservation {
    data class Ready(val snapshot: MatchSnapshot) : AdminObservation
    data class Rejected(val reply: CommandMessage) : AdminObservation
}

/** Repeated before each step. It supplements, never replaces, the final managed write checks. */
internal fun adminObservation(session: GameSession, invocation: CommandInvocation, lobbyOnly: Boolean = true): AdminObservation {
    fun reject(status: CommandStatus, message: String) = AdminObservation.Rejected(CommandMessage(status, message))
    val scope = invocation.scope ?: return reject(CommandStatus.STALE, "会话已过期，请重新输入")
    return try {
        val report = session.report()
        if (report.sessionId != scope.sessionId || report.generation != scope.generation || report.phase == EnginePhase.DESTROYED) {
            return reject(CommandStatus.STALE, "会话或对局代次已过期，请重新输入")
        }
        if (report.phase != EnginePhase.LOBBY && (lobbyOnly || report.phase != EnginePhase.IN_MATCH)) {
            return reject(CommandStatus.DENIED, "当前阶段不允许此命令；房间管理写入仅限战役室")
        }
        val snapshot = session.snapshot()
        val after = session.report()
        if (after.sessionId != report.sessionId || after.generation != report.generation || after.phase != report.phase ||
            snapshot.sessionId != scope.sessionId || snapshot.generation != scope.generation) {
            return reject(CommandStatus.STALE, "房间作用域在采样期间变化，请重新输入")
        }
        val source = invocation.source
        if (source is CommandSource.Player && (snapshot.controller != source.id || snapshot.players.none {
                it.id == source.id && it.generation == scope.generation && it.connected && it.remoteHuman && it.ai != true
            })) return reject(CommandStatus.DENIED, "当前玩家不再是在线房主；不会转为服务端身份执行")
        AdminObservation.Ready(snapshot)
    } catch (error: Exception) {
        adminLogger.log(Level.WARNING, "Admin command observation failed", error)
        reject(CommandStatus.FAILED, "FACTS_UNAVAILABLE：无法确认当前房间状态，未执行操作")
    }
}

internal fun CommandSource.adminActor(): RoomActor = when (this) {
    CommandSource.Console -> RoomActor.Server
    is CommandSource.Player -> RoomActor.Player(id)
}

internal sealed interface AdminWriteResult {
    data object Confirmed : AdminWriteResult
    data class Stopped(val reply: CommandMessage, val unknown: Boolean) : AdminWriteResult
}

/** Exceptions after entry and legacy ambiguous rejections are UNKNOWN, never retried. */
internal fun adminWrite(session: GameSession, invocation: CommandInvocation, action: LobbyAction, before: MatchSnapshot): AdminWriteResult {
    val scope = invocation.scope ?: return AdminWriteResult.Stopped(CommandMessage(CommandStatus.STALE, "会话已过期"), false)
    val preparation = prepareAdminReadback(session, invocation, action, before)
    if (preparation is AdminReadbackPreparation.Rejected) return preparation.result
    val expectedInstance = (preparation as AdminReadbackPreparation.Ready).instanceId
    val outcome = try {
        when (val result = session.applyTrustedLobbyAction(LobbyRequest(invocation.source.adminActor(), scope.generation, action))) {
            OperationResult.Accepted -> confirmAdminWrite(session, invocation, action, before, expectedInstance)
            is OperationResult.Rejected -> {
                val unknown = result.toRoomRequestResult() is RoomRequestResult.Unknown ||
                    result.detail?.code == OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED
                val status = if (unknown) CommandStatus.FAILED else when (result.reason) {
                    RejectReason.NOT_AUTHORIZED -> CommandStatus.DENIED
                    RejectReason.DESTROYED, RejectReason.STALE_GENERATION -> CommandStatus.STALE
                    RejectReason.INVALID_ARGUMENT -> CommandStatus.INVALID_ARGUMENT
                    else -> CommandStatus.FAILED
                }
                val text = operationRejectionText(result)
                val code = result.detail?.code?.let { " [" + it.name + "]" }.orEmpty()
                AdminWriteResult.Stopped(CommandMessage(status,
                    if (unknown) "UNKNOWN：" + text + code + "；本项结果未确认，勿盲重试" else "未执行：" + text + code), unknown)
            }
        }
    } catch (error: Exception) {
        adminLogger.log(Level.WARNING, "Admin command execution outcome unknown", error)
        AdminWriteResult.Stopped(CommandMessage(CommandStatus.FAILED, "UNKNOWN：执行时发生异常，结果未确认，请核验状态，勿盲重试"), true)
    }
    if (outcome is AdminWriteResult.Stopped && outcome.unknown) {
        session.recordTrustedLobbyUncertainty(before, expectedInstance)
    }
    return outcome
}

internal fun adminWriteReply(result: AdminWriteResult, confirmed: String, teamNotice: Boolean = false): CommandMessage {
    val reply = when (result) {
        AdminWriteResult.Confirmed -> CommandMessage(CommandStatus.SUCCESS, confirmed)
        is AdminWriteResult.Stopped -> result.reply
    }
    return if (teamNotice) reply.copy(text = reply.text + "\n" + TEAM_MODE_NOTICE) else reply
}

internal fun staleAdminTarget() = CommandMessage(CommandStatus.STALE, "目标已离线、换位或加入化身已变化；未执行，请重新查看 players")
internal fun safeAdminText(text: String): String = buildString {
    text.codePoints().limit(256).forEach { code ->
        when {
            Character.isISOControl(code) -> append(' ')
            code in 0xD800..0xDFFF -> append('�')
            else -> appendCodePoint(code)
        }
    }
    if (text.codePointCount(0, text.length) > 256) append('…')
}
private val adminLogger = Logger.getLogger("tserver.runtime.command.admin")
