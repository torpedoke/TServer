package tserver.api.match

import tserver.api.MessageScope
import tserver.api.ResultParticipant
import tserver.api.RoomResultSource
import tserver.api.room.RosterProblem
import tserver.api.room.RosterState
import java.time.Instant
import java.util.Collections

/**
 * 一份会话内存账本的游标上下文。historyId 只区分账本生命周期，不是比赛/结果 ID，
 * 不具备授权含义，也不是可跨进程恢复的凭据；分页时须原样传回。
 */
data class MatchHistorySession(val sessionId: String, val historyId: String)

/** CORRELATED 表示真实比赛、READY 冻结非观战名册和完整结果身份已关联，不承诺最终单位帧、持久化或业务结算完成。 */
enum class MatchHistoryQuality { CORRELATED, PARTIAL }
enum class MatchHistoryProblem {
    START_FACTS_UNAVAILABLE, START_FACTS_MISMATCH, START_TICK_UNAVAILABLE,
    ROOM_VIEW_UNAVAILABLE, MATCH_REF_UNAVAILABLE, ROSTER_UNAVAILABLE, ROSTER_NOT_READY,
    RESULT_TICK_UNAVAILABLE, PARTICIPANTS_TRUNCATED,
    /** 结果身份重复、重叠，或 id/slot/team 未完整对应 READY 冻结非观战名册；不按名称匹配。 */
    RESULT_PARTICIPANTS_MISMATCH,
}

/**
 * 已观测 MatchFinished 的一次不可变记录；不是最终单位快照或持久化比赛结果。
 * sequence 只在 [MatchHistorySession] 内单调递增，不是比赛 ID；比赛身份仅取自可信 [match]。
 * 缺真实开局 origin 时 match 为 null，不能用 number、generation 或随机 ID 推测逻辑比赛。
 * rosterState/problems 是结果记录时的目录证据，后续名册补全不会改写本条历史。
 */
class MatchHistoryEntry(
    val sequence: Long,
    val scope: MessageScope,
    val match: MatchRef?,
    /** 既有 MatchFinished.number，仅为会话内的开局编号。 */
    val number: Long,
    /** MatchFinished 的源事实采样 tick，不是查询 tick，也不是最终单位帧 tick。 */
    val sampledTick: Long?,
    val source: RoomResultSource,
    winners: List<ResultParticipant>,
    losers: List<ResultParticipant>,
    val startedAt: Instant?,
    val startSampledTick: Long?,
    val rosterState: RosterState?,
    val rosterRevision: Long?,
    rosterProblems: List<RosterProblem>,
    val quality: MatchHistoryQuality,
    problems: List<MatchHistoryProblem>,
    /** 原始结果人数；保留列表可能因合计 1024 人的上限而截断，见 PARTICIPANTS_TRUNCATED。 */
    val winnerCount: Int = winners.size,
    val loserCount: Int = losers.size,
) {
    init {
        require(winners.size <= 1024 && losers.size <= 1024 - winners.size)
        require(winnerCount >= winners.size && loserCount >= losers.size)
    }
    val winners: List<ResultParticipant> = Collections.unmodifiableList(ArrayList(winners))
    val losers: List<ResultParticipant> = Collections.unmodifiableList(ArrayList(losers))
    val rosterProblems: List<RosterProblem> = Collections.unmodifiableList(ArrayList(rosterProblems))
    val problems: List<MatchHistoryProblem> = Collections.unmodifiableList(ArrayList(problems))
}

/**
 * 固定最多保留 64 条，按 sequence 升序返回。oldest/newest 为当前保留范围，空账本为 null。
 * droppedThroughSequence 是已淘汰的最大序号（未淘汰为 0）；cursorGap 精确表示
 * afterSequence < droppedThroughSequence，包括 afterSequence=0 的首次查询。
 * nextAfterSequence 是本页最后一条序号；空页沿用输入游标。hasMore 表示本账本还有后续记录。
 */
class MatchHistoryPage(
    val session: MatchHistorySession,
    entries: List<MatchHistoryEntry>,
    val oldestSequence: Long?,
    val newestSequence: Long?,
    val droppedThroughSequence: Long,
    val cursorGap: Boolean,
    val nextAfterSequence: Long,
    val hasMore: Boolean,
) {
    init { require(entries.size <= 64) }
    val entries: List<MatchHistoryEntry> = Collections.unmodifiableList(ArrayList(entries))
}

enum class MatchHistoryFailure {
    UNSUPPORTED, WRONG_THREAD, OWNER_CLOSED, UNAVAILABLE, INVALID_ARGUMENT,
    /** 非零游标必须带原页返回的会话上下文。 */
    CURSOR_CONTEXT_REQUIRED,
    /** 上下文不属于当前账本；拒绝返回新会话的记录。 */
    SESSION_CHANGED,
    /** 拒绝跳过尚未观测的未来序号。 */
    CURSOR_AHEAD,
}
sealed interface MatchHistoryResult {
    data class Available(val page: MatchHistoryPage) : MatchHistoryResult
    data class Rejected(val reason: MatchHistoryFailure) : MatchHistoryResult
}
