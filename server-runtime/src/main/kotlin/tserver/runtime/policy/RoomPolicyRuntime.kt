package tserver.runtime.policy

import tserver.api.RoomResultSource
import tserver.api.MessageScope
import tserver.api.Registration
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

/** Room-local registry and fixed-rule arbiter for the four policy domains. */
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
    private val protections = ProtectionRegistry(clock, nanoTime, protectionLimit)
    internal val intents = AutomaticEndIntentLedger(room, nanoTime, clock::instant)
    @Volatile private var currentSelection = selection
    @Volatile private var revision = 0L
    @Volatile private var currentScope: MessageScope? = null
    @Volatile private var publishedRoomView: (() -> RoomViewSnapshot?)? = null

    /** 宿主时钟的唯一读取点；策略事实里的时间戳必须与保护期限使用同一时钟。 */
    fun now(): Instant = clock.instant()

    internal fun belongsTo(ref: RoomRef): Boolean = room == ref
    fun selection(): PolicySelection = currentSelection
    fun select(selection: PolicySelection) { checkThread(); currentSelection = selection; revision++ }
    fun revision(): Long = revision

    fun observeScope(scope: MessageScope, logicalMatchId: String? = null) {
        checkThread()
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
    }

    fun requireValidSelection() {
        val missing = validateSelection()
        check(missing.isEmpty()) { "Selected policy providers are missing: ${missing.joinToString()}" }
    }

    fun evaluateController(scope: MessageScope, connections: List<ConnectionView>, currentController: String?, default: () -> ControllerDecision): ControllerEvaluation {
        checkThread()
        val id = currentSelection.controller ?: return ControllerEvaluation(default(), revision)
        val entry = registry.selected<ControllerPolicy>(PolicyDomain.CONTROLLER, id)
            ?: return ControllerEvaluation(ControllerDecision.UseDefault, revision, PolicyFailure.NOT_SELECTED)
        return ControllerEvaluation(registry.controller(entry, ControllerFacts(room, scope, revision, immutable(connections), currentController)), revision)
    }

    fun evaluateStart(scope: MessageScope, phase: GamePhase, view: RoomViewSnapshot): GateEvaluation {
        checkThread()
        val configured = revision
        val registered = registry.revision
        val facts = StartFacts(room, scope, configured, phase, view)
        for (id in currentSelection.startGates.sortedBy(PolicyId::toString)) {
            val entry = registry.selected<StartGatePolicy>(PolicyDomain.START_GATE, id)
                ?: return GateEvaluation(GateDecision.Deny(GateReason.UNKNOWN), configured, PolicyFailure.NOT_SELECTED, registered)
            val decision = registry.start(entry, facts)
            if (configured != revision || registered != registry.revision || !registry.contains(PolicyDomain.START_GATE, id))
                return GateEvaluation(GateDecision.Deny(GateReason.FACTS_UNAVAILABLE), configured, registryRevision = registered)
            if (decision is GateDecision.Deny) return GateEvaluation(decision, configured, registryRevision = registered)
        }
        return GateEvaluation(GateDecision.Allow, configured, registryRevision = registered)
    }

    fun evaluateAdmission(scope: MessageScope, view: RoomViewSnapshot, requestedConnections: List<ConnectionView>): GateEvaluation {
        checkThread()
        val configured = revision
        val registered = registry.revision
        val facts = AdmissionFacts(room, scope, configured, view, immutable(requestedConnections))
        for (id in currentSelection.admissionGates.sortedBy(PolicyId::toString)) {
            val entry = registry.selected<AdmissionGatePolicy>(PolicyDomain.ADMISSION_GATE, id)
                ?: return GateEvaluation(GateDecision.Deny(GateReason.UNKNOWN), configured, PolicyFailure.NOT_SELECTED, registered)
            val decision = registry.admission(entry, facts)
            if (configured != revision || registered != registry.revision || !registry.contains(PolicyDomain.ADMISSION_GATE, id))
                return GateEvaluation(GateDecision.Deny(GateReason.FACTS_UNAVAILABLE), configured, registryRevision = registered)
            if (decision is GateDecision.Deny) return GateEvaluation(decision, configured, registryRevision = registered)
        }
        return GateEvaluation(GateDecision.Allow, configured, registryRevision = registered)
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
    ): AutomaticEndEvaluation {
        checkThread()
        val configurationRevision = revision
        val registryRevision = registry.revision
        val id = currentSelection.automaticEnd
        val facts = AutomaticEndFacts(room, scope, factsRevision, phase, quality, immutable(players), currentOperation,
            resultSource, recordedResult?.copy(winners = immutable(recordedResult.winners), losers = immutable(recordedResult.losers)),
            emptyDuration, matchStartedAt, matchElapsed, matchId, configurationRevision,
            immutable(protectionFacts), continuousEmptyDuration)
        if (id == null) return AutomaticEndEvaluation(default(), configurationRevision, usedDefault = true, registryRevision = registryRevision)
        val entry = registry.selected<AutomaticEndPolicy>(PolicyDomain.AUTOMATIC_END, id)
            ?: return AutomaticEndEvaluation(AutomaticEndDecision.Wait, configurationRevision, PolicyFailure.NOT_SELECTED, id, registryRevision = registryRevision)
        val decision = registry.automaticEnd(entry, facts)
        return if (decision == AutomaticEndDecision.UseDefault) {
            AutomaticEndEvaluation(default(), configurationRevision, provider = id, usedDefault = true, registryRevision = registryRevision)
        } else AutomaticEndEvaluation(decision, configurationRevision, provider = id, registryRevision = registryRevision)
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
                if (!closed && entries[id] === entry) { entries.remove(id); revision++ }
                closed = true
            }
        }
        fun contains(domain: PolicyDomain, id: PolicyId) = entries[id]?.let { it.domain == domain && safeActive(it.active) } == true
        fun revokeOwner(owner: String) { if (entries.entries.removeIf { it.key.owner == owner }) revision++ }
        fun clear() { entries.clear(); revision++ }
        fun <P : Any> selected(domain: PolicyDomain, id: PolicyId): Entry<P>? {
            val entry = entries[id]?.takeIf { it.domain == domain && safeActive(it.active) } ?: return null
            @Suppress("UNCHECKED_CAST")
            return entry as Entry<P>
        }
        fun controller(e: Entry<ControllerPolicy>, f: ControllerFacts) = call(e, ControllerDecision.UseDefault) { e.policy.decide(f) }
        fun start(e: Entry<StartGatePolicy>, f: StartFacts) = call(e, GateDecision.Deny(GateReason.UNKNOWN)) { e.policy.decide(f) }
        fun admission(e: Entry<AdmissionGatePolicy>, f: AdmissionFacts) = call(e, GateDecision.Deny(GateReason.UNKNOWN)) { e.policy.decide(f) }
        fun automaticEnd(e: Entry<AutomaticEndPolicy>, f: AutomaticEndFacts) = call(e, AutomaticEndDecision.Wait) { e.policy.decide(f) }
        private inline fun <T> call(entry: Entry<*>, fallback: T, block: () -> T): T = try {
            if (!safeActive(entry.active)) fallback else block()
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            LOG.log(Level.WARNING, "Room policy ${entry.id} failed", error)
            fallback
        }
        private fun safeActive(active: () -> Boolean): Boolean = try { active() } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            LOG.log(Level.WARNING, "Policy owner activity check failed", error); false
        }
        companion object {
            private val LOG = Logger.getLogger(PolicyRegistry::class.java.name)
            private fun domainOf(policy: Any): PolicyDomain = when (policy) {
                is ControllerPolicy -> PolicyDomain.CONTROLLER
                is StartGatePolicy -> PolicyDomain.START_GATE
                is AdmissionGatePolicy -> PolicyDomain.ADMISSION_GATE
                is AutomaticEndPolicy -> PolicyDomain.AUTOMATIC_END
                else -> error("Unknown policy type")
            }
        }
    }

    private data class Entry<P : Any>(val domain: PolicyDomain, val id: PolicyId, val policy: P, val active: () -> Boolean)
}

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
