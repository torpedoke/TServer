package tserver.runtime.application

import tserver.runtime.toApiAuthenticatedAccount

import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.RoomResultSource
import tserver.api.policy.AutomaticEndAction
import tserver.api.policy.AutomaticEndDecision
import tserver.api.policy.AutomaticEndIntentBlocker
import tserver.api.policy.AutomaticEndOperation
import tserver.api.policy.AutomaticEndOperationState
import tserver.api.policy.AutomaticEndProtection
import tserver.api.policy.AutomaticEndProtectionKind
import tserver.room.GamePhase
import tserver.room.RoomSampleQuality
import tserver.api.policy.RecordedMatchResult
import tserver.api.room.ConnectionView
import tserver.game.EnginePhase
import tserver.game.LobbyTeam
import tserver.game.MatchSnapshot
import tserver.runtime.GameSession
import tserver.runtime.MatchResultSource
import tserver.runtime.SessionEndReason
import tserver.runtime.SessionEndRequest
import tserver.runtime.SessionEndState
import tserver.runtime.SessionEndTarget
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.runtime.policy.AutomaticEndIntentExecutor
import tserver.runtime.policy.AutomaticEndEvidence
import tserver.api.policy.AutomaticEndIntentSource
import java.time.Duration

enum class ResultReturnPolicy { DISABLED, OFFICIAL_ONLY, STANDARD_ELIMINATION }
enum class PendingRoomTransition { CLOSE, RESTART }


data class RoomAutoReturnPolicy(
    val resultPolicy: ResultReturnPolicy = ResultReturnPolicy.OFFICIAL_ONLY,
    val delaySeconds: Int = 30,
    /** Zero disables the empty-room fallback; online spectators count as present. */
    val emptyGrace: Duration = Duration.ofMinutes(2),
    val endMode: String = BuiltInEndModes.RETURN_TO_LOBBY,
) {
    init {
        require(delaySeconds in 0..3600)
        require(!emptyGrace.isNegative && emptyGrace <= Duration.ofDays(1))
        // 未知模式在组装点拒绝，不在运行期静默改写房间配置。
        require(BuiltInEndModes.isBuiltIn(endMode)) {
            "room.end.mode 必须是 ${BuiltInEndModes.RETURN_TO_LOBBY}、${BuiltInEndModes.CLOSE_ROOM}、" +
                "${BuiltInEndModes.RESTART_ROOM}，实际为：$endMode"
        }
    }
}

/**
 * Fact publication -> selected/default decision -> protection/hard constraints -> one lifecycle executor.
 * No default business trigger may decide whether a selected provider is evaluated.
 */
internal class RoomAutoReturn(
    private val policy: RoomAutoReturnPolicy,
    private val nanoTime: () -> Long,
    private val policyRuntime: RoomPolicyRuntime? = null,
    private val workerReplacement: WorkerReplacementRequest? = null,
) {
    private val supportedActions = AutomaticEndAction.entries.filterTo(linkedSetOf()) {
        it != AutomaticEndAction.RECYCLE_WORKER || workerReplacement != null
    }
    private var scope: MessageScope? = null
    private var matchId: String? = null
    private var emptySince: Long? = null
    private var lastEmptySample: Long? = null
    private var effectiveEmptyNanos = 0L
    private var factsRevision = 0L
    private var roomTransition: PendingRoomTransition? = null


    /** Publish the scope before plugin callbacks, even when the default rule would currently Wait. */
    fun observeScope(session: GameSession) {
        val report = session.report()
        val ledger = session.automaticEndIntentLedger()
        ledger.reconcile(session::lifecycleStatus)
        ledger.dispatchNotifications()
        if (report.phase != EnginePhase.IN_MATCH) { ledger.observeScope(null); return }
        matchScope(session, report)?.let(session::observePolicyScope)
    }

    /** Failed/unknown sampling breaks continuous-empty evidence; it never means zero players. */
    fun observationUnavailable() { clearEmptyEvidence() }

    /** True after handing off retirement of this JVM. */
    fun observe(session: GameSession, snapshot: MatchSnapshot): Boolean {
        val report = session.report()
        val ledger = session.automaticEndIntentLedger()
        ledger.reconcile(session::lifecycleStatus)
        if (snapshot.sessionId != report.sessionId || snapshot.generation != report.generation) {
            observationUnavailable()
            return false
        }
        if (report.phase != EnginePhase.IN_MATCH) {
            scope = null
            matchId = null
            ledger.observeScope(null)
            roomTransition = null
            clearEmptyEvidence()
            return false
        }
        val currentScope = matchScope(session, report) ?: run { observationUnavailable(); return false }
        val origin = report.matchTimeOrigin
        if (scope != currentScope || (origin != null && matchId != null && origin.matchId != matchId)) {
            scope = currentScope
            clearEmptyEvidence()
            // Old-scope keys remain bounded until a confirmed lobby boundary; they cannot regain authority.
            roomTransition = null
        }
        matchId = origin?.matchId
        session.observePolicyScope(currentScope)
        val now = nanoTime()
        val present = snapshot.hasOnlineHuman()
        observeEmpty(currentScope, present, now)
        val protected = policyRuntime?.protectionSnapshot().orEmpty()
        val operation = session.lifecycleStatus()?.takeIf {
            it.request.sessionId == report.sessionId && it.request.generation == report.generation
        }
        val result = session.matchResult()
        val recorded = result?.let {
            RecordedMatchResult(
                source = if (it.source == MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT)
                    RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT else RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = it.winners.map { participant -> participant.id.value },
                losers = it.losers.map { participant -> participant.id.value },
            )
        }
        var defaultReason: SessionEndReason? = null
        val default: () -> AutomaticEndDecision = {
            defaultReason = when {
                policy.resultPolicy != ResultReturnPolicy.DISABLED && result != null &&
                    (result.source == MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT || session.hasOfficialVictoryAnnouncement()) ->
                    SessionEndReason.OFFICIAL_RESULT
                policy.resultPolicy == ResultReturnPolicy.STANDARD_ELIMINATION && result != null -> SessionEndReason.INFERRED_RESULT
                !present && !policy.emptyGrace.isZero && effectiveEmptyNanos >= policy.emptyGrace.toNanos() -> SessionEndReason.EMPTY_ROOM
                else -> null
            }
            defaultReason?.let { reason ->
                AutomaticEndDecision.Propose(BuiltInEndModes.action(policy.endMode), durationFor(reason),
                    "default:${reason.name}")
            } ?: AutomaticEndDecision.Wait
        }
        val evaluation = policyRuntime?.evaluateAutomaticEnd(
            scope = currentScope,
            phase = GamePhase.IN_MATCH,
            // A matching direct backend sample is fresh. Failed/mismatched samples never enter evaluation.
            quality = RoomSampleQuality.FRESH,
            players = snapshot.connections(),
            currentOperation = operation?.let {
                AutomaticEndOperation(it.id.toString(), it.submittedAt,
                    if (it.uncertain) AutomaticEndOperationState.UNKNOWN else when (it.state) {
                        SessionEndState.PENDING -> AutomaticEndOperationState.PENDING
                        SessionEndState.COMPLETED -> AutomaticEndOperationState.COMPLETED
                        SessionEndState.FAILED -> AutomaticEndOperationState.FAILED
                    }, Duration.ofSeconds(session.lifecycleRemainingDelaySeconds()?.toLong() ?: 0))
            },
            default = default,
            resultSource = recorded?.source,
            recordedResult = recorded,
            emptyDuration = Duration.ofNanos(effectiveEmptyNanos),
            matchStartedAt = origin?.startedAt,
            matchElapsed = origin?.let { (now - it.startedAtNanos).takeIf { elapsed -> elapsed >= 0 }?.let(Duration::ofNanos) },
            matchId = origin?.matchId,
            factsRevision = ++factsRevision,
            protectionFacts = protected,
            continuousEmptyDuration = Duration.ofNanos(emptySince?.let { (now - it).coerceAtLeast(0) } ?: 0),
            supportedActions = supportedActions,
        )
        val decision = (evaluation?.decision ?: default()) as? AutomaticEndDecision.Propose
        val evidence = AutomaticEndEvidence(origin?.matchId, snapshot.connections(), recorded)
        val offered = decision?.let {
            val usedDefault = evaluation?.usedDefault ?: true
            val reason = if (usedDefault) defaultReason else SessionEndReason.POLICY
            if (reason == null) return@let null
            val owner = if (usedDefault) "@host" else requireNotNull(evaluation?.provider).owner
            ledger.offer(owner, currentScope, evaluation?.provider,
                if (usedDefault) AutomaticEndIntentSource.DEFAULT_POLICY else AutomaticEndIntentSource.SELECTED_POLICY,
                it, reason, factsRevision, policyRuntime?.revision() ?: 0, evidence,
                authority = { evaluation == null || policyRuntime?.isCurrent(evaluation) == true })
        }
        // Recycling requires a fresh endorsement at handoff. The original plan still owns its deadline.
        for (plan in ledger.planned(currentScope)) {
            if (plan.proposal.action == AutomaticEndAction.RECYCLE_WORKER &&
                (offered !== plan || decision != plan.proposal)) {
                ledger.block(plan, AutomaticEndIntentBlocker.FACTS_UNAVAILABLE)
                continue
            }
            val submitted = AutomaticEndIntentExecutor.execute(session, policyRuntime, ledger, plan, currentScope, workerReplacement)
            if (!submitted) continue
            when (plan.proposal.action) {
                AutomaticEndAction.CLOSE_ROOM -> roomTransition = PendingRoomTransition.CLOSE
                AutomaticEndAction.RESTART_ROOM -> roomTransition = PendingRoomTransition.RESTART
                AutomaticEndAction.RECYCLE_WORKER -> return true
                AutomaticEndAction.RETURN_TO_LOBBY -> Unit
            }
        }
        return false
    }

    fun consumeRoomTransition(): PendingRoomTransition? = roomTransition.also { roomTransition = null }

    private fun observeEmpty(scope: MessageScope, present: Boolean, now: Long) {
        if (present) clearEmptyEvidence() else {
            if (emptySince == null) emptySince = now
            lastEmptySample?.let { since ->
                val added = policyRuntime?.unprotectedEmptyNanos(scope, since, now) ?: (now - since).coerceAtLeast(0)
                effectiveEmptyNanos = if (Long.MAX_VALUE - effectiveEmptyNanos < added) Long.MAX_VALUE else effectiveEmptyNanos + added
            }
            lastEmptySample = now
        }
        policyRuntime?.acknowledgeProtectionHistory(now)
    }

    private fun clearEmptyEvidence() { emptySince = null; lastEmptySample = null; effectiveEmptyNanos = 0 }

    private fun applies(protection: AutomaticEndProtection, scope: MessageScope, present: Boolean): Boolean {
        // An unknown generation transition may retain a bounded protection obligation, never an old lease.
        if (protection.scope.sessionId != scope.sessionId || protection.scope.instanceId != scope.instanceId) return false
        return when (protection.kind) {
            AutomaticEndProtectionKind.MATCH_DISPOSAL -> true
            AutomaticEndProtectionKind.EMPTY_ROOM -> !present
            AutomaticEndProtectionKind.ORDINARY_RECLAIM -> false
        }
    }

    private fun durationFor(reason: SessionEndReason): Duration =
        if (reason == SessionEndReason.EMPTY_ROOM) Duration.ZERO else Duration.ofSeconds(policy.delaySeconds.toLong())

    private fun secondsCeiling(delay: Duration): Int =
        (delay.seconds + if (delay.nano == 0) 0 else 1).coerceIn(0, 3600).toInt()

    private fun matchScope(session: GameSession, report: tserver.game.EngineReport): MessageScope? {
        val room = try { session.messageSnapshot() } catch (_: Exception) { null } ?: return null
        if (room.sessionId != report.sessionId || room.generation != report.generation || room.phase != EnginePhase.IN_MATCH) return null
        return MessageScope(report.sessionId.value, room.instanceId, report.generation.value, RoomPhase.IN_MATCH)
    }

    private fun MatchSnapshot.connections(): List<ConnectionView> = players.asSequence()
        .filter { it.connected && it.generation == generation }
        .map { player -> ConnectionView(player.id.value, null, player.name, player.slot,
            (player.team as? LobbyTeam.Fixed)?.index, player.id == controller, player.remoteHuman, player.ai,
            player.spectator, player.participantId?.value,
            authenticatedAccount = player.authenticatedAccount.toApiAuthenticatedAccount()) }.toList()

    private fun MatchSnapshot.hasOnlineHuman(): Boolean = players.any { it.connected && it.remoteHuman && it.generation == generation }

    private companion object {
        val LOG = java.util.logging.Logger.getLogger(RoomAutoReturn::class.java.name)
    }
}
