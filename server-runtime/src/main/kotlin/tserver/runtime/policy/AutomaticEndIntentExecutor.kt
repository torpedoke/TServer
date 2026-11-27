package tserver.runtime.policy

import tserver.runtime.toApiAuthenticatedAccount

import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.RoomResultSource
import tserver.api.policy.*
import tserver.api.room.ConnectionView
import tserver.game.EnginePhase
import tserver.game.LobbyTeam
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.runtime.GameSession
import tserver.runtime.MatchResultSource
import tserver.runtime.SessionEndRequest
import tserver.runtime.SessionEndState
import tserver.runtime.SessionEndTarget
import tserver.runtime.application.WorkerReplacementRequest
import tserver.runtime.application.WorkerReplacementSubmission

/** The only automatic lifecycle submitter. Sources may propose but never bypass protection here. */
internal object AutomaticEndIntentExecutor {
    fun execute(session: GameSession, runtime: RoomPolicyRuntime?, ledger: AutomaticEndIntentLedger,
                plan: AutomaticEndIntentLedger.Plan, scope: MessageScope,
                workerReplacement: WorkerReplacementRequest? = null): Boolean {
        if (plan.state != AutomaticEndIntentState.PLANNED) return false
        val report = session.report()
        val room = try { session.messageSnapshot() } catch (_: Exception) { null }
        val snapshot = try { session.snapshot() } catch (_: Exception) { null }
        if (snapshot == null || (room == null && plan.source != AutomaticEndIntentSource.LEGACY_AUTOMATION)) {
            ledger.block(plan, AutomaticEndIntentBlocker.FACTS_UNAVAILABLE)
            return false
        }
        val currentScope = if (room == null) scope else MessageScope(report.sessionId.value, room.instanceId, report.generation.value,
            if (report.phase == EnginePhase.IN_MATCH) RoomPhase.IN_MATCH else RoomPhase.LOBBY)
        if (report.phase != EnginePhase.IN_MATCH || snapshot.sessionId != report.sessionId ||
            snapshot.generation != report.generation || (room != null && (room.sessionId != report.sessionId ||
            room.generation != report.generation || room.phase != report.phase)) || currentScope != scope) {
            ledger.observeScope(currentScope)
            return false
        }
        val evidence = session.automaticEndEvidence(snapshot)
        if (!ledger.validate(plan, currentScope, evidence, runtime?.revision() ?: 0)) return false
        val history = session.lifecycleHistory()
        // Match the lifecycle release barrier: a newer no-effect failure cannot hide an older UNKNOWN.
        val releasedThroughId = history.lastOrNull {
            it.request.target == SessionEndTarget.CLOSE && it.state == SessionEndState.COMPLETED
        }?.id ?: 0L
        if (history.any { it.id > releasedThroughId && (it.state == SessionEndState.PENDING || it.uncertain) }) {
            ledger.block(plan, AutomaticEndIntentBlocker.EXISTING_OPERATION)
            return false
        }
        val present = snapshot.players.any { it.connected && it.remoteHuman && it.generation == snapshot.generation }
        if (runtime?.protectionSnapshot().orEmpty().any { protection ->
                protection.scope.sessionId == scope.sessionId && protection.scope.instanceId == scope.instanceId &&
                    when (protection.kind) {
                        AutomaticEndProtectionKind.MATCH_DISPOSAL -> true
                        AutomaticEndProtectionKind.EMPTY_ROOM -> !present
                        AutomaticEndProtectionKind.ORDINARY_RECLAIM -> false
                    }
            }) {
            ledger.block(plan, AutomaticEndIntentBlocker.PROTECTION)
            return false
        }
        val remaining = ledger.remaining(plan)
        if (plan.proposal.action == AutomaticEndAction.RECYCLE_WORKER) {
            if (workerReplacement == null) {
                ledger.workerReplacementUnavailable(plan)
                return false
            }
            if (!remaining.isZero) return false
            val operationId = "worker-${plan.id}"
            return when (workerReplacement.request(scope, operationId)) {
                WorkerReplacementSubmission.ACCEPTED -> {
                    ledger.workerReplacementSubmitted(plan, operationId)
                    true
                }
                WorkerReplacementSubmission.BUSY -> {
                    ledger.block(plan, AutomaticEndIntentBlocker.WORKER_BUSY)
                    false
                }
                WorkerReplacementSubmission.UNAVAILABLE -> {
                    ledger.workerReplacementUnavailable(plan, supported = true)
                    false
                }
                WorkerReplacementSubmission.UNKNOWN -> {
                    ledger.workerReplacementSubmitted(plan, operationId, uncertain = true)
                    true
                }
            }
        }
        val seconds = (remaining.seconds + if (remaining.nano == 0) 0 else 1).coerceIn(0, 3600).toInt()
        val target = when (plan.proposal.action) {
            AutomaticEndAction.RETURN_TO_LOBBY -> SessionEndTarget.RETURN_TO_LOBBY
            AutomaticEndAction.CLOSE_ROOM, AutomaticEndAction.RESTART_ROOM -> SessionEndTarget.CLOSE
            AutomaticEndAction.RECYCLE_WORKER -> error("Worker replacement is handled by the launcher")
        }
        val result = session.requestEnd(SessionEndRequest(report.sessionId, report.generation, target, plan.reason, seconds))
        val outcome = session.lifecycleLastRequestOutcome()?.takeIf { it.result == result }
        val operation = outcome?.operationId?.let(session::lifecycleStatus)
        ledger.attempted(plan, operation, result, outcome)
        return operation != null && (result == OperationResult.Accepted || operation.uncertain)
    }
}

internal fun MatchSnapshot.automaticEndConnections(): List<ConnectionView> = players.asSequence()
    .filter { it.connected && it.generation == generation }
    .map { ConnectionView(it.id.value, null, it.name, it.slot, (it.team as? LobbyTeam.Fixed)?.index,
        it.id == controller, it.remoteHuman, it.ai, it.spectator, it.participantId?.value,
        authenticatedAccount = it.authenticatedAccount.toApiAuthenticatedAccount()) }.toList()

internal fun GameSession.automaticEndEvidence(snapshot: MatchSnapshot): AutomaticEndEvidence {
    val result = matchResult()?.let { RecordedMatchResult(
        if (it.source == MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT) RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT
            else RoomResultSource.INFERRED_STANDARD_ELIMINATION,
        it.winners.map { winner -> winner.id.value }, it.losers.map { loser -> loser.id.value }) }
    return AutomaticEndEvidence(report().matchTimeOrigin?.matchId, snapshot.automaticEndConnections(), result)
}
