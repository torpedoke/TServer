package tserver.runtime.policy

import tserver.api.RoomResultSource
import tserver.api.MessageScope
import tserver.api.Registration
import tserver.api.application.*
import tserver.api.policy.*
import tserver.api.room.ConnectionView
import tserver.api.room.RoomViewSnapshot
import tserver.room.GamePhase
import tserver.room.RoomRef
import tserver.room.RoomSampleQuality
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.LinkedHashMap
import java.util.logging.Level
import java.util.logging.Logger

/** Room-local registry and fixed-rule arbiter, including explicitly selected lobby write gates. */
class RoomPolicyRuntime(
    private val room: RoomRef,
    selection: PolicySelection = PolicySelection(),
    private val clock: Clock = Clock.systemUTC(),
    protectionLimit: Duration = Duration.ofMinutes(10),
    /** 单调时钟；默认与会话循环同源，期限判定不依赖墙钟回拨。 */
    nanoTime: () -> Long = System::nanoTime,
) : AutomaticEndProtectionRegistry {
    private val ownerThread = Thread.currentThread()
    private val registry = PolicyRegistry(ownerThread)
    private val policyNanoTime = nanoTime
    @Volatile private var lobbyCallbacksActive = false
    @Volatile private var selectedLobbyActions: Set<PolicyId> = emptySet()
    private val lastDecisions = linkedMapOf<PolicyDomain, PolicyDecisionDiagnostic>()
    private val protections = ProtectionRegistry(clock, nanoTime, protectionLimit)
    internal val intents = AutomaticEndIntentLedger(room, nanoTime, clock::instant)
    @Volatile private var currentSelection = selection
    @Volatile private var revision = 0L
    @Volatile private var currentScope: MessageScope? = null
    @Volatile private var publishedRoomView: (() -> RoomViewSnapshot?)? = null

    /** 宿主时钟的唯一读取点；策略事实里的时间戳必须与保护期限使用同一时钟。 */
    fun now(): Instant = clock.instant()

    internal fun belongsTo(ref: RoomRef): Boolean = room == ref
    internal fun roomRef(): RoomRef = room
    fun selection(): PolicySelection = currentSelection
    fun select(selection: PolicySelection) { checkThread(); currentSelection = selection; revision++ }
    fun revision(): Long = revision

    /** Separate from PolicySelection to retain its existing constructor/copy/component ABI. */
    fun lobbyActionSelection(): Set<PolicyId> = selectedLobbyActions

    fun selectLobbyActions(selection: Set<PolicyId>) {
        checkThread()
        require(selection.size <= 64) { "Too many lobby action policy selections" }
        selectedLobbyActions = Collections.unmodifiableSet(LinkedHashSet(selection.sortedBy(PolicyId::toString)))
        revision++
    }

    /** The session checks this on ALL side-effect entries, including reentrant lifecycle/moderation. */
    internal fun lobbyActionCallbackActive(): Boolean = lobbyCallbacksActive

    fun observeScope(scope: MessageScope, logicalMatchId: String? = null) {
        checkThread()
        if (currentScope != scope) lastDecisions.clear()
        currentScope = scope
        protections.observeScope(scope, logicalMatchId)
        intents.observeScope(scope)
    }

    fun installPublishedRoomView(provider: () -> RoomViewSnapshot?) {
        checkThread()
        publishedRoomView = provider
    }

    fun publishedRoomView(): RoomViewSnapshot? = publishedRoomView?.invoke()

    /**
     * 撤销插件租约：已签发的保护继续有效到各自期限，硬截止台账保留，
     * 使插件恢复后仍受首次签发期限约束，不能靠失效重置换取新的额度。
     */
    fun revokeOwner(owner: String) {
        checkThread()
        registry.revokeOwner(owner)
        intents.revokeOwner(owner)
    }

    fun close() {
        checkThread()
        registry.clear()
        lastDecisions.clear()
        protections.clear()
        intents.close()
        currentScope = null
        publishedRoomView = null
    }

    fun validateSelection(): List<PolicyId> = buildList {
        currentSelection.controller?.let { if (!registry.contains(PolicyDomain.CONTROLLER, it)) add(it) }
        currentSelection.automaticEnd?.let { if (!registry.contains(PolicyDomain.AUTOMATIC_END, it)) add(it) }
        currentSelection.startGates.forEach { if (!registry.contains(PolicyDomain.START_GATE, it)) add(it) }
        currentSelection.admissionGates.forEach { if (!registry.contains(PolicyDomain.ADMISSION_GATE, it)) add(it) }
        selectedLobbyActions.forEach { if (!registry.contains(PolicyDomain.LOBBY_ACTION_GATE, it)) add(it) }
    }

    fun requireValidSelection() {
        val missing = validateSelection()
        check(missing.isEmpty()) { "Selected policy providers are missing: ${missing.joinToString()}" }
    }

    fun evaluateController(scope: MessageScope, connections: List<ConnectionView>, currentController: String?, default: () -> ControllerDecision): ControllerEvaluation {
        checkThread()
        val id = currentSelection.controller
        val entry = id?.let { registry.selected<ControllerPolicy>(PolicyDomain.CONTROLLER, it) }
        val evaluation = when {
            id == null -> ControllerEvaluation(default(), revision)
            entry == null -> ControllerEvaluation(ControllerDecision.UseDefault, revision, PolicyFailure.NOT_SELECTED)
            else -> ControllerEvaluation(registry.controller(entry, ControllerFacts(room, scope, revision, immutable(connections), currentController)), revision)
        }
        recordDecision(PolicyDomain.CONTROLLER, id, when (evaluation.decision) {
            ControllerDecision.UseDefault -> "USE_DEFAULT"
            ControllerDecision.NoController -> "NO_CONTROLLER"
            is ControllerDecision.Assign -> "ASSIGN"
        }, evaluation.failure?.name ?: id?.let(registry::failure), evaluation.revision)
        return evaluation
    }

    fun evaluateStart(scope: MessageScope, phase: GamePhase, view: RoomViewSnapshot): GateEvaluation {
        checkThread()
        val configured = revision
        val registered = registry.revision
        val facts = StartFacts(room, scope, configured, phase, view)
        for (id in currentSelection.startGates.sortedBy(PolicyId::toString)) {
            val entry = registry.selected<StartGatePolicy>(PolicyDomain.START_GATE, id)
                ?: return recordGate(PolicyDomain.START_GATE, id, GateEvaluation(GateDecision.Deny(GateReason.UNKNOWN), configured, PolicyFailure.NOT_SELECTED, registered))
            val decision = registry.start(entry, facts)
            if (configured != revision || registered != registry.revision || !registry.contains(PolicyDomain.START_GATE, id))
                return recordGate(PolicyDomain.START_GATE, id, GateEvaluation(GateDecision.Deny(GateReason.FACTS_UNAVAILABLE), configured, registryRevision = registered))
            if (decision is GateDecision.Deny) return recordGate(PolicyDomain.START_GATE, id, GateEvaluation(decision, configured, registryRevision = registered))
        }
        return recordGate(PolicyDomain.START_GATE, null, GateEvaluation(GateDecision.Allow, configured, registryRevision = registered))
    }

    fun evaluateAdmission(scope: MessageScope, view: RoomViewSnapshot, requestedConnections: List<ConnectionView>): GateEvaluation {
        checkThread()
        val configured = revision
        val registered = registry.revision
        val facts = AdmissionFacts(room, scope, configured, view, immutable(requestedConnections))
        for (id in currentSelection.admissionGates.sortedBy(PolicyId::toString)) {
            val entry = registry.selected<AdmissionGatePolicy>(PolicyDomain.ADMISSION_GATE, id)
                ?: return recordGate(PolicyDomain.ADMISSION_GATE, id, GateEvaluation(GateDecision.Deny(GateReason.UNKNOWN), configured, PolicyFailure.NOT_SELECTED, registered))
            val decision = registry.admission(entry, facts)
            if (configured != revision || registered != registry.revision || !registry.contains(PolicyDomain.ADMISSION_GATE, id))
                return recordGate(PolicyDomain.ADMISSION_GATE, id, GateEvaluation(GateDecision.Deny(GateReason.FACTS_UNAVAILABLE), configured, registryRevision = registered))
            if (decision is GateDecision.Deny) return recordGate(PolicyDomain.ADMISSION_GATE, id, GateEvaluation(decision, configured, registryRevision = registered))
        }
        return recordGate(PolicyDomain.ADMISSION_GATE, null, GateEvaluation(GateDecision.Allow, configured, registryRevision = registered))
    }

    /**
     * Conjunction of a finite, explicit selection. No locks or game-thread work surround callbacks.
     * The 100 ms budget is cooperative: a slow callback is denied AFTER returning, not preempted.
     * No provider is retried if facts/selection/leases change. The session then sends ONLY detached
     * expected facts to the final-lock engine writer, never the policy callback itself.
     */
    fun evaluateLobbyAction(facts: LobbyActionFacts): LobbyActionEvaluation {
        checkThread()
        val configured = revision
        val registered = registry.revision
        val selected = selectedLobbyActions
        val scope = currentScope
        fun deny(failure: LobbyActionPolicyFailure, provider: PolicyId? = null): LobbyActionEvaluation =
            recordLobbyAction(provider, LobbyActionEvaluation(GateDecision.Deny(GateReason.FACTS_UNAVAILABLE),
                configured, failure, registered, selected, scope))
        if (lobbyCallbacksActive) return deny(LobbyActionPolicyFailure.REENTRANT)
        if (facts.room != room || facts.configurationRevision != configured ||
            facts.scope.phase != tserver.api.RoomPhase.LOBBY || currentScope?.let { it != facts.scope } == true) {
            return deny(LobbyActionPolicyFailure.STALE_FACTS)
        }
        val started = policyNanoTime()
        fun overBudget(): Boolean = (policyNanoTime() - started).let { it < 0 || it >= LOBBY_GATE_BUDGET_NANOS }
        fun stillCurrent(): Boolean = configured == revision && registered == registry.revision &&
            selected == selectedLobbyActions && currentScope == scope && selected.all { registry.contains(PolicyDomain.LOBBY_ACTION_GATE, it) }
        lobbyCallbacksActive = true
        try {
            for (id in selected) {
                if (overBudget()) return deny(LobbyActionPolicyFailure.OVER_BUDGET, id)
                val entry = registry.selected<LobbyActionGatePolicy>(PolicyDomain.LOBBY_ACTION_GATE, id)
                    ?: return deny(LobbyActionPolicyFailure.NOT_SELECTED, id)
                val decision = registry.lobbyAction(entry, facts)
                // Check ALL selected leases, not only the last provider; another callback can revoke one.
                if (!stillCurrent()) return deny(LobbyActionPolicyFailure.STALE_FACTS, id)
                if (overBudget()) return deny(LobbyActionPolicyFailure.OVER_BUDGET, id)
                val failure = when (registry.failure(id)) {
                    "OWNER_INACTIVE" -> LobbyActionPolicyFailure.OWNER_INACTIVE
                    "INVALID_RESULT" -> LobbyActionPolicyFailure.INVALID_RESULT
                    "CALLBACK_FAILED" -> LobbyActionPolicyFailure.CALLBACK_FAILED
                    else -> null
                }
                if (failure != null) return deny(failure, id)
                if (decision is GateDecision.Deny) return recordLobbyAction(id,
                    LobbyActionEvaluation(decision, configured, registryRevision = registered, providers = selected, scope = scope))
            }
            if (!stillCurrent()) return deny(LobbyActionPolicyFailure.STALE_FACTS)
            return recordLobbyAction(null, LobbyActionEvaluation(GateDecision.Allow, configured,
                registryRevision = registered, providers = selected, scope = scope))
        } finally {
            lobbyCallbacksActive = false
        }
    }

    /** Also checks inactive leases which did not change the registry revision. */
    fun isCurrent(evaluation: LobbyActionEvaluation): Boolean {
        checkThread()
        return evaluation.revision == revision && evaluation.registryRevision == registry.revision &&
            evaluation.providers == selectedLobbyActions && evaluation.scope == currentScope &&
            evaluation.providers.all { registry.contains(PolicyDomain.LOBBY_ACTION_GATE, it) }
    }

    fun isCurrent(evaluation: GateEvaluation): Boolean {
        checkThread()
        return evaluation.revision == revision && evaluation.registryRevision == registry.revision
    }

    fun evaluateAutomaticEnd(
        scope: MessageScope, phase: GamePhase, quality: RoomSampleQuality, players: List<ConnectionView>,
        currentOperation: AutomaticEndOperation?, default: () -> AutomaticEndDecision,
        resultSource: RoomResultSource? = null, recordedResult: RecordedMatchResult? = null,
        emptyDuration: Duration = Duration.ZERO, matchStartedAt: Instant? = null,
        matchElapsed: Duration? = null, matchId: String? = null, factsRevision: Long = 0,
        protectionFacts: List<AutomaticEndProtection> = emptyList(),
        continuousEmptyDuration: Duration = Duration.ZERO,
        supportedActions: Set<AutomaticEndAction> = AutomaticEndAction.entries.toSet() - AutomaticEndAction.RECYCLE_WORKER,
    ): AutomaticEndEvaluation {
        checkThread()
        val configurationRevision = revision
        val registryRevision = registry.revision
        val id = currentSelection.automaticEnd
        val facts = AutomaticEndFacts(room, scope, factsRevision, phase, quality, immutable(players), currentOperation,
            resultSource, recordedResult?.copy(winners = immutable(recordedResult.winners), losers = immutable(recordedResult.losers)),
            emptyDuration, matchStartedAt, matchElapsed, matchId, configurationRevision,
            immutable(protectionFacts), continuousEmptyDuration, Collections.unmodifiableSet(LinkedHashSet(supportedActions)))
        if (id == null) return recordAutomatic(AutomaticEndEvaluation(default(), configurationRevision, usedDefault = true, registryRevision = registryRevision))
        val entry = registry.selected<AutomaticEndPolicy>(PolicyDomain.AUTOMATIC_END, id)
            ?: return recordAutomatic(AutomaticEndEvaluation(AutomaticEndDecision.Wait, configurationRevision, PolicyFailure.NOT_SELECTED, id, registryRevision = registryRevision))
        val decision = registry.automaticEnd(entry, facts)
        return recordAutomatic(if (decision == AutomaticEndDecision.UseDefault) {
            AutomaticEndEvaluation(default(), configurationRevision, provider = id, usedDefault = true, registryRevision = registryRevision)
        } else AutomaticEndEvaluation(decision, configurationRevision, provider = id, registryRevision = registryRevision))
    }

    /** A provider may revoke itself or change selection during its callback; old decisions cannot execute. */
    fun isCurrent(evaluation: AutomaticEndEvaluation): Boolean {
        checkThread()
        return evaluation.revision == revision && evaluation.registryRevision == registry.revision && evaluation.provider == currentSelection.automaticEnd &&
            (evaluation.provider == null || registry.contains(PolicyDomain.AUTOMATIC_END, evaluation.provider))
    }

    override fun acquire(request: AutomaticEndProtectionRequest): ProtectionLease =
        acquireProtection(PolicyId("host", "default"), request)

    private fun acquireProtection(owner: PolicyId, request: AutomaticEndProtectionRequest): ProtectionLease {
        checkThread()
        check(currentScope == request.scope) { "protection scope is not the current room scope" }
        return protections.acquire(owner, request)
    }

    fun forOwner(owner: String, active: () -> Boolean): PluginPolicies = object : PluginPolicies {
        override fun registerController(name: String, policy: ControllerPolicy) = registry.register(owner, active, PolicyDomain.CONTROLLER, name, policy)
        override fun registerStartGate(name: String, policy: StartGatePolicy) = registry.register(owner, active, PolicyDomain.START_GATE, name, policy)
        override fun registerAdmissionGate(name: String, policy: AdmissionGatePolicy) = registry.register(owner, active, PolicyDomain.ADMISSION_GATE, name, policy)
        override fun registerAutomaticEnd(name: String, policy: AutomaticEndPolicy) = registry.register(owner, active, PolicyDomain.AUTOMATIC_END, name, policy)
        override fun registerLobbyActionGate(name: String, policy: LobbyActionGatePolicy) = registry.register(owner, active, PolicyDomain.LOBBY_ACTION_GATE, name, policy)
    }

    fun forOwnerProtection(owner: String, active: () -> Boolean): AutomaticEndProtectionRegistry = object : AutomaticEndProtectionRegistry {
        override fun acquire(request: AutomaticEndProtectionRequest): ProtectionLease {
            checkThread()
            check(active()) { "policy owner lease is inactive" }
            return acquireProtection(PolicyId(owner, "automatic-end"), request)
        }
    }

    fun forOwnerIntents(owner: String, active: () -> Boolean): AutomaticEndIntents = intents.forOwner(owner, active)

    /** After plugin IO/timers, on the owner thread; no notification executes a lifecycle action. */
    fun dispatchIntentNotifications() = intents.dispatchNotifications()

    fun protectionSnapshot(): List<AutomaticEndProtection> { checkThread(); return protections.snapshot() }

    /** Owner-thread projection; request threads consume the host's published snapshot. */
    fun diagnosticProviders(): List<PolicyProviderDiagnostic> {
        checkThread()
        val selected = linkedMapOf<PolicyDomain, Set<PolicyId>>(
            PolicyDomain.CONTROLLER to setOfNotNull(currentSelection.controller),
            PolicyDomain.START_GATE to currentSelection.startGates,
            PolicyDomain.ADMISSION_GATE to currentSelection.admissionGates,
            PolicyDomain.AUTOMATIC_END to setOfNotNull(currentSelection.automaticEnd),
            PolicyDomain.LOBBY_ACTION_GATE to selectedLobbyActions,
        )
        return selected.flatMap { (domain, ids) ->
            (registry.ids(domain) + ids).distinct().sortedBy(PolicyId::toString).map { id ->
                PolicyProviderDiagnostic(domain.name, id.toString(), registry.registered(domain, id),
                    id in ids, true, registry.contains(domain, id))
            }
        }
    }

    fun diagnosticDecisions(): List<PolicyDecisionDiagnostic> { checkThread(); return lastDecisions.values.toList() }
    fun diagnosticProtections(): List<ProtectionDiagnostic> { checkThread(); return protections.diagnostics() }
    fun diagnosticIntents(): List<IntentDiagnostic> { checkThread(); return intents.diagnostics() }

    private fun recordDecision(domain: PolicyDomain, provider: PolicyId?, decision: String, reason: String?, configured: Long) {
        lastDecisions[domain] = PolicyDecisionDiagnostic(domain.name, provider?.toString(), decision, reason, configured, now())
    }

    private fun recordGate(domain: PolicyDomain, provider: PolicyId?, evaluation: GateEvaluation): GateEvaluation {
        val denied = evaluation.decision as? GateDecision.Deny
        recordDecision(domain, provider, if (denied == null) "ALLOW" else "DENY",
            evaluation.failure?.name ?: provider?.let(registry::failure) ?: denied?.reason?.name, evaluation.revision)
        return evaluation
    }

    private fun recordLobbyAction(provider: PolicyId?, evaluation: LobbyActionEvaluation): LobbyActionEvaluation {
        recordDecision(PolicyDomain.LOBBY_ACTION_GATE, provider,
            if (evaluation.decision == GateDecision.Allow) "ALLOW" else "DENY",
            evaluation.failure?.name ?: (evaluation.decision as? GateDecision.Deny)?.reason?.name,
            evaluation.revision)
        return evaluation
    }

    private fun recordAutomatic(evaluation: AutomaticEndEvaluation): AutomaticEndEvaluation {
        val code = when (val decision = evaluation.decision) {
            AutomaticEndDecision.Wait -> "WAIT"
            AutomaticEndDecision.UseDefault -> "USE_DEFAULT"
            is AutomaticEndDecision.Propose -> decision.action.name
        }
        recordDecision(PolicyDomain.AUTOMATIC_END, evaluation.provider, code,
            evaluation.failure?.name ?: evaluation.provider?.let(registry::failure)
                ?: if (evaluation.usedDefault) "DEFAULT_POLICY" else null, evaluation.revision)
        return evaluation
    }

    /** Effective unprotected part of an already observed interval; protection changes are timestamped at source. */
    internal fun unprotectedEmptyNanos(scope: MessageScope, since: Long, until: Long): Long {
        checkThread()
        return protections.unprotectedNanos(scope, since, until)
    }

    /** Retain only protection history that has not yet been consumed by the room loop. */
    internal fun acknowledgeProtectionHistory(until: Long) { checkThread(); protections.acknowledge(until) }
    private fun checkThread() = check(Thread.currentThread() === ownerThread) { "policy evaluation must run on the room thread" }

    private class PolicyRegistry(private val ownerThread: Thread) {
        private val entries = LinkedHashMap<PolicyId, Entry<*>>()
        private val failures = linkedMapOf<PolicyDomain, Pair<PolicyId, String>>()
        var revision = 0L
            private set
        fun <P : Any> register(owner: String, active: () -> Boolean, domain: PolicyDomain, name: String, policy: P): Registration {
            check(Thread.currentThread() === ownerThread) { "policy registration must run on the room thread" }
            check(active()) { "policy owner lease is inactive" }
            check(domainOf(policy) == domain)
            val id = PolicyId(owner, name)
            check(id !in entries) { "Policy already registered: $id" }
            val entry = Entry(domain, id, policy, active)
            entries[id] = entry
            revision++
            var closed = false
            return Registration {
                check(Thread.currentThread() === ownerThread) { "policy registration must close on the room thread" }
                if (!closed && entries[id] === entry) { entries.remove(id); failures.entries.removeIf { it.value.first == id }; revision++ }
                closed = true
            }
        }
        fun contains(domain: PolicyDomain, id: PolicyId) = entries[id]?.let { it.domain == domain && safeActive(it.active) } == true
        fun registered(domain: PolicyDomain, id: PolicyId) = entries[id]?.domain == domain
        fun ids(domain: PolicyDomain) = entries.values.filter { it.domain == domain }.map { it.id }
        fun failure(id: PolicyId): String? = failures.values.firstOrNull { it.first == id }?.second
        fun revokeOwner(owner: String) {
            if (entries.entries.removeIf { it.key.owner == owner }) revision++
            failures.entries.removeIf { it.value.first.owner == owner }
        }
        fun clear() { entries.clear(); failures.clear(); revision++ }
        fun <P : Any> selected(domain: PolicyDomain, id: PolicyId): Entry<P>? {
            val entry = entries[id]?.takeIf { it.domain == domain && safeActive(it.active) } ?: return null
            @Suppress("UNCHECKED_CAST")
            return entry as Entry<P>
        }
        fun controller(e: Entry<ControllerPolicy>, f: ControllerFacts) = call(e, ControllerDecision.UseDefault) { e.policy.decide(f) }
        fun start(e: Entry<StartGatePolicy>, f: StartFacts) = call(e, GateDecision.Deny(GateReason.UNKNOWN)) { e.policy.decide(f) }
        fun admission(e: Entry<AdmissionGatePolicy>, f: AdmissionFacts) = call(e, GateDecision.Deny(GateReason.UNKNOWN)) { e.policy.decide(f) }
        fun automaticEnd(e: Entry<AutomaticEndPolicy>, f: AutomaticEndFacts) = call(e, AutomaticEndDecision.Wait) { e.policy.decide(f) }
        fun lobbyAction(e: Entry<LobbyActionGatePolicy>, f: LobbyActionFacts) = call(e, GateDecision.Deny(GateReason.UNKNOWN)) { e.policy.decide(f) }
        private inline fun <T : Any> call(entry: Entry<*>, fallback: T, block: () -> T?): T = try {
            if (!safeActive(entry.active)) {
                failures[entry.domain] = entry.id to "OWNER_INACTIVE"
                fallback
            } else {
                val result = block()
                if (result == null) {
                    failures[entry.domain] = entry.id to "INVALID_RESULT"
                    fallback
                } else {
                    failures.remove(entry.domain)
                    result
                }
            }
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            failures[entry.domain] = entry.id to "CALLBACK_FAILED"
            LOG.log(Level.WARNING, "Room policy callback failed: " + entry.id)
            fallback
        }
        private fun safeActive(active: () -> Boolean): Boolean = try { active() } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            LOG.log(Level.WARNING, "Policy owner activity check failed"); false
        }
        companion object {
            private val LOG = Logger.getLogger(PolicyRegistry::class.java.name)
            private fun domainOf(policy: Any): PolicyDomain = when (policy) {
                is ControllerPolicy -> PolicyDomain.CONTROLLER
                is StartGatePolicy -> PolicyDomain.START_GATE
                is AdmissionGatePolicy -> PolicyDomain.ADMISSION_GATE
                is AutomaticEndPolicy -> PolicyDomain.AUTOMATIC_END
                is LobbyActionGatePolicy -> PolicyDomain.LOBBY_ACTION_GATE
                else -> error("Unknown policy type")
            }
        }
    }

    private data class Entry<P : Any>(val domain: PolicyDomain, val id: PolicyId, val policy: P, val active: () -> Boolean)

    private companion object { const val LOBBY_GATE_BUDGET_NANOS = 100_000_000L }
}

enum class LobbyActionPolicyFailure {
    NOT_SELECTED, OWNER_INACTIVE, CALLBACK_FAILED, INVALID_RESULT, OVER_BUDGET, STALE_FACTS, REENTRANT,
}

/** Internal currentness proof; no changes to the existing GateEvaluation/PolicySelection ABI. */
data class LobbyActionEvaluation internal constructor(
    val decision: GateDecision,
    val revision: Long,
    val failure: LobbyActionPolicyFailure? = null,
    internal val registryRevision: Long = 0,
    internal val providers: Set<PolicyId> = emptySet(),
    internal val scope: MessageScope? = null,
)

enum class PolicyFailure { NOT_SELECTED }
data class ControllerEvaluation(val decision: ControllerDecision, val revision: Long, val failure: PolicyFailure? = null)
data class GateEvaluation(val decision: GateDecision, val revision: Long, val failure: PolicyFailure? = null,
    internal val registryRevision: Long = 0)
data class AutomaticEndEvaluation(
    val decision: AutomaticEndDecision,
    val revision: Long,
    val failure: PolicyFailure? = null,
    val provider: PolicyId? = null,
    val usedDefault: Boolean = false,
    internal val registryRevision: Long = 0,
)
private fun <T> immutable(values: List<T>): List<T> = Collections.unmodifiableList(ArrayList(values))
