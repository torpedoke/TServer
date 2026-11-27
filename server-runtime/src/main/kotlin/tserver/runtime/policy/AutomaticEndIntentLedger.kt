package tserver.runtime.policy

import tserver.api.application.IntentDiagnostic

import tserver.api.MessageScope
import tserver.api.Registration
import tserver.api.policy.*
import tserver.api.room.ConnectionView
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.room.RoomRef
import tserver.runtime.SessionEndFailure
import tserver.runtime.SessionEndOperation
import tserver.runtime.SessionEndReason
import tserver.runtime.SessionEndRequestOutcome
import tserver.runtime.SessionEndSubmissionState
import tserver.runtime.SessionEndState
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.logging.Level
import java.util.logging.Logger

/** Semantic evidence, deliberately excluding continuously changing sampled ticks and wall-clock time. */
internal data class AutomaticEndEvidence(
    val matchId: String?,
    val connections: List<ConnectionView>,
    val result: RecordedMatchResult?,
)

/** Host-thread, process-local intent ledger. It never invokes a backend or fabricates a successful effect. */
internal class AutomaticEndIntentLedger(
    private val room: RoomRef,
    private val nanoTime: () -> Long,
    private val wallTime: () -> Instant,
    private val capacity: Int = 256,
    private val ownerCapacity: Int = 64,
    private val refusalCapacity: Int = 64,
    private val maxAttempts: Int = 3,
    private val retryBackoff: Duration = Duration.ofSeconds(1),
    private val retryWindow: Duration = Duration.ofMinutes(2),
) {
    private val thread = Thread.currentThread()
    private val records = linkedMapOf<AutomaticEndIntentIdentity, Plan>()
    private val refusals = linkedMapOf<AutomaticEndIntentIdentity, Plan>()
    private val listeners = linkedMapOf<Long, Listener>()
    private val notifications = linkedSetOf<String>()
    private var nextId = 0L
    private var nextListener = 0L
    private var revision = 0L
    private var currentScope: MessageScope? = null
    private var evicted = 0L
    private var refused = 0L

    init {
        require(capacity > 0 && ownerCapacity > 0 && refusalCapacity > 0)
        require(maxAttempts in 1..8 && !retryBackoff.isNegative && !retryWindow.isNegative && !retryWindow.isZero)
    }

    internal class Plan(
        val id: String,
        val identity: AutomaticEndIntentIdentity,
        val provider: PolicyId?,
        val source: AutomaticEndIntentSource,
        val proposal: AutomaticEndDecision.Propose,
        val reason: SessionEndReason,
        val acceptedAt: Instant?,
        val acceptedNanos: Long,
        var configurationRevision: Long,
        var authority: () -> Boolean,
        var evidence: AutomaticEndEvidence,
        var factsRevision: Long,
        var state: AutomaticEndIntentState,
        var blocker: AutomaticEndIntentBlocker = AutomaticEndIntentBlocker.NONE,
        var failure: AutomaticEndIntentFailure? = null,
        var revision: Long = 0,
    ) {
        val attempts = mutableListOf<AutomaticEndIntentAttempt>()
        val conflicts = mutableListOf<AutomaticEndIntentConflict>()
        var omittedConflicts = 0L
        var retryRequested = false
        var lastAttemptNanos = 0L
        var attemptedEvidence: AutomaticEndEvidence? = null
        var attemptedConfigurationRevision: Long? = null
        val submitted get() = attempts.any { it.operationId != null && !it.retrySafe }
    }
    private data class Listener(val owner: String, val active: () -> Boolean, val callback: AutomaticEndIntentListener)

    fun observeScope(scope: MessageScope?) {
        checkThread()
        currentScope = scope
        records.values.filter { it.identity.scope != scope && it.state == AutomaticEndIntentState.PLANNED }.forEach {
            finish(it, AutomaticEndIntentState.STALE, AutomaticEndIntentFailure.STALE_SCOPE)
        }
        // Old pending/unknown operations retain their identity; only the lifecycle coordinator may reconcile them.
    }

    fun offer(
        owner: String, scope: MessageScope, provider: PolicyId?, source: AutomaticEndIntentSource,
        proposal: AutomaticEndDecision.Propose, reason: SessionEndReason,
        factsRevision: Long, configurationRevision: Long, evidence: AutomaticEndEvidence,
        authority: () -> Boolean,
    ): Plan {
        checkThread()
        val key = AutomaticEndIntentIdentity(owner, scope, proposal.operationKey)
        (records[key] ?: refusals[key])?.let { old ->
            if (old.proposal.action != proposal.action || old.proposal.delay != proposal.delay) {
                if (old.conflicts.none { it.requestedAction == proposal.action && it.requestedDelay == proposal.delay }) {
                    if (old.conflicts.size < MAX_CONFLICTS) old.conflicts += AutomaticEndIntentConflict(
                        "conflict-${++nextId}", proposal.action, proposal.delay, wallTime())
                    else old.omittedConflicts = (old.omittedConflicts + 1).coerceAtLeast(old.omittedConflicts)
                    changed(old)
                }
                return old
            }
            // A repeated proposal refreshes relevant authorization evidence, never the accepted clock or parameters.
            if (old.state == AutomaticEndIntentState.PLANNED && old.configurationRevision == configurationRevision &&
                old.provider == provider && valid(authority)) {
                old.evidence = evidence
                old.factsRevision = factsRevision
            }
            if (old.retryRequested && old.state == AutomaticEndIntentState.FAILED) {
                if (old.provider == provider && old.source == source && valid(authority))
                    rearm(old, evidence, factsRevision, configurationRevision, authority)
            }
            return old
        }
        makeRoom(owner)
        val refusal = when {
            scope != currentScope -> AutomaticEndIntentFailure.STALE_SCOPE
            !valid(authority) -> AutomaticEndIntentFailure.OWNER_REVOKED
            records.size >= capacity || records.keys.count { it.owner == owner } >= ownerCapacity -> AutomaticEndIntentFailure.CAPACITY
            else -> null
        }
        val now = nanoTime()
        val plan = Plan("intent-${++nextId}", key, provider, source, proposal, reason,
            if (refusal == null) wallTime() else null, now, configurationRevision, authority, evidence, factsRevision,
            if (refusal == null) AutomaticEndIntentState.PLANNED else AutomaticEndIntentState.REJECTED,
            failure = refusal)
        if (refusal == null) records[key] = plan else {
            if (refusal == AutomaticEndIntentFailure.CAPACITY) refused++
            while (refusals.size >= refusalCapacity) {
                val first = refusals.entries.first()
                notifications.remove(first.value.id)
                refusals.remove(first.key)
                evicted++
            }
            refusals[key] = plan
        }
        changed(plan)
        return plan
    }

    fun planned(scope: MessageScope): List<Plan> {
        checkThread()
        return records.values.filter { it.identity.scope == scope && it.state == AutomaticEndIntentState.PLANNED }
    }

    /** Just before the single controlled submission. Missing/changed facts never turn into an execution. */
    fun validate(plan: Plan, scope: MessageScope, evidence: AutomaticEndEvidence, configurationRevision: Long): Boolean {
        checkThread()
        if (plan.state != AutomaticEndIntentState.PLANNED) return false
        val failure = when {
            plan.identity.scope != scope || scope != currentScope -> AutomaticEndIntentFailure.STALE_SCOPE
            plan.configurationRevision != configurationRevision -> AutomaticEndIntentFailure.CONFIGURATION_CHANGED
            !valid(plan.authority) -> AutomaticEndIntentFailure.OWNER_REVOKED
            plan.evidence != evidence -> AutomaticEndIntentFailure.FACTS_CHANGED
            else -> null
        }
        if (failure != null) { finish(plan, AutomaticEndIntentState.STALE, failure); return false }
        return true
    }

    fun block(plan: Plan, blocker: AutomaticEndIntentBlocker) {
        checkThread()
        if (plan.state == AutomaticEndIntentState.PLANNED && plan.blocker != blocker) {
            plan.blocker = blocker
            changed(plan)
        }
    }

    fun diagnostics(): List<IntentDiagnostic> {
        checkThread()
        return (records.values + refusals.values).map { plan ->
            IntentDiagnostic(plan.id, plan.identity.owner, plan.state.name, plan.failure?.name,
                plan.blocker.name, plan.proposal.action.name, plan.acceptedAt, remaining(plan).toMillis(), plan.revision)
        }
    }

    fun remaining(plan: Plan): Duration {
        checkThread()
        if (plan.acceptedAt == null) return Duration.ZERO
        val elapsed = (nanoTime() - plan.acceptedNanos).coerceAtLeast(0)
        return Duration.ofNanos((plan.proposal.delay.toNanos() - elapsed).coerceAtLeast(0))
    }

    fun attempted(plan: Plan, operation: SessionEndOperation?, result: OperationResult,
                  outcome: SessionEndRequestOutcome?) {
        checkThread()
        check(plan.state == AutomaticEndIntentState.PLANNED)
        plan.lastAttemptNanos = nanoTime()
        plan.attemptedEvidence = plan.evidence
        plan.attemptedConfigurationRevision = plan.configurationRevision
        // A missing/latest operation is not submission evidence. Only this request's receipt may
        // bind an operation or prove a preflight refusal; absent or contradictory evidence stays UNKNOWN.
        val receipt = outcome?.takeIf { it.result == result }
        val matched = operation?.takeIf { receipt?.operationId == it.id }
        val notSubmitted = receipt != null && receipt.operationId == null &&
            receipt.submissionState == SessionEndSubmissionState.NOT_SUBMITTED && receipt.retrySafe
        val state = matched?.let(::stateOf) ?: if (notSubmitted) AutomaticEndIntentState.FAILED
            else AutomaticEndIntentState.UNKNOWN
        val failure = if (matched != null) failureOf(matched)
            else if (notSubmitted) AutomaticEndIntentFailure.BACKEND_REJECTED else null
        plan.attempts += AutomaticEndIntentAttempt(plan.attempts.size + 1, receipt?.operationId?.toString(), wallTime(),
            plan.factsRevision, plan.configurationRevision, state, failure,
            matched?.rejection?.name ?: (result as? OperationResult.Rejected)?.reason?.name,
            matched?.retrySafe ?: notSubmitted,
            immutable(listOf(AutomaticEndAttemptTransition(state, failure, wallTime()))))
        plan.state = state
        plan.failure = failure
        plan.blocker = AutomaticEndIntentBlocker.NONE
        plan.retryRequested = false
        changed(plan)
    }

    fun reconcile(lookup: (Long) -> SessionEndOperation?) {
        checkThread()
        records.values.forEach { plan ->
            if (plan.state !in setOf(AutomaticEndIntentState.PENDING, AutomaticEndIntentState.UNKNOWN)) return@forEach
            val last = plan.attempts.lastOrNull() ?: return@forEach
            val id = last.operationId?.toLongOrNull() ?: return@forEach
            val operation = lookup(id)?.takeIf { it.id == id } ?: return@forEach // Missing/mismatched evidence proves nothing.
            val next = last.copy(state = stateOf(operation), failure = failureOf(operation),
                rejectionCode = operation.rejection?.name,
                retrySafe = operation.retrySafe)
            if (last != next) {
                val reconciled = next.copy(transitions = immutable(last.transitions +
                    AutomaticEndAttemptTransition(next.state, next.failure, wallTime())))
                plan.attempts[plan.attempts.lastIndex] = reconciled
                plan.state = next.state
                plan.failure = next.failure
                changed(plan)
            }
        }
    }

    fun workerReplacementUnavailable(plan: Plan, supported: Boolean = false) {
        recordWorkerReplacement(plan, AutomaticEndIntentState.REJECTED,
            if (supported) AutomaticEndIntentFailure.EXECUTION_FAILED else AutomaticEndIntentFailure.UNSUPPORTED_ACTION,
            operationId = null)
    }

    /** The old JVM cannot observe readiness of its replacement. Keep the accepted attempt pending. */
    fun workerReplacementSubmitted(plan: Plan, operationId: String, uncertain: Boolean = false) {
        recordWorkerReplacement(plan, if (uncertain) AutomaticEndIntentState.UNKNOWN else AutomaticEndIntentState.PENDING,
            failure = null, operationId = operationId)
    }

    private fun recordWorkerReplacement(plan: Plan, state: AutomaticEndIntentState, failure: AutomaticEndIntentFailure?,
                                        operationId: String?) {
        checkThread()
        check(plan.state == AutomaticEndIntentState.PLANNED)
        val at = wallTime()
        plan.attempts += AutomaticEndIntentAttempt(plan.attempts.size + 1, operationId, at, plan.factsRevision,
            plan.configurationRevision, state, failure, null, false,
            immutable(listOf(AutomaticEndAttemptTransition(state, failure, at))))
        plan.state = state
        plan.failure = failure
        plan.blocker = AutomaticEndIntentBlocker.NONE
        changed(plan)
    }

    fun revokeOwner(owner: String) {
        checkThread()
        records.values.filter { it.identity.owner == owner && it.state == AutomaticEndIntentState.PLANNED }.forEach {
            finish(it, AutomaticEndIntentState.CANCELLED, AutomaticEndIntentFailure.OWNER_REVOKED)
        }
        listeners.entries.removeIf { it.value.owner == owner }
    }

    fun close() {
        checkThread()
        records.values.filter { it.state == AutomaticEndIntentState.PLANNED }.forEach {
            finish(it, AutomaticEndIntentState.CANCELLED, AutomaticEndIntentFailure.CANCELLED)
        }
        // Keep outstanding/UNKNOWN history available until the containing room is disposed; no new side effects.
        listeners.clear()
        currentScope = null
    }

    fun forOwner(owner: String, active: () -> Boolean): AutomaticEndIntents = object : AutomaticEndIntents {
        private fun usable() { checkThread(); check(valid(active)) { "intent owner lease is inactive" } }
        override fun find(scope: MessageScope, operationKey: String): AutomaticEndIntentReceipt? {
            usable()
            val key = AutomaticEndIntentIdentity(owner, scope, operationKey)
            return (records[key] ?: refusals[key])?.let(::snapshot)
        }
        override fun get(id: String): AutomaticEndIntentReceipt? {
            usable()
            return (records.values.asSequence() + refusals.values.asSequence()).firstOrNull {
                it.id == id && it.identity.owner == owner
            }?.let(::snapshot)
        }
        override fun history(): AutomaticEndIntentHistory {
            usable()
            return AutomaticEndIntentHistory(immutable((records.values + refusals.values).filter {
                it.identity.owner == owner
            }.map(::snapshot)), evicted, refused)
        }
        override fun subscribe(listener: AutomaticEndIntentListener): Registration {
            usable()
            check(listeners.size < 128 && listeners.values.count { it.owner == owner } < 8) { "intent subscription limit reached" }
            val id = ++nextListener
            listeners[id] = Listener(owner, active, listener)
            return Registration { checkThread(); listeners.remove(id) }
        }
        override fun cancel(scope: MessageScope, operationKey: String): AutomaticEndIntentCancelResult {
            if (Thread.currentThread() !== thread || !valid(active)) return AutomaticEndIntentCancelResult.STALE
            val plan = records[AutomaticEndIntentIdentity(owner, scope, operationKey)] ?: return AutomaticEndIntentCancelResult.NOT_FOUND
            return when (plan.state) {
                AutomaticEndIntentState.PLANNED -> {
                    finish(plan, AutomaticEndIntentState.CANCELLED, AutomaticEndIntentFailure.CANCELLED)
                    AutomaticEndIntentCancelResult.CANCELLED
                }
                AutomaticEndIntentState.PENDING, AutomaticEndIntentState.UNKNOWN -> AutomaticEndIntentCancelResult.CANNOT_CANCEL_SUBMITTED
                else -> AutomaticEndIntentCancelResult.ALREADY_TERMINAL
            }
        }
        override fun requestReevaluation(scope: MessageScope, operationKey: String): AutomaticEndIntentRetryResult {
            if (Thread.currentThread() !== thread || !valid(active) || scope != currentScope) return AutomaticEndIntentRetryResult.STALE
            val plan = records[AutomaticEndIntentIdentity(owner, scope, operationKey)] ?: return AutomaticEndIntentRetryResult.NOT_FOUND
            if (plan.state != AutomaticEndIntentState.FAILED || plan.attempts.lastOrNull()?.retrySafe != true) return AutomaticEndIntentRetryResult.NOT_RETRYABLE
            if (plan.attempts.size >= maxAttempts || nanoTime() - plan.acceptedNanos >= retryWindow.toNanos()) return AutomaticEndIntentRetryResult.BUDGET_EXHAUSTED
            if (!plan.retryRequested) { plan.retryRequested = true; plan.blocker = AutomaticEndIntentBlocker.RETRY_EVIDENCE; changed(plan) }
            return AutomaticEndIntentRetryResult.REQUESTED
        }
    }

    /** Bounded notifications; snapshot the worklist first so a callback cannot recursively drain new work. */
    fun dispatchNotifications(limit: Int = 32) {
        checkThread()
        require(limit >= 0)
        val batch = notifications.take(limit)
        notifications.removeAll(batch.toSet())
        batch.forEach { id ->
            val plan = (records.values.asSequence() + refusals.values.asSequence()).firstOrNull { it.id == id } ?: return@forEach
            val receipt = snapshot(plan)
            listeners.toMap().forEach { (listenerId, listener) ->
                if (listeners[listenerId] !== listener || listener.owner != plan.identity.owner || !valid(listener.active)) return@forEach
                try { listener.callback.changed(receipt) } catch (error: Throwable) {
                    fatal(error)
                    LOG.log(Level.WARNING, "Automatic-end intent listener failed", error)
                }
            }
        }
    }

    fun receipt(plan: Plan): AutomaticEndIntentReceipt { checkThread(); return snapshot(plan) }

    private fun rearm(plan: Plan, evidence: AutomaticEndEvidence, factsRevision: Long, configurationRevision: Long, authority: () -> Boolean) {
        if (plan.attempts.size >= maxAttempts || nanoTime() - plan.acceptedNanos >= retryWindow.toNanos()) {
            plan.retryRequested = false
            plan.failure = AutomaticEndIntentFailure.RETRY_EXHAUSTED
            changed(plan)
            return
        }
        if (nanoTime() - plan.lastAttemptNanos < retryBackoff.toNanos()) { plan.blocker = AutomaticEndIntentBlocker.RETRY_BACKOFF; return }
        if (plan.attemptedEvidence == evidence && plan.attemptedConfigurationRevision == configurationRevision) return
        // Only a newly evaluated, currently selected SAME provider can authorize another bounded attempt.
        if (!valid(authority)) return
        if (plan.attempts.last().rejectionCode == RejectReason.UNSUPPORTED.name) return
        plan.evidence = evidence
        plan.configurationRevision = configurationRevision
        plan.authority = authority
        plan.factsRevision = factsRevision
        plan.state = AutomaticEndIntentState.PLANNED
        plan.blocker = AutomaticEndIntentBlocker.NONE
        plan.failure = null
        changed(plan)
    }

    private fun makeRoom(owner: String) {
        val iterator = records.iterator()
        while (iterator.hasNext() && (records.size >= capacity || records.keys.count { it.owner == owner } >= ownerCapacity)) {
            val plan = iterator.next().value
            // Same-scope tombstones preserve idempotency. UNKNOWN/active receipts are never a capacity escape hatch.
            if ((records.size >= capacity || plan.identity.owner == owner) && plan.identity.scope != currentScope && plan.state !in setOf(
                    AutomaticEndIntentState.PLANNED, AutomaticEndIntentState.PENDING, AutomaticEndIntentState.UNKNOWN)) {
                iterator.remove(); notifications.remove(plan.id); evicted++
            }
        }
    }
    private fun finish(plan: Plan, state: AutomaticEndIntentState, failure: AutomaticEndIntentFailure) {
        plan.state = state; plan.failure = failure; plan.blocker = AutomaticEndIntentBlocker.NONE; plan.retryRequested = false; changed(plan)
    }
    private fun changed(plan: Plan) { plan.revision = ++revision; notifications += plan.id }
    private fun snapshot(plan: Plan) = AutomaticEndIntentReceipt(plan.id, room, plan.identity, plan.provider, plan.source,
        plan.proposal.action, plan.proposal.delay, plan.acceptedAt, remaining(plan), plan.factsRevision,
        plan.configurationRevision, plan.state, plan.blocker, plan.failure, immutable(plan.attempts),
        immutable(plan.conflicts), plan.omittedConflicts, plan.revision)
    private fun checkThread() = check(Thread.currentThread() === thread) { "intent ledger must run on the room thread" }
    private fun valid(active: () -> Boolean) = try { active() } catch (error: Throwable) { fatal(error); false }
    private fun stateOf(op: SessionEndOperation) = if (op.uncertain) AutomaticEndIntentState.UNKNOWN else when (op.state) {
        SessionEndState.PENDING -> AutomaticEndIntentState.PENDING
        SessionEndState.COMPLETED -> AutomaticEndIntentState.COMPLETED
        SessionEndState.FAILED -> AutomaticEndIntentState.FAILED
    }
    private fun failureOf(op: SessionEndOperation): AutomaticEndIntentFailure? = when (op.failure) {
        SessionEndFailure.REJECTED -> AutomaticEndIntentFailure.BACKEND_REJECTED
        SessionEndFailure.TIMED_OUT -> AutomaticEndIntentFailure.TIMED_OUT
        SessionEndFailure.CONTEXT_CHANGED -> AutomaticEndIntentFailure.STALE_SCOPE
        SessionEndFailure.EXECUTION_FAILED -> AutomaticEndIntentFailure.EXECUTION_FAILED
        null -> null
        else -> AutomaticEndIntentFailure.CANCELLED
    }
    private fun fatal(error: Throwable) { if (error is VirtualMachineError || error is ThreadDeath) throw error }
    private fun <T> immutable(items: List<T>): List<T> = Collections.unmodifiableList(ArrayList(items))
    private companion object {
        const val MAX_CONFLICTS = 8
        val LOG = Logger.getLogger(AutomaticEndIntentLedger::class.java.name)
    }
}
