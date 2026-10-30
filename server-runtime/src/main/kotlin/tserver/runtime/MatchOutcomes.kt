package tserver.runtime

import tserver.game.*

/** 标准淘汰推断须由组装点显式启用；不承诺覆盖 Mod 自定义胜负。 */
enum class MatchOutcomePolicy { OBSERVE_ONLY, STANDARD_ELIMINATION }

enum class PlayerMatchEventKind { SURRENDERED, TECH_DEFEATED, WIPED_OUT, VICTORY_ANNOUNCED }
enum class MatchResultSource { OFFICIAL_VICTORY_ANNOUNCEMENT, INFERRED_STANDARD_ELIMINATION }

data class MatchEventContext(val sessionId: SessionId, val generation: MatchGeneration, val tick: Long)

data class MatchParticipant(
    val id: MatchParticipantId,
    val name: String?,
    val slot: Int,
    val team: LobbyTeam?,
)

data class MatchResult(
    val context: MatchEventContext,
    val source: MatchResultSource,
    val winners: List<MatchParticipant>,
    val losers: List<MatchParticipant>,
) {
    val draw: Boolean get() = winners.isEmpty()
}

sealed interface MatchEvent {
    val context: MatchEventContext

    data class PlayerState(
        override val context: MatchEventContext,
        val participant: MatchParticipant,
        val kind: PlayerMatchEventKind,
    ) : MatchEvent

    data class Finished(val result: MatchResult) : MatchEvent {
        override val context: MatchEventContext get() = result.context
    }
}

/**
 * 由唯一会话循环驱动，消费不可变采样并返回本轮新事件，不写引擎、不调用结束操作。
 * 每代每名参赛者的各项事实最多发布一次，整局结果最多记录一次。
 */
class SessionMatchOutcomes(private val policy: MatchOutcomePolicy = MatchOutcomePolicy.OBSERVE_ONLY) {
    private var scope: Pair<SessionId, MatchGeneration>? = null
    private val published = mutableMapOf<MatchParticipantId, MutableSet<PlayerMatchEventKind>>()
    private val lastSampleTick = mutableMapOf<MatchParticipantId, Long>()
    private var initialTeams: Map<MatchParticipantId, LobbyTeam.Fixed>? = null
    private var initialRules: MatchRules? = null
    private var inferenceInvalidated = false
    private var result: MatchResult? = null

    @Synchronized
    fun result(): MatchResult? = result

    /** 推断结果已占用一次性结果记录后，仍单独保留随后实际采样到的官方胜利事实。 */
    @Synchronized
    fun hasOfficialVictoryAnnouncement(report: EngineReport): Boolean =
        scope == (report.sessionId to report.generation) &&
            published.values.any { PlayerMatchEventKind.VICTORY_ANNOUNCED in it }

    @Synchronized
    fun observe(report: EngineReport, snapshot: MatchSnapshot): List<MatchEvent> {
        // 不让旧代次或其他会话的快照清掉当前结果。
        if (snapshot.sessionId != report.sessionId || snapshot.generation != report.generation) return emptyList()
        val currentScope = report.sessionId to report.generation
        if (scope != currentScope) {
            scope = currentScope
            published.clear()
            lastSampleTick.clear()
            initialTeams = null
            initialRules = null
            inferenceInvalidated = false
            result = null
        }
        if (report.phase != EnginePhase.IN_MATCH) return emptyList()
        val events = mutableListOf<MatchEvent>()
        val players = snapshot.participants.filter { it.spectator == false }
        val ids = players.mapNotNull { it.participantId }
        if (ids.distinct().size != ids.size) return emptyList()
        val fresh = players.filter { player ->
            val id = player.participantId ?: return@filter false
            val tick = player.matchState?.sampledTick ?: return@filter false
            player.generation == report.generation && tick >= 0 && tick >= (lastSampleTick[id] ?: -1)
        }
        fresh.forEach { player ->
            val id = requireNotNull(player.participantId)
            val state = requireNotNull(player.matchState)
            val tick = requireNotNull(state.sampledTick)
            lastSampleTick[id] = tick
            val once = published.getOrPut(id) { mutableSetOf() }
            val context = MatchEventContext(report.sessionId, report.generation, tick)
            fun emit(occurred: Boolean, kind: PlayerMatchEventKind) {
                if (occurred && once.add(kind)) events += MatchEvent.PlayerState(context, player.participant(), kind)
            }
            emit(state.surrendered, PlayerMatchEventKind.SURRENDERED)
            emit(state.defeatedByTech, PlayerMatchEventKind.TECH_DEFEATED)
            emit(state.wipedOut, PlayerMatchEventKind.WIPED_OUT)
            emit(state.victory, PlayerMatchEventKind.VICTORY_ANNOUNCED)
        }
        // 不完整、未知身份、混合 tick、过期样本均不能推出胜负。
        if (result != null || players.isEmpty() || fresh.size != players.size ||
            snapshot.participants.any { it.spectator == null } ||
            fresh.any { it.team !is LobbyTeam.Fixed }) return events
        val ticks = fresh.map { requireNotNull(it.matchState).sampledTick }.distinct()
        val tick = ticks.singleOrNull() ?: return events
        val teams = fresh.associate { requireNotNull(it.participantId) to (it.team as LobbyTeam.Fixed) }
        val explicitWinners = fresh.filter { it.matchState?.victory == true }.map { it.team }.toSet()
        val source: MatchResultSource
        val winningTeams: Set<LobbyTeam?>
        if (explicitWinners.isNotEmpty()) {
            source = MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT
            winningTeams = explicitWinners
        } else {
            if (policy != MatchOutcomePolicy.STANDARD_ELIMINATION) return events
            // 全员离线后的淘汰采样不能推出胜者；空房由 RoomAutoReturn 单独处理。
            if (fresh.none { it.connected && it.remoteHuman }) return events
            val rules = snapshot.matchRules ?: return events
            val active = fresh.filter { player ->
                val state = requireNotNull(player.matchState)
                !state.wipedOut && (rules.sharedControl || !state.defeatedByTech)
            }.map { it.team }.toSet()
            if (initialTeams == null) {
                // 先真实观察到至少两支存活队伍才启用推断，单人／单队不自动胜利。
                if (active.size >= 2) {
                    initialTeams = teams
                    initialRules = rules
                }
                return events
            }
            if (initialTeams != teams || initialRules != rules) inferenceInvalidated = true
            if (inferenceInvalidated || active.size > 1) return events
            source = MatchResultSource.INFERRED_STANDARD_ELIMINATION
            winningTeams = active
        }
        val (winners, losers) = fresh.partition { it.team in winningTeams }
        val recorded = MatchResult(
            MatchEventContext(report.sessionId, report.generation, tick), source,
            winners.map { it.participant() }, losers.map { it.participant() },
        )
        result = recorded
        events += MatchEvent.Finished(recorded)
        return events
    }

    private fun PlayerView.participant() = MatchParticipant(requireNotNull(participantId), name, slot, team)
}
