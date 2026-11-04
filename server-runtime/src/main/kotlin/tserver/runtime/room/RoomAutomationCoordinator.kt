package tserver.runtime.room

import tserver.api.*
import tserver.game.*
import tserver.runtime.GameSession
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.ArrayDeque
import java.util.Collections
import java.util.UUID
import java.util.logging.Logger

/** One session owner: every observer reads first, then bounded lobby plans, then lifecycle requests. */
internal class RoomAutomationCoordinator(
    private val session: GameSession,
    selection: RoomWriteSelection = RoomWriteSelection(),
    private val maxRequests: Int = 256,
    private val perLeaseRequests: Int = 128,
    private val maxReceipts: Int = 256,
    private val executionBudgetNanos: Long = 100_000_000L,
    private val nanoTime: () -> Long = System::nanoTime,
    private val maxOperations: Int = 1024,
    private val maxKeys: Int = 1024,
) {
    private val thread = Thread.currentThread()
    private val logger = Logger.getLogger(javaClass.name)
    private var writers = selection
    private var phase = Phase.IDLE
    private var boundary = 0L
    private var sequence = 0L
    private var base: MatchSnapshot? = null
    private var expected: MatchSnapshot? = null
    private var boundaryCatalog: LobbyCatalog? = null
    private var boundarySupport: Set<LobbyOperationKind> = emptySet()
    private var boundaryFactsAvailable = true
    private var boundarySupportAvailable = true
    private var boundaryObservationFacts: ObservationFacts? = null
    private val requests = mutableListOf<Request>()
    private val blocked = mutableSetOf<Lease>()
    private var lobbyFailure = false
    private var uncertainScope: MessageScope? = null
    private val leases = mutableSetOf<Lease>()
    private val operations = LinkedHashMap<LobbyOperationId, PlanRecord>()
    private val operationEpoch = UUID.randomUUID().toString()
    private var operationSequence = 0L
    private var factsRevision = 0L
    private var revisionScope: MessageScope? = null
    private var revisionFacts: MatchSnapshot? = null
    private var revisionCatalog: LobbyCatalog? = null
    private var revisionSupport: Set<LobbyOperationKind> = emptySet()
    private val lastCodes = ArrayDeque<String>()
    private var droppedReceipts = 0L
    private var rejectedAdmissions = 0L
    private var rejectedExecutions = 0L
    private enum class Phase { IDLE, OBSERVE, LOBBY, LIFECYCLE }
    val collecting: Boolean get() = phase == Phase.OBSERVE
    val idle: Boolean get() = phase == Phase.IDLE
    internal val observationBoundary: Long get() = boundary

    init {
        require(maxRequests > 0 && perLeaseRequests > 0 && maxReceipts > 0 && executionBudgetNanos > 0)
        require(maxOperations > 0 && maxKeys > 0)
    }

    fun startBlock(report: EngineReport): String? = when {
        collecting -> "OBSERVATION_READ_ONLY"
        !idle && lobbyFailure -> "LOBBY_WRITES_NOT_CONFIRMED"
        uncertainScope?.let { it.phase == RoomPhase.LOBBY && it.sessionId == report.sessionId.value &&
            it.generation == report.generation.value } == true -> "SCOPE_EXECUTION_UNCERTAIN"
        requests.any { !it.done && it.plan != null && it.scope.sessionId == report.sessionId.value &&
            it.scope.generation == report.generation.value } -> "LOBBY_PLAN_PENDING"
        else -> null
    }

    /** Shared quarantine for host-command and plugin writes. No new ID may escape an uncertain scope. */
    internal fun lobbyWriteBlock(report: EngineReport): String? = uncertainScope?.takeIf {
        it.phase == RoomPhase.LOBBY && it.sessionId == report.sessionId.value && it.generation == report.generation.value
    }?.let { "SCOPE_EXECUTION_UNCERTAIN" }

    /** Called only by trusted owner-thread input handlers after crossing the write boundary. */
    internal fun recordExternalLobbyUncertainty(scope: MessageScope, code: String) {
        checkThread()
        require(scope.phase == RoomPhase.LOBBY)
        val liveReport = try { session.report() } catch (error: Throwable) { rethrowFatalPluginError(error); null }
        // A failed readback can include an unreadable report; recording uncertainty must not depend on it.
        // Old-scope late evidence cannot replace a known current scope's quarantine.
        if (liveReport == null || lobbyWriteBlock(liveReport) == null || uncertainScope == scope) uncertainScope = scope
        noteCode(code)
        if (liveReport != null && (scope.sessionId != liveReport.sessionId.value || scope.generation != liveReport.generation.value)) return
        blocked.addAll(leases)
        lobbyFailure = true
        leases.forEach { it.resultsChanged() }
        requests.filter { !it.done && !it.started && it.scope.sessionId == scope.sessionId &&
            it.scope.generation == scope.generation }.forEach { finish(it, AutomationExecutionState.REJECTED, "SCOPE_EXECUTION_UNCERTAIN") }
    }

    fun configure(selection: RoomWriteSelection) {
        checkThread()
        check(phase == Phase.IDLE && leases.isEmpty() && boundary == 0L) { "Lobby writers must be selected before plugin activation" }
        writers = selection
    }

    inner class Lease(val owner: String, private val active: () -> Boolean) {
        private var revoked = false
        private val results = ArrayDeque<AutomationExecutionResult>()
        private var dropped: Long? = null
        private var lastRefusal: String? = null
        private var lastOutcome: Pair<String, Long>? = null
        internal val keys = LinkedHashMap<ScopedKey, LobbyOperationId>()
        var lastStart: AutomationExecutionResult? = null
            private set
        // Delivery tracks mutations, not whether a plugin happens to drain or query its results.
        var resultRevision: Long = 0
            private set
        fun resultsChanged() { checkThread(); resultRevision++ }
        fun live(): Boolean = !revoked && try { active() } catch (error: Throwable) {
            rethrowFatalPluginError(error); false
        }
        fun revoke() {
            checkThread(); revoked = true; leases.remove(this); discard(this, "OWNER_CLOSED")
            keys.clear()
        }
        fun drain(): AutomationExecutionBatch {
            checkThread()
            val batch = AutomationExecutionBatch(results.sortedBy { it.sequence }, dropped)
            results.clear(); dropped = null
            return batch
        }
        fun record(value: AutomationExecutionResult) {
            if (value.kind == AutomationOperationKind.START) lastStart = value
            while (results.size >= maxReceipts) {
                val removed = results.removeFirst().sequence
                dropped = maxOf(dropped ?: removed, removed)
                droppedReceipts++
            }
            results.addLast(value)
            resultsChanged() // Also covers any bounded-receipt loss reported by this record.
        }
        fun shouldLog(code: String): Boolean {
            val now = nanoTime()
            val previous = lastOutcome
            if (previous?.first == code && now - previous.second < 30_000_000_000L) return false
            lastOutcome = code to now
            return true
        }
        fun refused(code: String) {
            rejectedAdmissions++; noteCode(code)
            if (lastRefusal != code) logger.warning("Plugin automation rejected: owner=$owner code=$code")
            lastRefusal = code
        }
    }

    fun lease(owner: String, active: () -> Boolean): Lease {
        checkThread()
        return Lease(owner, active).also { leases += it }
    }

    fun begin(snapshot: MatchSnapshot) {
        checkThread(); check(phase == Phase.IDLE) { "Automation boundary cannot reenter" }
        phase = Phase.OBSERVE; boundary++
        base = freeze(snapshot); expected = base
        // Only admitted, unstarted plan items may outlive a boundary; their FIFO order and capacity cost survive.
        requests.removeAll { it.done || it.plan == null }
        blocked.clear(); lobbyFailure = false
        if (uncertainScope?.let { it.sessionId != snapshot.sessionId.value || it.generation != snapshot.generation.value } == true)
            uncertainScope = null
        boundaryObservationFacts = null
        boundarySupportAvailable = true
        boundaryFactsAvailable = snapshot.players.size <= LobbyState.MAX_MEMBERS
        boundaryCatalog = try { freezeCatalog(session.cachedLobbyCatalog()) } catch (error: Throwable) {
            rethrowFatalPluginError(error); boundaryFactsAvailable = false; null
        }
        boundarySupport = try { session.lobbyOperationSupport().toSet() } catch (error: Throwable) {
            rethrowFatalPluginError(error); boundarySupportAvailable = false; emptySet()
        }
        reconcileContinuations(requireNotNull(base))
        requests.removeAll { it.done }
    }

    /** Pure projection of the input cut already frozen by begin; never samples the engine or scans a directory. */
    fun observationFacts(): ObservationFacts {
        checkThread(); check(collecting)
        return boundaryObservationFacts ?: requireNotNull(base).let { raw ->
            ObservationFacts(raw.controller, members(raw), raw.lobbySettings, raw.teamsLocked, raw.lobbyRules,
                boundaryCatalog, boundarySupport, boundaryFactsAvailable, boundarySupportAvailable, raw.startAttempt)
        }.also { boundaryObservationFacts = it }
    }

    internal data class ObservationFacts(
        val controller: PlayerId?,
        val members: List<LobbyMemberPrecondition>,
        val settings: LobbySettings?,
        val teamsLocked: Boolean?,
        val rules: LobbyRulesObservation?,
        val catalog: LobbyCatalog?,
        val support: Set<LobbyOperationKind>,
        val factsAvailable: Boolean,
        val supportAvailable: Boolean,
        val startAttempt: MatchStartAttempt?,
    )

    /** One scope sample for the retained FIFO, then bounded pure revalidation per plan. No effects are replayed. */
    private fun reconcileContinuations(raw: MatchSnapshot) {
        val retained = requests.filter { !it.done && it.plan != null }.distinctBy { it.plan }
        if (retained.isEmpty()) return
        val scope = currentLobbyScope(raw)
        for (first in retained) {
            val record = requireNotNull(first.plan)
            val pending = requests.filter { it.plan === record && !it.done }
            val failure = try {
                when {
                    scope == null -> "FACTS_UNAVAILABLE"
                    record.scope != scope -> "SCOPE_CHANGED"
                    lifecycleBlocksPlan() -> "LIFECYCLE_INTERRUPTED"
                    scopeUncertain(record.scope) -> "SCOPE_EXECUTION_UNCERTAIN"
                    !contextLive(record.lease, first.current) -> "CONTEXT_REVOKED"
                    !sameFacts(record.expected, raw) -> "PLAN_PRECONDITION_CHANGED"
                    else -> preflight(record.lease, raw, pending.map { record.plan.changes[it.index] }, record.baseline)?.reason?.name
                }
            } catch (error: Throwable) { rethrowFatalPluginError(error); "FACTS_UNAVAILABLE" }
            if (failure != null) {
                // A dead/old-scope plan has no authority over the new scope and must not poison its admission.
                if (record.scope == scope && record.lease.live()) lobbyFailure = true
                // Validation here inspects the whole FIFO. A stale later plan must not block an earlier valid
                // continuation from the same owner; only that rejected plan's remaining items are terminated.
                pending.forEach { finish(it, AutomationExecutionState.REJECTED, failure) }
            }
        }
    }

    fun originalFactsCurrent(): Boolean = collecting && try {
        base?.let { sameFacts(it, session.snapshot()) } == true
    } catch (error: Throwable) { rethrowFatalPluginError(error); false }

    fun snapshot(lease: Lease, scope: MessageScope): LobbyStateResult {
        checkThread()
        if (!lease.live()) return LobbyStateResult.Rejected(LobbyPlanCode.OWNER_CLOSED)
        if (!collecting || !originalFactsCurrent()) return LobbyStateResult.Rejected(LobbyPlanCode.STALE)
        if (scope.phase != RoomPhase.LOBBY) return LobbyStateResult.Rejected(LobbyPlanCode.WRONG_PHASE)
        val raw = base ?: return LobbyStateResult.Rejected(LobbyPlanCode.STALE)
        val currentScope = currentLobbyScope(raw) ?: return LobbyStateResult.Rejected(LobbyPlanCode.FACTS_UNAVAILABLE)
        if (scope != currentScope) return LobbyStateResult.Rejected(LobbyPlanCode.STALE)
        if (!boundaryFactsAvailable) return LobbyStateResult.Rejected(LobbyPlanCode.FACTS_UNAVAILABLE)
        return try {
            val changed = revisionScope != scope || revisionFacts?.let { !sameFacts(it, raw) } != false ||
                revisionCatalog != boundaryCatalog || revisionSupport != boundarySupport || revisionFacts?.lobbySettings != raw.lobbySettings
            val revision = if (changed) factsRevision + 1 else factsRevision
            val state = LobbyFactsProjector.project(scope, raw, boundaryCatalog, boundarySupport, revision)
            if (changed) {
                factsRevision = revision; revisionScope = scope; revisionFacts = raw
                revisionCatalog = boundaryCatalog; revisionSupport = boundarySupport
                // Retire only older session/generation keys. An instance-only change cannot evict a same-generation idempotency key.
                leases.forEach { item -> item.keys.keys.removeAll { it.scope.sessionId != scope.sessionId || it.scope.generation != scope.generation } }
            }
            LobbyStateResult.Available(state)
        } catch (error: Throwable) {
            rethrowFatalPluginError(error); LobbyStateResult.Rejected(LobbyPlanCode.FACTS_UNAVAILABLE)
        }
    }

    fun submitPlan(lease: Lease, scope: MessageScope, key: String, plan: LobbyPlan, current: () -> Boolean): LobbyPlanSubmission {
        checkThread()
        fun refuse(reason: LobbyPlanCode, index: Int? = null): LobbyPlanSubmission.Rejected {
            lease.refused(reason.name); return LobbyPlanSubmission.Rejected(reason, index)
        }
        if (!collecting || !contextLive(lease, current)) return refuse(LobbyPlanCode.STALE)
        if (scope.phase != RoomPhase.LOBBY) return refuse(LobbyPlanCode.WRONG_PHASE)
        val currentScope = currentLobbyScope(base) ?: return refuse(LobbyPlanCode.FACTS_UNAVAILABLE)
        if (scope != currentScope) return refuse(LobbyPlanCode.STALE)
        if (key.length !in 1..128 || key.any { it.code !in 0x21..0x7e }) return refuse(LobbyPlanCode.INVALID_ARGUMENT)
        val scopedKey = ScopedKey(scope, key)
        lease.keys[scopedKey]?.let { id ->
            val retained = operations[id] ?: return refuse(LobbyPlanCode.KEY_CAPACITY)
            return if (retained.plan == plan) LobbyPlanSubmission.Accepted(id, duplicate = true)
                else refuse(LobbyPlanCode.CONFLICT)
        }
        if (scopeUncertain(scope)) return refuse(LobbyPlanCode.SCOPE_UNCERTAIN)
        if (lifecycleBlocksPlan()) return refuse(LobbyPlanCode.WRONG_PHASE)
        if (lease in blocked) return refuse(LobbyPlanCode.CONFLICT)
        val public = when (val state = snapshot(lease, scope)) {
            is LobbyStateResult.Rejected -> return refuse(state.reason)
            is LobbyStateResult.Available -> state.state
        }
        if (public.revision != plan.expectedRevision) return refuse(LobbyPlanCode.STALE)
        if (plan.changes.size !in 1..LobbyPlan.MAX_CHANGES) return refuse(LobbyPlanCode.INVALID_ARGUMENT)
        val raw = requireNotNull(base)
        preflight(lease, raw, plan.changes)?.let { return refuse(it.reason, it.index) }
        if (!queueHasRoom(lease, plan.changes.size)) return refuse(LobbyPlanCode.QUEUE_FULL)
        if (leases.sumOf { it.keys.size } >= maxKeys) return refuse(LobbyPlanCode.KEY_CAPACITY)
        if (operations.size >= maxOperations) {
            val removable = operations.values.firstOrNull { it.terminal() && (it.scope.sessionId != scope.sessionId || it.scope.generation != scope.generation || !it.lease.live()) }
            if (removable == null) return refuse(LobbyPlanCode.HISTORY_FULL)
            operations.remove(removable.id)
            removable.lease.resultsChanged()
        }
        val id = LobbyOperationId(operationEpoch + ":" + (++operationSequence))
        val record = PlanRecord(id, lease, scope, plan, raw)
        operations[id] = record; lease.keys[scopedKey] = id
        lease.resultsChanged()
        plan.changes.forEachIndexed { index, _ ->
            requests += Request(++sequence, lease, scope, AutomationOperationKind.UPDATE_SETTINGS, null, null,
                current, record, index)
        }
        noteCode("PLAN_ACCEPTED")
        return LobbyPlanSubmission.Accepted(id)
    }

    fun operation(lease: Lease, id: LobbyOperationId): LobbyPlanLookup {
        checkThread()
        if (!lease.live()) return LobbyPlanLookup.Rejected(LobbyPlanCode.OWNER_CLOSED)
        if (id.value.length !in 1..128) return LobbyPlanLookup.Rejected(LobbyPlanCode.INVALID_ARGUMENT)
        val record = operations[id]?.takeIf { it.lease === lease }
            ?: return LobbyPlanLookup.Rejected(LobbyPlanCode.NOT_FOUND)
        return LobbyPlanLookup.Available(record.snapshot())
    }

    fun cancel(lease: Lease, id: LobbyOperationId): LobbyCancelResult {
        checkThread()
        if (!lease.live()) return LobbyCancelResult.Rejected(LobbyPlanCode.OWNER_CLOSED)
        if (id.value.length !in 1..128) return LobbyCancelResult.Rejected(LobbyPlanCode.INVALID_ARGUMENT)
        val record = operations[id]?.takeIf { it.lease === lease }
            ?: return LobbyCancelResult.Rejected(LobbyPlanCode.NOT_FOUND)
        if (record.steps.all { it.status == LobbyChangeStatus.CANCELLED }) return LobbyCancelResult.Cancelled(record.snapshot())
        if (record.terminal()) return LobbyCancelResult.Rejected(LobbyPlanCode.ALREADY_COMPLETE)
        val pending = requests.filter { it.plan === record && !it.done && !it.started }
        if (pending.isEmpty()) return LobbyCancelResult.Rejected(LobbyPlanCode.CONFLICT)
        pending.forEach {
            it.done = true; record.update(it.index, Step(LobbyChangeStatus.CANCELLED, "PLAN_CANCELLED"))
        }
        noteCode("PLAN_CANCELLED")
        return LobbyCancelResult.Cancelled(record.snapshot())
    }

    /** Legacy API9/10 requests share the same queue, owner checks, final guard and confirmation barrier. */
    fun submitLobby(lease: Lease, scope: MessageScope, action: LobbyAction, current: () -> Boolean): LobbyAutomationResult {
        checkThread()
        if (!collecting || !lease.live() || lease in blocked) return LobbyAutomationResult.STALE
        if (scopeUncertain(scope)) { lease.refused("SCOPE_EXECUTION_UNCERTAIN"); return LobbyAutomationResult.CONFLICT }
        if (!owns(lease, action)) { lease.refused("WRITE_DOMAIN_NOT_OWNER"); return LobbyAutomationResult.NOT_ALLOWED }
        if (!session.validLobbyArguments(action)) return LobbyAutomationResult.INVALID_ARGUMENT
        val raw = base ?: return LobbyAutomationResult.STALE
        val target = when (action) {
            is LobbyAction.SetTeam -> action.player
            is LobbyAction.MovePlayer -> action.player
            else -> null
        }
        val member = target?.let { id -> raw.players.singleOrNull { it.id == id } }
        val destination = (action as? LobbyAction.MovePlayer)?.position as? LobbyPosition.Slot
        if (destination != null && raw.players.any { it.id != target && it.slot == destination.index }) return LobbyAutomationResult.CONFLICT
        if (action is LobbyAction.SetTeam && (member?.spectator == true || raw.lobbyRules?.fixedTeams == true))
            return LobbyAutomationResult.CONFLICT
        if (action is LobbyAction.MovePlayer && !compatibleFixedTeam(raw, action)) return LobbyAutomationResult.CONFLICT
        if (action is LobbyAction.UpdateSettings) {
            if (action.patch.unitCap?.let { it !in 1..1_000_000 } == true) return LobbyAutomationResult.INVALID_ARGUMENT
            if (ordinary(action.patch) && raw.lobbySettings == null || missingNewRuleFacts(raw, action.patch))
                return LobbyAutomationResult.UNAVAILABLE
        }
        val guarded = when (action) {
            is LobbyAction.SetTeam -> action.copy(expectedSlot = action.expectedSlot ?: member?.slot,
                expectedJoinSequence = action.expectedJoinSequence ?: member?.joinSequence)
            is LobbyAction.MovePlayer -> action.copy(expectedSlot = action.expectedSlot ?: member?.slot,
                expectedJoinSequence = action.expectedJoinSequence ?: member?.joinSequence, allowSwap = false)
            else -> action
        }
        if (!enqueue(lease, scope, kind(guarded), guarded, null, current)) return LobbyAutomationResult.CONFLICT
        return LobbyAutomationResult.ACCEPTED
    }

    fun submitStart(lease: Lease, scope: MessageScope, current: () -> Boolean): RoomStartResult =
        if (enqueue(lease, scope, AutomationOperationKind.START, null, null, current)) RoomStartResult.ACCEPTED else RoomStartResult.FAILED

    fun submitReturn(lease: Lease, scope: MessageScope, delay: Int, current: () -> Boolean): RoomReturnResult {
        if (delay !in 0..3600) return RoomReturnResult.INVALID_ARGUMENT
        val existing = requests.firstOrNull { !it.done && it.lease === lease && it.kind == AutomationOperationKind.RETURN_TO_LOBBY && it.scope == scope }
        if (existing != null) return if (existing.delay == delay) RoomReturnResult.ACCEPTED else RoomReturnResult.WRONG_PHASE
        return if (enqueue(lease, scope, AutomationOperationKind.RETURN_TO_LOBBY, null, delay, current)) RoomReturnResult.ACCEPTED
            else RoomReturnResult.FAILED
    }

    private fun enqueue(lease: Lease, scope: MessageScope, kind: AutomationOperationKind, action: LobbyAction?, delay: Int?, current: () -> Boolean): Boolean {
        checkThread()
        if (!collecting || !contextLive(lease, current) || lease in blocked) return false
        if (scopeUncertain(scope)) { lease.refused("SCOPE_EXECUTION_UNCERTAIN"); return false }
        if (!queueHasRoom(lease, 1)) { lease.refused("BOUNDARY_QUEUE_FULL"); return false }
        requests += Request(++sequence, lease, scope, kind, action, delay, current)
        return true
    }

    private fun queueHasRoom(lease: Lease, count: Int): Boolean = requests.size + count <= maxRequests &&
        requests.count { it.lease === lease } + count <= perLeaseRequests

    fun discard(lease: Lease, code: String = "CALLBACK_FAILED") {
        checkThread()
        requests.filter { it.lease === lease && !it.done && !it.started }.forEach {
            if (it.isLobby) lobbyFailure = true
            finish(it, AutomationExecutionState.REJECTED, code)
        }
        blocked += lease
    }

    fun executeLobby() {
        checkThread(); check(phase == Phase.OBSERVE); phase = Phase.LOBBY
        val startedAt = nanoTime()
        var attempted = false
        var pausedFifo = false
        for (request in requests.filter { it.isLobby }) {
            if (request.done) continue
            if (!priorRequestsPermit(request)) continue
            val budgetSpent = nanoTime() - startedAt >= executionBudgetNanos
            if (pausedFifo || budgetSpent && (attempted || request.plan == null)) {
                if (request.plan != null) {
                    pausedFifo = true
                    request.plan.update(request.index, Step(LobbyChangeStatus.PENDING, "EXECUTION_BUDGET_PAUSED"))
                } else {
                    // Legacy API10 remains single-boundary. Do not poison an earlier paused plan from this lease.
                    lobbyFailure = true
                    finish(request, AutomationExecutionState.REJECTED, "EXECUTION_BUDGET_EXCEEDED")
                }
                continue
            }
            if (!canExecute(request)) continue
            if (!fresh()) { reject(request, "STALE_FACTS"); continue }
            val before = requireNotNull(expected)
            if (request.plan?.let { !sameFacts(it.expected, before) } == true) {
                reject(request, "PLAN_PRECONDITION_CHANGED"); continue
            }
            val change = request.plan?.plan?.changes?.get(request.index)
            if (change != null) {
                val failure = validateChange(before, requireNotNull(request.plan).baseline, change)
                if (failure != null) { reject(request, failure.name); continue }
            }
            val execution = if (change == null) Execution(requireNotNull(request.action), null) else
                resolve(change, before, request.scope)
            if (execution == null || !preconditionsHold(before, execution)) { reject(request, "REQUEST_PRECONDITION_CHANGED"); continue }
            attempted = true
            request.started = true
            request.plan?.update(request.index, Step(LobbyChangeStatus.RUNNING, "EXECUTING"))
            val result = try {
                val guard = LobbyFactsProjector.precondition(request.scope, before)
                val authorized = { executionContextCurrent(request) }
                if (execution.kick != null) session.kickPluginPlayer(request.lease.owner, execution.kick, guard, authorized)
                else session.applyPluginLobbyAction(request.lease.owner,
                    LobbyRequest(RoomActor.Server, before.generation, requireNotNull(execution.action)), guard, authorized)
            } catch (error: Throwable) {
                unknown(request, "EXECUTION_EXCEPTION"); rethrowFatalPluginError(error); continue
            }
            if (result is OperationResult.Rejected) {
                val code = result.detail?.code?.name ?: result.reason.name
                if (definitelyUnsubmitted(result)) reject(request, code) else unknown(request, code)
                continue
            }
            val observed = try { freeze(session.snapshot()) } catch (error: Throwable) {
                unknown(request, "CONFIRMATION_UNAVAILABLE"); rethrowFatalPluginError(error); continue
            }
            val sameScope = executionContextCurrent(request)
            if (sameScope && confirmed(before, observed, execution)) {
                expected = observed
                request.plan?.expected = observed
                finish(request, AutomationExecutionState.CONFIRMED, "LOBBY_EFFECT_OBSERVED", affected(before, observed, execution))
            } else unknown(request, "LOBBY_EFFECT_UNCONFIRMED")
        }
    }

    fun executeLifecycle() {
        checkThread(); check(phase == Phase.LOBBY); phase = Phase.LIFECYCLE
        val pending = requests.filter { !it.isLobby && !it.done }
        val live = pending.filter { canExecute(it) }
        if (requests.any { !it.done && it.plan != null }) {
            live.forEach { reject(it, "LOBBY_PLAN_PENDING") }
            end()
            return
        }
        // Ambiguous lifecycle owners do not win by registration or callback order.
        if (live.size > 1 && live.any { it.kind != AutomationOperationKind.START }) {
            live.forEach { reject(it, "LIFECYCLE_REQUEST_CONFLICT") }
        } else if (live.isNotEmpty()) {
            // Native processing legitimately elects/refreshes the controller between lobby writes and lifecycle.
            // A server start does not borrow that player's authority. Other roster/rule facts must still match.
            val lifecycleBefore = if (lobbyFailure) null else lifecycleSample()
            if (lifecycleBefore == null) live.forEach { reject(it, if (lobbyFailure) "LOBBY_WRITES_NOT_CONFIRMED" else "STALE_FACTS") }
            else {
                val first = live.first()
                val result = try {
                    if (first.kind == AutomationOperationKind.START) session.startMatch {
                        live.any { it.lease.live() && it.current() } && lifecycleCurrent(lifecycleBefore)
                    }
                    else session.requestAutomaticReturn(first.lease.owner, first.scope, requireNotNull(first.delay)) { first.lease.live() && first.current() }
                } catch (error: Throwable) {
                    live.forEach { unknown(it, "EXECUTION_EXCEPTION") }; rethrowFatalPluginError(error); null
                }
                if (result == OperationResult.Accepted) live.forEach { finish(it, AutomationExecutionState.SUBMITTED,
                    if (it.kind == AutomationOperationKind.START) "START_SUBMITTED" else "LIFECYCLE_PLAN_ACCEPTED") }
                else if (result is OperationResult.Rejected) live.forEach {
                    if (definitelyUnsubmitted(result)) reject(it, result.detail?.code?.name ?: result.reason.name)
                    else unknown(it, result.detail?.code?.name ?: result.reason.name)
                }
            }
        }
        end()
    }

    fun abort(code: String = "BOUNDARY_ABORTED") {
        checkThread()
        requests.filter { !it.done }.forEach {
            if (it.started) unknown(it, code) else finish(it, AutomationExecutionState.REJECTED, code)
        }
        end()
    }

    private fun end() {
        requests.removeAll { it.done || it.plan == null }
        base = null; expected = null; boundaryCatalog = null; boundarySupport = emptySet()
        boundaryObservationFacts = null
        blocked.clear(); phase = Phase.IDLE
    }

    private fun priorRequestsPermit(request: Request): Boolean {
        if (request.done) return false
        if (scopeUncertain(request.scope)) { reject(request, "SCOPE_EXECUTION_UNCERTAIN"); return false }
        if (request.lease in blocked || request.plan?.steps?.take(request.index)?.any { it.status in setOf(LobbyChangeStatus.REJECTED, LobbyChangeStatus.UNKNOWN, LobbyChangeStatus.CANCELLED) } == true) {
            reject(request, "PRIOR_REQUEST_FAILED"); return false
        }
        return true
    }

    private fun canExecute(request: Request): Boolean {
        if (!priorRequestsPermit(request)) return false
        if (request.plan?.steps?.take(request.index)?.any { it.status != LobbyChangeStatus.CONFIRMED } == true) return false
        if (request.plan != null && lifecycleBlocksPlan()) { reject(request, "LIFECYCLE_INTERRUPTED"); return false }
        if (!executionContextCurrent(request)) { reject(request, "CONTEXT_REVOKED"); return false }
        if (request.plan != null && !boundarySupport.containsAll(requiredSupport(request.plan.plan.changes[request.index]))) {
            reject(request, "UNSUPPORTED"); return false
        }
        return true
    }

    /** Read-only bounded lifecycle evidence; do not send a new plan item into a known close/return barrier. */
    private fun lifecycleBlocksPlan(): Boolean {
        val history = session.lifecycleHistory()
        val releasedThrough = history.lastOrNull { it.request.target == tserver.runtime.SessionEndTarget.CLOSE &&
            it.state == tserver.runtime.SessionEndState.COMPLETED }?.id ?: 0L
        return history.any { it.id > releasedThrough && (it.state == tserver.runtime.SessionEndState.PENDING || it.uncertain) }
    }

    private fun executionContextCurrent(request: Request): Boolean = contextLive(request.lease, request.current) &&
        (request.plan == null || currentLobbyScope() == request.scope)

    /** Scope/phase belongs to the coordinator; a retained callback guard only retains lease/subscription identity. */
    private fun currentLobbyScope(raw: MatchSnapshot? = null): MessageScope? = try {
        val report = session.report()
        val message = session.messageSnapshot()
        if (report.phase != EnginePhase.LOBBY || message == null || message.phase != EnginePhase.LOBBY ||
            message.sessionId != report.sessionId || message.generation != report.generation ||
            raw != null && (raw.sessionId != report.sessionId || raw.generation != report.generation)) null
        else MessageScope(report.sessionId.value, message.instanceId, report.generation.value, RoomPhase.LOBBY)
    } catch (error: Throwable) { rethrowFatalPluginError(error); null }

    private fun contextLive(lease: Lease, current: () -> Boolean): Boolean = try { lease.live() && current() }
        catch (error: Throwable) { rethrowFatalPluginError(error); false }

    private fun scopeUncertain(scope: MessageScope): Boolean = uncertainScope?.let {
        it.sessionId == scope.sessionId && it.generation == scope.generation && it.phase == scope.phase
    } == true

    private fun fresh(): Boolean = try { expected?.let { sameFacts(it, session.snapshot()) } == true }
        catch (error: Throwable) { rethrowFatalPluginError(error); false }

    /** Nullable lobby facts remain valid legacy facts; only write plans require a complete guard. */
    private fun lifecycleSample(): MatchSnapshot? = try {
        val sampled = freeze(session.snapshot())
        sampled.takeIf { expected?.let { before -> sameFacts(before.copy(controller = sampled.controller), sampled) } == true }
    } catch (error: Throwable) { rethrowFatalPluginError(error); null }

    /** Once StartGate begins, even controller changes must be detected, not adopted a second time. */
    private fun lifecycleCurrent(before: MatchSnapshot): Boolean = try { sameFacts(before, session.snapshot()) }
        catch (error: Throwable) { rethrowFatalPluginError(error); false }

    private fun reject(request: Request, code: String) {
        blocked += request.lease
        if (request.isLobby) lobbyFailure = true
        finish(request, AutomationExecutionState.REJECTED, code)
        request.plan?.let { record ->
            requests.filter { it.plan === record && !it.done && !it.started }.forEach {
                finish(it, AutomationExecutionState.REJECTED, "PRIOR_REQUEST_FAILED")
            }
        }
    }

    private fun unknown(request: Request, code: String) {
        uncertainScope = request.scope; blocked.addAll(leases); lobbyFailure = true
        finish(request, AutomationExecutionState.UNKNOWN, code)
        requests.filter { !it.done && !it.started && it.scope.sessionId == request.scope.sessionId &&
            it.scope.generation == request.scope.generation }.forEach {
            finish(it, AutomationExecutionState.REJECTED, "SCOPE_EXECUTION_UNCERTAIN")
        }
    }

    private fun finish(request: Request, state: AutomationExecutionState, code: String, affected: List<LobbyMemberRef> = emptyList()) {
        if (request.done) return
        request.done = true
        val safeCode = noteCode(code)
        if (state == AutomationExecutionState.REJECTED) rejectedExecutions++
        val record = request.plan
        if (record == null) {
            request.lease.record(AutomationExecutionResult(request.sequence, boundary, request.scope, request.kind, state, safeCode))
        } else {
            val status = when (state) {
                AutomationExecutionState.CONFIRMED -> LobbyChangeStatus.CONFIRMED
                AutomationExecutionState.REJECTED -> LobbyChangeStatus.REJECTED
                AutomationExecutionState.UNKNOWN, AutomationExecutionState.SUBMITTED -> LobbyChangeStatus.UNKNOWN
            }
            record.update(request.index, Step(status, safeCode, affected))
        }
        if ((state == AutomationExecutionState.UNKNOWN || state == AutomationExecutionState.REJECTED) && request.lease.shouldLog(safeCode))
            logger.warning("Plugin automation result: owner=${request.lease.owner} boundary=$boundary sequence=${request.sequence} state=$state code=$safeCode")
    }

    private fun noteCode(code: String): String {
        val safe = code.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{0,63}")) } ?: "OPERATION_FAILED"
        while (lastCodes.size >= 16) lastCodes.removeFirst()
        lastCodes.addLast(safe)
        return safe
    }

    fun diagnosticSnapshot(): LobbyAutomationDiagnosticSnapshot {
        checkThread()
        return LobbyAutomationDiagnosticSnapshot(boundary, requests.count { !it.done }, uncertainScope != null,
            Collections.unmodifiableList(lastCodes.toList()), droppedReceipts, rejectedAdmissions,
            operations.size, leases.sumOf { it.keys.size }, rejectedExecutions)
    }

    private fun definitelyUnsubmitted(result: OperationResult.Rejected): Boolean = result.toRoomRequestResult() is RoomRequestResult.Rejected

    private fun owns(lease: Lease, action: LobbyAction): Boolean = when (action) {
        is LobbyAction.SetTeam, is LobbyAction.MovePlayer, is LobbyAction.SwapPlayers -> writers.teams == lease.owner
        is LobbyAction.UpdateSettings -> (action.patch.teamsLocked == null && action.patch.fixedTeams == null || writers.teams == lease.owner) &&
            (!ordinary(action.patch) && action.patch.allowSpectators == null || writers.settings == lease.owner)
        LobbyAction.AddAi, is LobbyAction.RemoveAi -> writers.members == lease.owner
        is LobbyAction.RemovePlayer -> false
    }

    private fun owns(lease: Lease, change: LobbyChange): Boolean = when (change) {
        is LobbyChange.SetTeam, is LobbyChange.Move, is LobbyChange.SwapPlayers -> writers.teams == lease.owner
        is LobbyChange.RemoveAi, LobbyChange.AddAi -> writers.members == lease.owner
        is LobbyChange.KickPlayer -> writers.moderation == lease.owner
        is LobbyChange.SettingsPatch -> owns(lease, LobbyAction.UpdateSettings(LobbyFactsProjector.settingsPatch(change)))
    }

    private fun requiredSupport(change: LobbyChange): Set<LobbyOperationKind> = when (change) {
        is LobbyChange.SetTeam -> setOf(LobbyOperationKind.SET_TEAM)
        is LobbyChange.Move -> setOf(LobbyOperationKind.MOVE_PLAYER)
        LobbyChange.AddAi -> setOf(LobbyOperationKind.ADD_AI)
        is LobbyChange.RemoveAi -> setOf(LobbyOperationKind.REMOVE_AI)
        is LobbyChange.KickPlayer -> setOf(LobbyOperationKind.KICK_PLAYER)
        is LobbyChange.SwapPlayers -> setOf(LobbyOperationKind.SWAP_PLAYERS)
        is LobbyChange.SettingsPatch -> buildSet {
            val patch = LobbyFactsProjector.settingsPatch(change)
            if (ordinary(patch)) add(LobbyOperationKind.UPDATE_SETTINGS)
            if (patch.teamsLocked != null) add(LobbyOperationKind.SET_TEAMS_LOCKED)
            if (patch.fixedTeams != null) add(LobbyOperationKind.SET_FIXED_TEAMS)
            if (patch.allowSpectators != null) add(LobbyOperationKind.SET_ALLOW_SPECTATORS)
        }
    }

    private fun preflight(lease: Lease, initial: MatchSnapshot, changes: List<LobbyChange>,
        referenceBaseline: MatchSnapshot = initial): PreflightFailure? {
        // Validate all writer domains and support before creating either a queue entry or an idempotency key.
        changes.forEachIndexed { index, change ->
            if (!owns(lease, change)) return PreflightFailure(index, LobbyPlanCode.NOT_ALLOWED)
            if (!boundarySupport.containsAll(requiredSupport(change))) return PreflightFailure(index, LobbyPlanCode.UNSUPPORTED)
        }
        val rules = initial.lobbyRules
        val capacity = rules?.capacity
        if (initial.lobbySettings == null || initial.teamsLocked == null || rules?.fixedTeams == null ||
            rules.allowSpectators == null || capacity == null || capacity <= 0)
            return PreflightFailure(0, LobbyPlanCode.FACTS_UNAVAILABLE)
        var simulated = initial
        var additionalAi = 0
        var slotBecameUnknown = false
        changes.forEachIndexed { index, change ->
            // An added AI chooses an engine-owned free slot. Later free-slot moves cannot be proven in advance.
            if (additionalAi > 0 && change is LobbyChange.Move && change.slot != null)
                return PreflightFailure(index, LobbyPlanCode.CONFLICT)
            if (slotBecameUnknown && change is LobbyChange.Move && change.slot != null) return PreflightFailure(index, LobbyPlanCode.CONFLICT)
            validateChange(simulated, referenceBaseline, change, additionalAi)?.let { return PreflightFailure(index, it) }
            if (change is LobbyChange.Move && change.slot == null) slotBecameUnknown = true
            if (change == LobbyChange.AddAi) additionalAi++ else simulated = simulate(simulated, change)
        }
        return null
    }

    private fun references(change: LobbyChange): List<LobbyMemberRef> = when (change) {
        is LobbyChange.SetTeam -> listOf(change.member)
        is LobbyChange.Move -> listOf(change.member)
        is LobbyChange.RemoveAi -> listOf(change.member)
        is LobbyChange.KickPlayer -> listOf(change.member)
        is LobbyChange.SwapPlayers -> listOf(change.first, change.second)
        else -> emptyList()
    }

    private fun member(raw: MatchSnapshot, ref: LobbyMemberRef): PlayerView? = raw.players.singleOrNull {
        it.id.value == ref.id && it.joinSequence == ref.joinSequence && it.generation == raw.generation
    }

    private fun validateChange(raw: MatchSnapshot, initial: MatchSnapshot, change: LobbyChange, additionalAi: Int = 0): LobbyPlanCode? {
        for (ref in references(change)) {
            if (ref.id.length !in 1..256 || ref.joinSequence < 0 || ref.slot < 0) return LobbyPlanCode.INVALID_ARGUMENT
            val original = member(initial, ref) ?: return LobbyPlanCode.STALE
            if (original.slot != ref.slot || member(raw, ref) == null) return LobbyPlanCode.STALE
        }
        val rules = raw.lobbyRules
        return when (change) {
            is LobbyChange.SetTeam -> {
                val target = requireNotNull(member(raw, change.member))
                when {
                    change.team !in 0..99 -> LobbyPlanCode.INVALID_ARGUMENT
                    !target.connected -> LobbyPlanCode.CONFLICT
                    target.spectator == null || rules?.fixedTeams == null -> LobbyPlanCode.FACTS_UNAVAILABLE
                    target.spectator == true || rules?.fixedTeams == true -> LobbyPlanCode.CONFLICT
                    else -> null
                }
            }
            is LobbyChange.Move -> {
                val target = requireNotNull(member(raw, change.member))
                val capacity = rules?.capacity
                val slot = change.slot
                val team = change.team
                when {
                    slot != null && slot < 0 || team != null && team !in 0..99 -> LobbyPlanCode.INVALID_ARGUMENT
                    !target.connected -> LobbyPlanCode.CONFLICT
                    target.spectator == null || rules?.fixedTeams == null -> LobbyPlanCode.FACTS_UNAVAILABLE
                    slot == null && team != null -> LobbyPlanCode.INVALID_ARGUMENT
                    slot == null && rules?.allowSpectators == null -> LobbyPlanCode.FACTS_UNAVAILABLE
                    slot == null && rules?.allowSpectators != true -> LobbyPlanCode.CONFLICT
                    slot != null && capacity == null -> LobbyPlanCode.FACTS_UNAVAILABLE
                    slot != null && slot >= requireNotNull(capacity) -> LobbyPlanCode.INVALID_ARGUMENT
                    slot != null && raw.players.any { it.id != target.id && it.slot == slot } -> LobbyPlanCode.CONFLICT
                    slot != null && rules?.fixedTeams == true && team != null && team != slot % 2 -> LobbyPlanCode.CONFLICT
                    else -> null
                }
            }
            is LobbyChange.SettingsPatch -> validateSettings(raw, LobbyFactsProjector.settingsPatch(change))
            LobbyChange.AddAi -> {
                val capacity = rules?.capacity
                when {
                    capacity == null || raw.players.any { it.spectator == null } -> LobbyPlanCode.FACTS_UNAVAILABLE
                    capacity <= 0 || raw.players.count { it.spectator == false } + additionalAi >= capacity -> LobbyPlanCode.CONFLICT
                    else -> null
                }
            }
            is LobbyChange.RemoveAi -> {
                val target = requireNotNull(member(raw, change.member))
                when {
                    target.ai == null -> LobbyPlanCode.FACTS_UNAVAILABLE
                    target.ai != true || target.remoteHuman -> LobbyPlanCode.CONFLICT
                    else -> null
                }
            }
            is LobbyChange.KickPlayer -> {
                val target = requireNotNull(member(raw, change.member))
                when {
                    !validKickReason(change.reason) -> LobbyPlanCode.INVALID_ARGUMENT
                    target.ai == null -> LobbyPlanCode.FACTS_UNAVAILABLE
                    !target.connected || !target.remoteHuman || target.ai != false -> LobbyPlanCode.CONFLICT
                    target.id == raw.controller -> LobbyPlanCode.UNSUPPORTED // controller reassignment needs a separate authoritative plan.
                    else -> null
                }
            }
            is LobbyChange.SwapPlayers -> {
                val first = requireNotNull(member(raw, change.first)); val second = requireNotNull(member(raw, change.second))
                when {
                    first.id == second.id || first.slot == second.slot -> LobbyPlanCode.INVALID_ARGUMENT
                    !first.connected || !second.connected -> LobbyPlanCode.CONFLICT
                    first.spectator == null || second.spectator == null || rules?.fixedTeams == null -> LobbyPlanCode.FACTS_UNAVAILABLE
                    first.spectator == true || second.spectator == true || rules?.fixedTeams == true -> LobbyPlanCode.CONFLICT
                    first.team == null || second.team == null || rules?.capacity == null -> LobbyPlanCode.FACTS_UNAVAILABLE
                    first.slot !in 0 until requireNotNull(rules?.capacity) || second.slot !in 0 until requireNotNull(rules?.capacity) -> LobbyPlanCode.CONFLICT
                    else -> null
                }
            }
        }
    }

    private fun validateSettings(raw: MatchSnapshot, patch: LobbySettingsPatch): LobbyPlanCode? {
        if (patch.map?.id?.value?.length?.let { it !in 1..1024 } == true ||
            patch.startingUnits?.value?.length?.let { it !in 1..256 } == true ||
            patch.unitCap?.let { it !in 1..1_000_000 } == true) return LobbyPlanCode.INVALID_ARGUMENT
        if (!session.validLobbyArguments(LobbyAction.UpdateSettings(patch))) return LobbyPlanCode.INVALID_ARGUMENT
        if (patch.map != null && patch.copy(map = null) != LobbySettingsPatch()) return LobbyPlanCode.UNSUPPORTED
        if (ordinary(patch) && raw.lobbySettings == null || patch.teamsLocked != null && raw.teamsLocked == null ||
            patch.fixedTeams != null && raw.lobbyRules?.fixedTeams == null ||
            patch.allowSpectators != null && raw.lobbyRules?.allowSpectators == null ||
            missingNewRuleFacts(raw, patch)) return LobbyPlanCode.FACTS_UNAVAILABLE
        val catalog = boundaryCatalog?.takeIf { it.generation == raw.generation }
        patch.map?.let {
            if (it.type == tserver.game.LobbyMapType.SAVED_GAME) return LobbyPlanCode.UNSUPPORTED
            if (catalog == null) return LobbyPlanCode.FACTS_UNAVAILABLE
            if (it.type in catalog.disabledMapTypes || catalog.maps.none { option -> option.selection == it }) return LobbyPlanCode.INVALID_ARGUMENT
        }
        patch.startingUnits?.let {
            if (catalog?.startingUnitsAvailable != true) return LobbyPlanCode.FACTS_UNAVAILABLE
            if (catalog.startingUnits.none { option -> option.id == it }) return LobbyPlanCode.INVALID_ARGUMENT
        }
        return null
    }

    /** Optional rules never invalidate an old snapshot globally, but an unobserved field cannot authorize a write. */
    private fun missingNewRuleFacts(raw: MatchSnapshot, patch: LobbySettingsPatch): Boolean =
        patch.revealedMap != null && raw.lobbyRules?.revealedMap == null ||
            patch.roomLocked != null && raw.lobbyRules?.roomLocked == null ||
            patch.unitCap != null && raw.lobbyRules?.unitCap?.let { it in 1..1_000_000 } != true

    private fun simulate(raw: MatchSnapshot, change: LobbyChange): MatchSnapshot = when (change) {
        is LobbyChange.SetTeam -> raw.copy(players = raw.players.map {
            if (it.id.value == change.member.id) it.copy(team = LobbyTeam.Fixed(change.team)) else it
        })
        is LobbyChange.Move -> raw.copy(players = raw.players.map {
            val slot = change.slot
            if (it.id.value != change.member.id) it else it.copy(slot = slot ?: it.slot,
                spectator = slot == null,
                team = when {
                    slot == null -> null
                    raw.lobbyRules?.fixedTeams == true -> LobbyTeam.Fixed(slot % 2)
                    change.team != null -> LobbyTeam.Fixed(requireNotNull(change.team))
                    it.spectator == true -> LobbyTeam.Fixed(slot % 2)
                    else -> it.team
                })
        })
        is LobbyChange.SettingsPatch -> patched(raw, LobbyFactsProjector.settingsPatch(change))
        is LobbyChange.RemoveAi -> raw.copy(players = raw.players.filterNot { it.id.value == change.member.id })
        is LobbyChange.KickPlayer -> raw.copy(players = raw.players.filterNot { it.id.value == change.member.id })
        is LobbyChange.SwapPlayers -> {
            val first = requireNotNull(member(raw, change.first)); val second = requireNotNull(member(raw, change.second))
            raw.copy(players = raw.players.map {
                when (it.id) { first.id -> it.copy(slot = second.slot); second.id -> it.copy(slot = first.slot); else -> it }
            })
        }
        LobbyChange.AddAi -> raw
    }

    private fun resolve(change: LobbyChange, raw: MatchSnapshot, scope: MessageScope?): Execution? {
        fun ref(value: LobbyMemberRef): LobbyMemberReference? = member(raw, value)?.let {
            LobbyMemberReference(it.id, it.joinSequence, it.slot)
        }
        return when (change) {
            is LobbyChange.SetTeam -> ref(change.member)?.let { Execution(LobbyAction.SetTeam(it.player,
                LobbyTeam.Fixed(change.team), it.slot, it.joinSequence), null) }
            is LobbyChange.Move -> ref(change.member)?.let { Execution(LobbyAction.MovePlayer(it.player,
                change.slot?.let { LobbyPosition.Slot(it) } ?: LobbyPosition.Spectator,
                change.team?.let(LobbyTeam::Fixed), it.slot, allowSwap = false, expectedJoinSequence = it.joinSequence), null) }
            is LobbyChange.SettingsPatch -> Execution(LobbyAction.UpdateSettings(LobbyFactsProjector.settingsPatch(change)), null)
            LobbyChange.AddAi -> Execution(LobbyAction.AddAi, null)
            is LobbyChange.RemoveAi -> ref(change.member)?.let { Execution(LobbyAction.RemoveAi(it), null) }
            is LobbyChange.KickPlayer -> if (scope == null) null else ref(change.member)?.let { Execution(null,
                PlayerKickRequest(RoomActor.Server, raw.sessionId, raw.generation, it.player, change.reason)) }
            is LobbyChange.SwapPlayers -> {
                val first = ref(change.first) ?: return null; val second = ref(change.second) ?: return null
                Execution(LobbyAction.SwapPlayers(first, second), null)
            }
        }
    }

    private fun compatibleFixedTeam(raw: MatchSnapshot, action: LobbyAction.MovePlayer): Boolean {
        val destination = action.position as? LobbyPosition.Slot ?: return true
        return raw.lobbyRules?.fixedTeams != true || action.team == null || action.team == LobbyTeam.Fixed(destination.index % 2)
    }

    private fun preconditionsHold(raw: MatchSnapshot, execution: Execution): Boolean {
        fun matches(id: PlayerId, slot: Int?, join: Long?): Boolean = raw.players.singleOrNull {
            it.id == id && it.generation == raw.generation && it.connected &&
                (slot == null || it.slot == slot) && (join == null || it.joinSequence == join)
        } != null
        return when (val action = execution.action) {
            is LobbyAction.SetTeam -> matches(action.player, action.expectedSlot, action.expectedJoinSequence) && raw.lobbyRules?.fixedTeams != true
            is LobbyAction.MovePlayer -> matches(action.player, action.expectedSlot, action.expectedJoinSequence) && compatibleFixedTeam(raw, action) &&
                ((action.position as? LobbyPosition.Slot)?.let { dest -> raw.players.none { it.id != action.player && it.slot == dest.index } } ?: true)
            is LobbyAction.RemoveAi -> raw.players.singleOrNull {
                it.id == action.target.player && it.slot == action.target.slot && it.joinSequence == action.target.joinSequence &&
                    it.ai == true && !it.remoteHuman && it.generation == raw.generation
            } != null
            is LobbyAction.SwapPlayers -> matches(action.first.player, action.first.slot, action.first.joinSequence) &&
                matches(action.second.player, action.second.slot, action.second.joinSequence)
            is LobbyAction.RemovePlayer -> false
            else -> execution.kick?.let { kick -> raw.players.singleOrNull {
                it.id == kick.target && it.connected && it.remoteHuman && it.ai == false
            } != null } ?: true
        }
    }

    private fun confirmed(before: MatchSnapshot, after: MatchSnapshot, execution: Execution): Boolean {
        if (before.sessionId != after.sessionId || before.generation != after.generation) return false
        execution.kick?.let { return removed(before, after, it.target, false) }
        return when (val action = execution.action) {
            is LobbyAction.SetTeam -> sameFacts(before.copy(players = before.players.map {
                if (it.id == action.player) it.copy(team = action.team) else it
            }), after)
            is LobbyAction.MovePlayer -> {
                val original = before.players.singleOrNull { it.id == action.player } ?: return false
                val moved = after.players.singleOrNull { it.id == action.player && it.joinSequence == original.joinSequence } ?: return false
                val destination = action.position as? LobbyPosition.Slot
                val locationMatches = if (destination == null) moved.spectator == true
                    else moved.slot == destination.index && moved.spectator == false
                val teamMatches = destination == null || action.team == null || moved.team == action.team
                locationMatches && teamMatches && sameFacts(before.copy(players = before.players.map {
                    if (it.id == action.player) it.copy(slot = moved.slot, team = moved.team, spectator = moved.spectator) else it
                }), after)
            }
            is LobbyAction.UpdateSettings -> sameFacts(patched(before, action.patch), after)
            LobbyAction.AddAi -> {
                val added = after.players.filter { next -> before.players.none { it.id == next.id && it.joinSequence == next.joinSequence } }
                val ai = added.singleOrNull() ?: return false
                val capacity = before.lobbyRules?.capacity ?: return false
                ai.ai == true && !ai.remoteHuman && ai.connected && ai.spectator == false &&
                    ai.generation == before.generation && ai.slot in 0 until capacity &&
                    before.players.none { it.id == ai.id || it.slot == ai.slot } &&
                    sameFacts(before.copy(players = before.players + ai), after)
            }
            is LobbyAction.RemoveAi -> removed(before, after, action.target.player, true)
            is LobbyAction.SwapPlayers -> sameFacts(before.copy(players = before.players.map {
                when (it.id) { action.first.player -> it.copy(slot = action.second.slot)
                    action.second.player -> it.copy(slot = action.first.slot); else -> it }
            }), after)
            else -> false
        }
    }

    private fun removed(before: MatchSnapshot, after: MatchSnapshot, id: PlayerId, ai: Boolean): Boolean {
        val target = before.players.singleOrNull { it.id == id } ?: return false
        if (target.ai != ai) return false
        if (ai) return after.players.none { it.id == id } &&
            sameFacts(before.copy(players = before.players.filterNot { it.id == id }), after)
        val remaining = after.players.singleOrNull { it.id == id }
        return if (remaining == null) sameFacts(before.copy(players = before.players.filterNot { it.id == id }), after)
        else !remaining.connected && remaining.joinSequence == target.joinSequence &&
            sameFacts(before.copy(players = before.players.map {
                // Official observations make remoteHuman false while this same connection is disconnecting.
                // Only this connection-state-derived flag may change; slot/join/type/team and all other facts remain guarded.
                if (it.id == id) it.copy(connected = false, remoteHuman = remaining.remoteHuman) else it
            }), after)
    }

    private fun affected(before: MatchSnapshot, after: MatchSnapshot, execution: Execution): List<LobbyMemberRef> {
        fun public(player: PlayerView) = LobbyMemberRef(player.id.value, player.joinSequence, player.slot)
        return when (val action = execution.action) {
            LobbyAction.AddAi -> after.players.filter { next -> before.players.none { it.id == next.id && it.joinSequence == next.joinSequence } }.map(::public)
            is LobbyAction.SetTeam -> after.players.filter { it.id == action.player }.map(::public)
            is LobbyAction.MovePlayer -> after.players.filter { it.id == action.player }.map(::public)
            is LobbyAction.SwapPlayers -> listOfNotNull(after.players.singleOrNull { it.id == action.first.player },
                after.players.singleOrNull { it.id == action.second.player }).map(::public)
            is LobbyAction.RemoveAi -> before.players.filter { it.id == action.target.player }.map(::public)
            else -> execution.kick?.let { kick -> before.players.filter { it.id == kick.target }.map(::public) } ?: emptyList()
        }
    }

    private fun patched(before: MatchSnapshot, patch: LobbySettingsPatch): MatchSnapshot {
        val settings = before.lobbySettings?.let { old -> old.copy(
            map = patch.map ?: old.map, aiDifficulty = patch.aiDifficulty ?: old.aiDifficulty,
            startingUnits = patch.startingUnits ?: old.startingUnits, fog = patch.fog ?: old.fog,
            startingCredits = when (patch.startingCredits) {
                StartingCredits.Default -> StartingCredits.Preset(0)
                else -> patch.startingCredits ?: old.startingCredits
            },
            incomeMultiplier = patch.incomeMultiplier ?: old.incomeMultiplier,
            noNukes = patch.noNukes ?: old.noNukes, sharedControl = patch.sharedControl ?: old.sharedControl,
        ) }
        val rules = before.lobbyRules?.let { old -> old.copy(fixedTeams = patch.fixedTeams ?: old.fixedTeams,
            allowSpectators = patch.allowSpectators ?: old.allowSpectators,
            revealedMap = patch.revealedMap ?: old.revealedMap, roomLocked = patch.roomLocked ?: old.roomLocked,
            unitCap = patch.unitCap ?: old.unitCap) }
        return before.copy(lobbySettings = settings, teamsLocked = patch.teamsLocked ?: before.teamsLocked, lobbyRules = rules)
    }

    private fun ordinary(patch: LobbySettingsPatch): Boolean =
        patch.copy(teamsLocked = null, fixedTeams = null, allowSpectators = null) != LobbySettingsPatch()

    private fun kind(action: LobbyAction): AutomationOperationKind = when (action) {
        is LobbyAction.SetTeam -> AutomationOperationKind.SET_TEAM
        is LobbyAction.MovePlayer -> AutomationOperationKind.MOVE_PLAYER
        else -> AutomationOperationKind.UPDATE_SETTINGS
    }

    // Keep the detached startAttempt: lifecycle fact transitions must wake changes-only observers.
    private fun freeze(snapshot: MatchSnapshot): MatchSnapshot = snapshot.copy(players = snapshot.players.toList(),
        participants = emptyList(), startParticipants = null)
    private fun freezeCatalog(catalog: LobbyCatalog?): LobbyCatalog? {
        if (catalog == null) return null
        require(catalog.maps.size <= LobbyCatalogState.MAX_MAPS && catalog.startingUnits.size <= LobbyCatalogState.MAX_STARTING_UNITS)
        require(catalog.maps.all { it.selection.id.value.length in 1..1024 && it.title.length <= 512 })
        require(catalog.startingUnits.all { it.id.value.length in 1..256 && it.title.length <= 512 })
        require(catalog.maps.map { it.selection }.distinct().size == catalog.maps.size)
        require(catalog.startingUnits.map { it.id }.distinct().size == catalog.startingUnits.size)
        return catalog.copy(maps = catalog.maps.sortedWith(compareBy({ it.selection.type.ordinal }, { it.selection.id.value })),
            startingUnits = catalog.startingUnits.sortedBy { it.id.value }, disabledMapTypes = catalog.disabledMapTypes.toSet())
    }
    private fun sameFacts(a: MatchSnapshot, b: MatchSnapshot): Boolean = a.sessionId == b.sessionId && a.generation == b.generation &&
        a.controller == b.controller && normalizedSettings(a.lobbySettings) == normalizedSettings(b.lobbySettings) &&
        a.teamsLocked == b.teamsLocked && a.lobbyRules == b.lobbyRules && a.startAttempt == b.startAttempt && members(a) == members(b)
    private fun normalizedSettings(settings: LobbySettings?) = settings?.let {
        if (it.startingCredits == StartingCredits.Default) it.copy(startingCredits = StartingCredits.Preset(0)) else it
    }
    private fun members(snapshot: MatchSnapshot) = snapshot.players.map {
        LobbyMemberPrecondition(it.id, it.generation, it.joinSequence, it.slot, it.connected, it.remoteHuman, it.ai, it.spectator, it.team)
    }.sortedWith(compareBy({ it.player.value }, { it.joinSequence }, { it.slot }))
    private fun checkThread() { check(Thread.currentThread() === thread) { "Automation coordinator requires the room owner thread" } }

    internal data class ScopedKey(val scope: MessageScope, val key: String)
    private data class PreflightFailure(val index: Int, val reason: LobbyPlanCode)
    private data class Execution(val action: LobbyAction?, val kick: PlayerKickRequest?)
    private data class Step(val status: LobbyChangeStatus, val code: String, val affected: List<LobbyMemberRef> = emptyList())

    private class PlanRecord(val id: LobbyOperationId, val lease: Lease, val scope: MessageScope,
        val plan: LobbyPlan, val baseline: MatchSnapshot) {
        var expected: MatchSnapshot = baseline
        val steps = plan.changes.map { Step(LobbyChangeStatus.PENDING, "QUEUED") }.toMutableList()
        fun update(index: Int, step: Step) {
            if (steps[index] == step) return
            steps[index] = step
            lease.resultsChanged()
        }
        fun terminal(): Boolean = steps.none { it.status == LobbyChangeStatus.PENDING || it.status == LobbyChangeStatus.RUNNING }
        fun snapshot(): LobbyPlanResult {
            val status = when {
                steps.any { it.status == LobbyChangeStatus.UNKNOWN } -> LobbyPlanStatus.UNKNOWN
                steps.any { it.status == LobbyChangeStatus.RUNNING } -> LobbyPlanStatus.RUNNING
                steps.all { it.status == LobbyChangeStatus.PENDING } -> LobbyPlanStatus.PENDING
                steps.any { it.status == LobbyChangeStatus.PENDING } -> LobbyPlanStatus.RUNNING
                steps.all { it.status == LobbyChangeStatus.CONFIRMED } -> LobbyPlanStatus.CONFIRMED
                steps.all { it.status == LobbyChangeStatus.CANCELLED } -> LobbyPlanStatus.CANCELLED
                steps.any { it.status == LobbyChangeStatus.CONFIRMED } -> LobbyPlanStatus.PARTIAL
                else -> LobbyPlanStatus.REJECTED
            }
            return LobbyPlanResult(id, scope, plan.expectedRevision, status,
                steps.mapIndexed { index, step -> LobbyChangeResult(index, step.status, step.code, step.affected) })
        }
    }

    private class Request(val sequence: Long, val lease: Lease, val scope: MessageScope,
        val kind: AutomationOperationKind, val action: LobbyAction?, val delay: Int?, val current: () -> Boolean,
        val plan: PlanRecord? = null, val index: Int = -1, var done: Boolean = false, var started: Boolean = false) {
        val isLobby: Boolean get() = action != null || plan != null
    }
}

/** Host-only, bounded, identity-free cached diagnostic projection. */
internal data class LobbyAutomationDiagnosticSnapshot(
    val boundary: Long,
    val pending: Int,
    val unknownScope: Boolean,
    val lastCodes: List<String>,
    val droppedReceipts: Long,
    val rejectedAdmissions: Long,
    val retainedOperations: Int,
    val retainedKeys: Int,
    val rejectedExecutions: Long = 0,
)
