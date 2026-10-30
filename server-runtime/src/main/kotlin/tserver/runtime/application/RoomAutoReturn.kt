package tserver.runtime.application

import tserver.api.AutomationPlayer
import tserver.api.RoomLifecycleAction
import tserver.api.RoomLifecycleModeContext
import tserver.api.RoomLifecycleTrigger
import tserver.game.EnginePhase
import tserver.game.MatchSnapshot
import tserver.runtime.GameSession
import tserver.runtime.MatchResultSource
import tserver.runtime.SessionEndReason
import tserver.runtime.SessionEndRequest
import tserver.runtime.SessionEndState
import tserver.runtime.SessionEndTarget
import java.time.Duration

enum class ResultReturnPolicy { DISABLED, OFFICIAL_ONLY, STANDARD_ELIMINATION }
enum class PendingRoomTransition { CLOSE, RESTART }

data class RoomAutoReturnPolicy(
    val resultPolicy: ResultReturnPolicy = ResultReturnPolicy.OFFICIAL_ONLY,
    val delaySeconds: Int = 10,
    /** 零表示关闭空房兜底；在线观战者也算有人。 */
    val emptyGrace: Duration = Duration.ofSeconds(30),
    /** 结果或空房触发结束后的房间处置方式。 */
    val endMode: String = RoomLifecycleModeRegistry.RETURN_TO_LOBBY,
) {
    init {
        require(delaySeconds in 0..3600)
        require(!emptyGrace.isNegative && emptyGrace <= Duration.ofDays(1))
    }
}

/** 只在房间循环的事件和插件回调之后运行；结果记录本身仍不操作引擎。 */
internal class RoomAutoReturn(
    private val policy: RoomAutoReturnPolicy,
    private val lifecycleModes: RoomLifecycleModeRegistry,
    private val nanoTime: () -> Long,
) {
    private var scope: Pair<tserver.game.SessionId, tserver.game.MatchGeneration>? = null
    private var emptySince: Long? = null
    private var attempted = false
    private var roomTransition: PendingRoomTransition? = null

    fun observe(session: GameSession, snapshot: MatchSnapshot, deferred: Boolean) {
        val report = session.report()
        if (snapshot.sessionId != report.sessionId || snapshot.generation != report.generation) return
        val context = report.sessionId to report.generation
        if (scope != context || report.phase != EnginePhase.IN_MATCH) {
            scope = context
            emptySince = null
            attempted = false
            roomTransition = null
        }
        if (report.phase != EnginePhase.IN_MATCH) return

        val now = nanoTime()
        if (snapshot.hasOnlineHuman()) emptySince = null
        else if (emptySince == null) emptySince = now

        if (attempted || deferred) return
        // 不改写管理员/插件的延迟，也不自动重试失败或执行结果不确定的结束操作。
        session.lifecycleStatus()?.let { operation ->
            if (operation.state == SessionEndState.PENDING || operation.uncertain ||
                (operation.request.sessionId == report.sessionId && operation.request.generation == report.generation)) return
        }
        val result = session.matchResult()
        val reason = when {
            policy.resultPolicy != ResultReturnPolicy.DISABLED && result != null &&
                (result.source == MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT || session.hasOfficialVictoryAnnouncement()) ->
                SessionEndReason.OFFICIAL_RESULT
            policy.resultPolicy == ResultReturnPolicy.STANDARD_ELIMINATION && result != null ->
                SessionEndReason.INFERRED_RESULT
            !policy.emptyGrace.isZero && emptySince?.let { now - it >= policy.emptyGrace.toNanos() } == true -> {
                // 宽限到期后重新采样，避免用上一份空名册回收已经有重连玩家的房间。
                val fresh = session.snapshot()
                if (fresh.sessionId != report.sessionId || fresh.generation != report.generation || fresh.hasOnlineHuman()) {
                    emptySince = null
                    return
                }
                SessionEndReason.EMPTY_ROOM
            }
            else -> return
        }
        attempted = true
        val modeContext = RoomLifecycleModeContext(
            trigger = if (reason == SessionEndReason.EMPTY_ROOM) {
                RoomLifecycleTrigger.EMPTY_ROOM
            } else {
                RoomLifecycleTrigger.MATCH_RESULT
            },
            generation = report.generation.value,
            players = snapshot.participants.asSequence()
                .filter { it.generation == report.generation }
                .mapNotNull { player ->
                    val participant = player.participantId ?: return@mapNotNull null
                    AutomationPlayer(
                        id = participant.value,
                        slot = player.slot,
                        connected = player.connected,
                        remoteHuman = player.remoteHuman,
                        ai = player.ai,
                        spectator = player.spectator,
                    )
                }
                .toList(),
        )
        val action = when (val resolved = lifecycleModes.resolve(policy.endMode, modeContext)) {
            is RoomLifecycleModeResolution.Action -> resolved.action
            RoomLifecycleModeResolution.Deferred -> {
                attempted = false
                return
            }
            is RoomLifecycleModeResolution.Unavailable -> {
                System.err.println("房间结束模式不可用：${policy.endMode}（${resolved.detail}），改用 return_to_lobby。")
                RoomLifecycleAction.RETURN_TO_LOBBY
            }
        }
        val target = when (action) {
            RoomLifecycleAction.RETURN_TO_LOBBY, RoomLifecycleAction.OPEN_ROOM ->
                SessionEndTarget.RETURN_TO_LOBBY
            RoomLifecycleAction.CLOSE_ROOM, RoomLifecycleAction.RESTART_ROOM ->
                SessionEndTarget.CLOSE
        }
        if (action == RoomLifecycleAction.OPEN_ROOM) {
            System.err.println("房间结束模式 ${policy.endMode} 返回了只适用于启动的 open_room，改用 return_to_lobby。")
        }
        val previousOperationId = session.lifecycleStatus()?.id
        session.requestEnd(SessionEndRequest(
            report.sessionId,
            report.generation,
            target,
            reason,
            if (reason == SessionEndReason.EMPTY_ROOM) 0 else policy.delaySeconds,
        ))
        val operation = session.lifecycleStatus()
        if (operation != null && operation.id != previousOperationId && operation.request.target == SessionEndTarget.CLOSE &&
            operation.request.sessionId == report.sessionId && operation.request.generation == report.generation) {
            roomTransition = when (action) {
                RoomLifecycleAction.CLOSE_ROOM -> PendingRoomTransition.CLOSE
                RoomLifecycleAction.RESTART_ROOM -> PendingRoomTransition.RESTART
                RoomLifecycleAction.RETURN_TO_LOBBY, RoomLifecycleAction.OPEN_ROOM -> null
            }
        }
    }

    /** 房间循环取走一次需要外层 RoomHost 完成的关闭或重启。 */
    fun consumeRoomTransition(): PendingRoomTransition? =
        roomTransition.also { roomTransition = null }

    private fun MatchSnapshot.hasOnlineHuman(): Boolean = players.any {
        // 名册行代次异常也不能把一个仍在线的真人当成无人，宁可保留房间待下一次采样。
        it.connected && it.remoteHuman
    }
}
