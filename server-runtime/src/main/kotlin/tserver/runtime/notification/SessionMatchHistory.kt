package tserver.runtime.notification

import tserver.api.MessageScope
import tserver.api.ResultParticipant
import tserver.api.RoomEvent
import tserver.api.RoomPhase
import tserver.api.match.*
import tserver.api.room.MatchRoster
import tserver.api.room.RoomViewSnapshot
import tserver.api.room.RosterState
import tserver.game.MatchSnapshot
import java.util.ArrayDeque
import java.util.UUID

/**
 * 仅 SessionNotifications 发布事实；查询只读缓存，不拉取 session/engine、不调用插件。
 * 单会话固定 64 条、每条合计 1024 个结果参赛者；不持有无界 seen-ID 集合。
 * 同一会话的代次与真实开局原点按观察顺序推进；高水位拒绝淘汰后的旧结果重播，
 * 同局技术换代依靠真实 origin 身份/时间去重。origin 未知时只承诺同代次去重。
 */
internal class SessionMatchHistory : AutoCloseable {
    private val ownerThread = Thread.currentThread()
    private val lock = Any()
    private val entries = ArrayDeque<MatchHistoryEntry>()
    private var context: MatchHistorySession? = null
    private var available = false
    private var closed = false
    private var sequence = 0L
    private var droppedThrough = 0L
    private var finishedGeneration: Long? = null
    private var lastLogicalMatchId: String? = null
    private var lastStartNanos: Long? = null

    /** 在校验 snapshot 前就切换已确认 report.sessionId，防止旧页透入新会话。 */
    fun observeSession(sessionId: String) = synchronized(lock) {
        check(Thread.currentThread() === ownerThread)
        if (closed || context?.sessionId == sessionId) return@synchronized
        reset()
        context = MatchHistorySession(sessionId, UUID.randomUUID().toString())
    }

    /** 只接受观察边界已经确认的 scope；消息接收快照暂不可用不撤销此前证实的 instance。 */
    fun observeScope(scope: MessageScope) = synchronized(lock) {
        check(Thread.currentThread() === ownerThread)
        if (closed) return@synchronized
        observeSession(scope.sessionId)
        available = true
    }

    fun unavailable() = synchronized(lock) {
        check(Thread.currentThread() === ownerThread)
        available = false
    }

    /** 房间已不再存在时失效；即使之后 sessionId 字符串相同也必须生成新账本上下文。 */
    fun invalidate() = synchronized(lock) {
        check(Thread.currentThread() === ownerThread)
        reset()
    }

    /** 返回是否新增账本记录；不得据此改变既有 RoomEvent.MatchFinished 的分发语义。 */
    fun record(
        event: RoomEvent.MatchFinished,
        resultTick: Long,
        snapshot: MatchSnapshot,
        view: RoomViewSnapshot?,
    ): Boolean = synchronized(lock) {
        check(Thread.currentThread() === ownerThread)
        if (closed || !available || context?.sessionId != event.scope.sessionId ||
            event.scope.phase != RoomPhase.IN_MATCH || snapshot.sessionId.value != event.scope.sessionId ||
            snapshot.generation.value != event.scope.generation) return@synchronized false
        val generation = event.scope.generation
        if (finishedGeneration?.let { generation <= it } == true) return@synchronized false

        val problems = linkedSetOf<MatchHistoryProblem>()
        val facts = snapshot.startFacts?.takeIf {
            it.generation == snapshot.generation && it.origin.matchId.isNotBlank()
        }
        if (facts == null) problems += if (snapshot.startFacts == null) MatchHistoryProblem.START_FACTS_UNAVAILABLE
            else MatchHistoryProblem.START_FACTS_MISMATCH
        val current = view?.takeIf { it.scope == event.scope }
        if (current == null) problems += MatchHistoryProblem.ROOM_VIEW_UNAVAILABLE
        // 不采用 RoomView 给旧后端生成的兼容 ID，也不创建第二个结果 ID。
        val match = current?.currentMatch?.takeIf {
            facts != null && it.sessionId == event.scope.sessionId && it.generation == generation &&
                it.matchId.value == facts.origin.matchId
        }
        if (match == null) problems += MatchHistoryProblem.MATCH_REF_UNAVAILABLE
        val origin = facts?.origin?.takeIf { match != null }
        finishedGeneration = generation
        if (origin != null) {
            // 同局 resync 或已淘汰旧 origin 的迟到事实不会变成新结果。
            if (origin.matchId == lastLogicalMatchId ||
                entries.any { it.match?.matchId?.value == origin.matchId } ||
                lastStartNanos?.let { origin.startedAtNanos < it } == true) {
                return@synchronized false
            }
            lastLogicalMatchId = origin.matchId
            lastStartNanos = origin.startedAtNanos
        }

        val startTick = facts?.sampledTick?.takeIf { it >= 0 }
        if (startTick == null) problems += MatchHistoryProblem.START_TICK_UNAVAILABLE
        val sampledTick = resultTick.takeIf { it >= 0 }
        if (sampledTick == null) problems += MatchHistoryProblem.RESULT_TICK_UNAVAILABLE
        val roster = current?.let { published -> published.roster?.takeIf { it.match == published.currentMatch } }
        if (roster == null) problems += MatchHistoryProblem.ROSTER_UNAVAILABLE
        else if (roster.state != RosterState.READY || roster.problems.isNotEmpty()) {
            problems += MatchHistoryProblem.ROSTER_NOT_READY
        }
        val winners = event.winners.take(MAX_PARTICIPANTS)
        val losers = event.losers.take(MAX_PARTICIPANTS - winners.size)
        if (winners.size != event.winners.size || losers.size != event.losers.size) {
            // 截断本身已是 PARTIAL；不遍历未保留的尾部，也不把前缀当完整结果校验。
            problems += MatchHistoryProblem.PARTICIPANTS_TRUNCATED
        } else if (roster != null && roster.state == RosterState.READY && roster.problems.isEmpty() &&
            !participantsMatchRoster(winners, losers, roster)) {
            problems += MatchHistoryProblem.RESULT_PARTICIPANTS_MISMATCH
        }
        check(sequence < Long.MAX_VALUE) { "Match history sequence exhausted" }
        entries.addLast(MatchHistoryEntry(
            sequence = ++sequence,
            scope = event.scope,
            match = match,
            number = event.number,
            sampledTick = sampledTick,
            source = event.source,
            winners = winners,
            losers = losers,
            startedAt = origin?.startedAt,
            startSampledTick = startTick,
            rosterState = roster?.state,
            rosterRevision = roster?.revision,
            rosterProblems = roster?.problems.orEmpty(),
            quality = if (problems.isEmpty()) MatchHistoryQuality.CORRELATED else MatchHistoryQuality.PARTIAL,
            problems = problems.toList(),
            winnerCount = event.winners.size,
            loserCount = event.losers.size,
        ))
        if (entries.size > CAPACITY) droppedThrough = entries.removeFirst().sequence
        true
    }

    fun query(afterSequence: Long, limit: Int, expectedSession: MatchHistorySession?): MatchHistoryResult {
        if (Thread.currentThread() !== ownerThread) return rejected(MatchHistoryFailure.WRONG_THREAD)
        return synchronized(lock) {
            if (closed) return@synchronized rejected(MatchHistoryFailure.OWNER_CLOSED)
            if (afterSequence < 0 || limit !in 1..CAPACITY) return@synchronized rejected(MatchHistoryFailure.INVALID_ARGUMENT)
            if (afterSequence != 0L && expectedSession == null) {
                return@synchronized rejected(MatchHistoryFailure.CURSOR_CONTEXT_REQUIRED)
            }
            val session = context ?: return@synchronized rejected(MatchHistoryFailure.UNAVAILABLE)
            if (expectedSession != null && expectedSession != session) return@synchronized rejected(MatchHistoryFailure.SESSION_CHANGED)
            if (!available) return@synchronized rejected(MatchHistoryFailure.UNAVAILABLE)
            if (afterSequence > sequence) return@synchronized rejected(MatchHistoryFailure.CURSOR_AHEAD)
            val page = entries.asSequence().filter { it.sequence > afterSequence }.take(limit).toList()
            val next = page.lastOrNull()?.sequence ?: afterSequence
            MatchHistoryResult.Available(MatchHistoryPage(
                session = session,
                entries = page,
                oldestSequence = entries.peekFirst()?.sequence,
                newestSequence = entries.peekLast()?.sequence,
                droppedThroughSequence = droppedThrough,
                cursorGap = afterSequence < droppedThrough,
                nextAfterSequence = next,
                hasMore = next < sequence,
            ))
        }
    }

    override fun close() = synchronized(lock) {
        closed = true
        reset()
    }

    private fun participantsMatchRoster(
        winners: List<ResultParticipant>,
        losers: List<ResultParticipant>,
        roster: MatchRoster,
    ): Boolean {
        // 只索引已保留的最多 1024 人；直接遍历冻结名册，不按名册大小创建集合。
        val remaining = HashMap<String, ResultParticipant>()
        for (participant in winners) {
            if (remaining.put(participant.participantId, participant) != null) return false
        }
        for (participant in losers) {
            if (remaining.put(participant.participantId, participant) != null) return false
        }
        for (entry in roster.entries) {
            if (entry.spectator == true) continue
            if (entry.spectator != false) return false
            val participant = remaining.remove(entry.participantId) ?: return false
            if (participant.slot != entry.slotAtStart || participant.team != entry.teamAtStart) return false
        }
        // 每名非观战者恰好消费一次；剩余项包括陌生 ID 和误报到结果中的观战者。
        return remaining.isEmpty()
    }

    private fun reset() {
        context = null
        available = false
        entries.clear()
        sequence = 0L
        droppedThrough = 0L
        finishedGeneration = null
        lastLogicalMatchId = null
        lastStartNanos = null
    }

    private fun rejected(reason: MatchHistoryFailure) = MatchHistoryResult.Rejected(reason)

    private companion object {
        const val CAPACITY = 64
        const val MAX_PARTICIPANTS = 1024
    }
}
