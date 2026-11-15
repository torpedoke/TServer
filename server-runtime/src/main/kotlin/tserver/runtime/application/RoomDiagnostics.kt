package tserver.runtime.application

import tserver.game.EnginePhase
import tserver.game.ChatColor
import tserver.game.LobbyTeam
import tserver.game.MessageAppearance
import tserver.game.MatchGeneration
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.game.OperationResult.Rejected
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.UnitGameplayFailure
import tserver.game.UnitQuery
import tserver.game.UnitQueryResult

import tserver.api.application.RoomContext
import tserver.api.application.RoomUnit
import tserver.api.application.RoomUnitSnapshot
import tserver.runtime.GameSession
import tserver.runtime.message.MessageSender
import tserver.runtime.message.MessageSubmission
import java.time.Clock
import java.time.Duration

/**
 * 低频发布单位基础快照。HTTP 永远读取这里缓存的不可变值，不直接调用官方反射。
 * 采样与插件共享会话查询额度；失败保留上一份成功快照并附带稳定失败名。
 */
internal class RoomUnitWatch(
    interval: Duration,
    private val clock: Clock,
    private val nanoTime: () -> Long,
) {
    private val intervalNanos = interval.toNanos().also { require(it > 0) }
    private var scope: RoomContext? = null
    private var lastAttemptNanos: Long? = null
    private var snapshot: RoomUnitSnapshot? = null
    private var failure: String? = null

    fun observe(session: GameSession, context: RoomContext, phase: EnginePhase) {
        if (scope != context) {
            scope = context
            lastAttemptNanos = null
            snapshot = null
            failure = null
        }
        if (phase != EnginePhase.IN_MATCH) {
            lastAttemptNanos = null
            snapshot = null
            failure = null
            return
        }
        val now = nanoTime()
        val previousAttempt = lastAttemptNanos
        if (previousAttempt != null && now - previousAttempt < intervalNanos) return
        lastAttemptNanos = now
        when (val result = session.readUnits(UnitQuery(
            includeDead = false,
            limit = MAX_PUBLISHED_UNITS,
        ))) {
            is UnitQueryResult.Available -> {
                val sampled = result.snapshot
                snapshot = RoomUnitSnapshot(
                    tick = sampled.tick,
                    sampledAt = clock.instant(),
                    units = sampled.units.map { unit ->
                        RoomUnit(
                            unitId = unit.ref.id,
                            typeKey = unit.typeKey,
                            ownerSlot = unit.ownerSlot,
                            team = unit.team,
                            hp = unit.hp,
                            maxHp = unit.maxHp,
                            x = unit.x,
                            y = unit.y,
                            dead = unit.dead,
                        )
                    },
                )
                failure = null
            }

            is UnitQueryResult.Rejected -> {
                failure = result.reason.name
                if (result.reason == UnitGameplayFailure.NOT_READY) snapshot = null
            }
        }
    }

    fun snapshotFor(context: RoomContext): RoomUnitSnapshot? =
        snapshot.takeIf { scope == context }

    fun failureFor(context: RoomContext): String? =
        failure.takeIf { scope == context }
}

private const val MAX_PUBLISHED_UNITS = 16_384

/** 对局结果原始观察日志；展示官方采样字段，不自行推断整局胜负。 */
internal class MatchOutcomeWatch {
    private var generation: MatchGeneration? = null
    private var previous: Map<tserver.game.MatchParticipantId, Pair<tserver.game.PlayerMatchState, Boolean>> = emptyMap()

    fun observe(snapshot: MatchSnapshot) {
        if (snapshot.generation != generation) {
            generation = snapshot.generation
            previous = emptyMap()
        }
        if (snapshot.participants.isEmpty()) return
        val current = snapshot.participants.asSequence()
            .filter { !it.spectator.orFalse() }
            .mapNotNull { player -> player.participantId?.let { id ->
                player.matchState?.let { id to (it.copy(sampledTick = null) to player.connected) }
            } }
            .toMap()
        current.forEach { (id, value) ->
            if (previous[id] != value) {
                val player = snapshot.participants.firstOrNull { it.participantId == id } ?: return@forEach
                val state = requireNotNull(player.matchState)
                println(
                    "[对局状态采样] 代次=${snapshot.generation.value} tick=${state.sampledTick ?: "-"} " +
                        "参赛者=${id.value} 连接身份=${player.id.value} 槽位=${player.slot} 队伍=${teamText(player.team)} " +
                        "在线=${if (value.second) "是" else "否"} " +
                        "投降(E)=${state.surrendered} 科技失败(F)=${state.defeatedByTech} " +
                        "单位全灭(G)=${state.wipedOut} 胜利广播标记(H)=${state.victory} " +
                        "手动共享控制(I)=${state.sharedControlManual} 自动共享控制(J)=${state.sharedControlAutomatic}",
                )
            }
        }
        previous = current
    }
}

internal fun printMatchEvent(event: tserver.runtime.MatchEvent) {
    val prefix = "代次=${event.context.generation.value} tick=${event.context.tick}"
    when (event) {
        is tserver.runtime.MatchEvent.PlayerState -> {
            val action = when (event.kind) {
                tserver.runtime.PlayerMatchEventKind.SURRENDERED -> "已执行投降"
                tserver.runtime.PlayerMatchEventKind.TECH_DEFEATED -> "科技失败标记已设置"
                tserver.runtime.PlayerMatchEventKind.WIPED_OUT -> "单位全灭"
                tserver.runtime.PlayerMatchEventKind.VICTORY_ANNOUNCED -> "官方已播报胜利"
            }
            println("[对局事件] $prefix 玩家=${event.participant.name ?: event.participant.id.value} " +
                "参赛者=${event.participant.id.value}：$action")
        }
        is tserver.runtime.MatchEvent.Finished -> {
            val result = event.result
            val source = when (result.source) {
                tserver.runtime.MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT -> "官方胜利播报标记"
                tserver.runtime.MatchResultSource.INFERRED_STANDARD_ELIMINATION -> "标准淘汰规则推断"
            }
            fun names(players: List<tserver.runtime.MatchParticipant>) = players.joinToString { player ->
                "${player.name ?: player.id.value}（${teamText(player.team)}）"
            }
            val detail = if (result.draw) "无存活队伍，记录平局"
                else "胜方：${names(result.winners)}；败方：${names(result.losers)}"
            println("[对局结果] $prefix 来源=$source；$detail；结果已记录，交由房间结束策略处理。")
        }
    }
}

private fun Boolean?.orFalse(): Boolean = this == true

internal fun OperationResult.toChinese(): String = when (this) {
    Accepted -> "成功"
    is Rejected -> "拒绝（${tserver.runtime.operationRejectionText(this)}）"
}

internal fun tserver.game.EnginePhase.toChinese(): String = when (this) {
    tserver.game.EnginePhase.ABSENT -> "未加载"
    tserver.game.EnginePhase.READY -> "已就绪"
    tserver.game.EnginePhase.LOBBY -> "战役室已开放"
    tserver.game.EnginePhase.IN_MATCH -> "对局中"
    tserver.game.EnginePhase.DESTROYED -> "已销毁"
}

private fun tserver.game.RejectReason.toChinese(): String = when (this) {
    tserver.game.RejectReason.UNSUPPORTED -> "暂不支持"
    tserver.game.RejectReason.INVALID_STATE -> "操作条件不满足，服务端未提供细化原因"
    tserver.game.RejectReason.STALE_GENERATION -> "对局代次已过期"
    tserver.game.RejectReason.DESTROYED -> "服务器已关闭"
    tserver.game.RejectReason.INVALID_CONFIGURATION -> "运行配置无效"
    tserver.game.RejectReason.LOAD_FAILED -> "引擎加载失败"
    tserver.game.RejectReason.RELEASE_FAILED -> "资源释放失败"
    tserver.game.RejectReason.OPEN_FAILED -> "战役室开放失败"
    tserver.game.RejectReason.NOT_AUTHORIZED -> "没有房间控制权限"
    tserver.game.RejectReason.INVALID_ARGUMENT -> "操作参数无效"
}

/** 名册心跳；ping 每次采样都会变，因此它不参与「是否变化」的判定。 */
private const val ROSTER_HEARTBEAT_NANOS = 5_000_000_000L

/**
 * 战役室名册的命令行视图。只在成员进出、字段变化或心跳到期时输出，
 * 不随每个 100ms 采样刷屏。命令行输出是当前唯一的运维界面。
 */
internal class RoomRosterWatch {
    private var generation: MatchGeneration? = null
    private var previous: Map<PlayerId, String> = emptyMap()
    private var lastPrintAt = 0L

    fun observe(snapshot: MatchSnapshot) {
        if (snapshot.generation != generation) {
            generation = snapshot.generation
            println("名册代次：${snapshot.generation.value}")
        }
        val current = snapshot.players.associateBy { it.id }
        val stable = current.mapValues { (_, player) -> stableKey(player) }
        val joined = current.keys - previous.keys
        val left = previous.keys - current.keys
        val changed = stable.any { (id, key) -> previous[id] != key }
        if (joined.isNotEmpty() || left.isNotEmpty() || changed) {
            joined.forEach { id ->
                val player = current.getValue(id)
                println("玩家加入：${describe(player)}")
            }
            left.forEach { println("玩家离开：${it.value}") }
            previous = stable
            printRoster(snapshot)
            lastPrintAt = System.nanoTime()
            return
        }
        val now = System.nanoTime()
        if (current.isNotEmpty() && now - lastPrintAt > ROSTER_HEARTBEAT_NANOS) {
            printRoster(snapshot)
            lastPrintAt = now
        }
    }

    private fun stableKey(player: PlayerView): String = listOf(
        player.name, player.slot, player.team, player.ai, player.spectator,
        player.connected, player.remoteHuman,
    ).joinToString("|")

    private fun printRoster(snapshot: MatchSnapshot) {
        val controller = snapshot.controller
        println(
            "[名册] ${snapshot.players.size} 人  代次=${snapshot.generation.value}  " +
                "tick=${snapshot.tick ?: "-"}  控制者=${controller?.value ?: "无"}",
        )
        snapshot.players.forEach { player ->
            val mark = if (player.id == controller) "*" else " "
            println("  $mark ${describe(player)}")
        }
    }

    private fun describe(player: PlayerView): String = buildString {
        append(player.id.value)
        append(" 槽位=").append(player.slot)
        append(" 名字=").append(player.name ?: "未采样")
        append(" 队伍=").append(teamText(player.team))
        append(" ping=").append(player.pingMillis?.takeIf { it >= 0 }?.let { "${it}ms" } ?: "-")
        append(if (player.ai == true) " AI" else " 真人")
        if (player.spectator == true) append(" 旁观")
        if (!player.connected) append(" 离线")
    }
}

/**
 * 被拒绝的操作回一句系统消息。此前玩家只看到"没反应"，无法区分"没收到"和"被拒绝"。
 * 当前通过会话消息服务定向发送；目标只从当前连接快照解析。
 */
internal fun reportRejection(session: GameSession, replies: MessageSender, actor: PlayerId, what: String, result: OperationResult) {
    if (result !is Rejected) return
    val target = session.messageSnapshot()?.recipients?.firstOrNull { it.player == actor } ?: return
    submitCoreMessage(replies, broadcast = false,
        target = target,
        text = "你的$what 被拒绝：${tserver.runtime.operationRejectionText(result)}",
        appearance = MessageAppearance.ServerLabel(ChatColor.YELLOW))
}

private fun submitCoreMessage(
    sender: MessageSender,
    broadcast: Boolean,
    text: String,
    appearance: MessageAppearance,
    target: tserver.game.MessageConnectionRef? = null,
) {
    val submission = if (broadcast) sender.broadcast(text, appearance)
        else target?.let { sender.send(it, text, appearance) } ?: return
    when (submission) {
        is MessageSubmission.Rejected -> System.err.println("消息入队失败：${submission.reason}")
        is MessageSubmission.Accepted -> submission.completion.whenComplete { report, error ->
            if (error != null) System.err.println("消息发送失败：${error.javaClass.simpleName}")
            else if (report.failure != null) System.err.println("消息发送失败：${report.failure}")
        }
    }
}

private fun teamText(team: LobbyTeam?): String = when (team) {
    null -> "未采样"
    LobbyTeam.Auto -> "自动"
    is LobbyTeam.Fixed -> "固定(${team.index})"
}
