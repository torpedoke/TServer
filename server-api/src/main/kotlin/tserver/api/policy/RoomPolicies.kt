package tserver.api.policy

import tserver.api.HostCapability
import tserver.api.MessageScope
import tserver.api.Registration
import tserver.api.UnsupportedCapabilityException
import tserver.api.RoomResultSource
import tserver.api.room.ConnectionView
import tserver.api.room.RoomViewSnapshot
import tserver.room.GamePhase
import tserver.room.RoomRef
import tserver.room.RoomSampleQuality
import java.time.Duration
import java.time.Instant

/** Policy domains have deliberately different merge rules; lobby gates are deny-first conjunctions. */
enum class PolicyDomain { CONTROLLER, START_GATE, ADMISSION_GATE, AUTOMATIC_END, LOBBY_ACTION_GATE }

/** Host-created id; a plugin supplies only the local name during registration. */
data class PolicyId(val owner: String, val name: String) {
    init {
        require(owner.matches(ID)) { "Invalid policy owner" }
        require(name.matches(ID)) { "Invalid policy name" }
    }

    override fun toString(): String = "$owner:$name"

    private companion object {
        val ID = Regex("[a-z][a-z0-9]*(?:[._-][a-z0-9]+)*")
    }
}

/** Explicit room configuration selection; omission means the host default. */
data class PolicySelection(
    val controller: PolicyId? = null,
    val automaticEnd: PolicyId? = null,
    val startGates: Set<PolicyId> = emptySet(),
    val admissionGates: Set<PolicyId> = emptySet(),
) {
    init {
        require(startGates.size <= 64 && admissionGates.size <= 64) { "Too many policy selections" }
    }
}

interface PluginPolicies {
    fun registerController(name: String, policy: ControllerPolicy): Registration
    fun registerStartGate(name: String, policy: StartGatePolicy): Registration
    fun registerAdmissionGate(name: String, policy: AdmissionGatePolicy): Registration
    fun registerAutomaticEnd(name: String, policy: AutomaticEndPolicy): Registration

    /** Registration alone does not select a gate. Old hosts explicitly report unsupported. */
    fun registerLobbyActionGate(name: String, policy: LobbyActionGatePolicy): Registration =
        throw UnsupportedCapabilityException(HostCapability.POLICIES)

    object Unsupported : PluginPolicies {
        override fun registerController(name: String, policy: ControllerPolicy): Registration = unsupported()
        override fun registerStartGate(name: String, policy: StartGatePolicy): Registration = unsupported()
        override fun registerAdmissionGate(name: String, policy: AdmissionGatePolicy): Registration = unsupported()
        override fun registerAutomaticEnd(name: String, policy: AutomaticEndPolicy): Registration = unsupported()

        private fun unsupported(): Registration = throw UnsupportedCapabilityException(HostCapability.POLICIES)
    }
}

data class ControllerFacts(
    val room: RoomRef,
    val scope: MessageScope,
    val revision: Long,
    val connections: List<ConnectionView>,
    val currentController: String?,
)

sealed interface ControllerDecision {
    data class Assign(val playerId: String) : ControllerDecision
    data object NoController : ControllerDecision
    data object UseDefault : ControllerDecision
}

fun interface ControllerPolicy { fun decide(facts: ControllerFacts): ControllerDecision }

data class StartFacts(
    val room: RoomRef,
    val scope: MessageScope,
    val revision: Long,
    val phase: GamePhase,
    val view: RoomViewSnapshot,
) {
    /** Successful direct backend sampling is a prerequisite to invoking this callback. */
    val sampleQuality: RoomSampleQuality get() = RoomSampleQuality.FRESH
    val source: PolicyFactSource get() = PolicyFactSource.BACKEND_SNAPSHOT
    val factsRevision: Long get() = view.revision
    val configurationRevision: Long get() = revision
}

enum class PolicyFactSource { BACKEND_SNAPSHOT }

sealed interface GateDecision {
    data object Allow : GateDecision
    data class Deny(val reason: GateReason) : GateDecision
}

enum class GateReason { POLICY, NOT_READY, FACTS_UNAVAILABLE, CAPACITY, MOD_SYNC, UNKNOWN }
typealias StartGateDecision = GateDecision
fun interface StartGatePolicy { fun decide(facts: StartFacts): StartGateDecision }

data class AdmissionFacts(
    val room: RoomRef,
    val scope: MessageScope,
    val revision: Long,
    val view: RoomViewSnapshot,
    /** Legacy field: empty for a room-wide gate. Applicants are in ConnectionAdmissionFacts. */
    val requestedConnections: List<ConnectionView>,
)

typealias AdmissionGateDecision = GateDecision
fun interface AdmissionGatePolicy { fun decide(facts: AdmissionFacts): AdmissionGateDecision }

enum class AutomaticEndAction {
    RETURN_TO_LOBBY, CLOSE_ROOM, RESTART_ROOM,
    /** End this match and replace its supervised room worker. Only propose after business recovery data is safe. */
    RECYCLE_WORKER,
}

data class AutomaticEndFacts(
    val room: RoomRef,
    val scope: MessageScope,
    /** Revision of this immutable fact sample, independent of configuration. */
    val revision: Long,
    val phase: GamePhase,
    val sampleQuality: RoomSampleQuality,
    val players: List<ConnectionView>,
    val currentOperation: AutomaticEndOperation?,
    val resultSource: RoomResultSource? = null,
    val recordedResult: RecordedMatchResult? = null,
    /** Effective continuous empty time; applicable protection pauses, rather than resets, accumulation. */
    val emptyDuration: Duration = Duration.ZERO,
    /** Backend-confirmed start; null when no authoritative start evidence is available. Display only. */
    val matchStartedAt: Instant? = null,
    /** Monotonic elapsed time from the same confirmed start. Never compute deadlines from wall time. */
    val matchElapsed: Duration? = null,
    /** Backend-confirmed logical match identity, not a connection or execution authorization. */
    val matchId: String? = null,
    val configurationRevision: Long = 0,
    val protections: List<AutomaticEndProtection> = emptyList(),
    /** Raw observed empty interval, including protected time. Unknown gaps restart this evidence. */
    val continuousEmptyDuration: Duration = Duration.ZERO,
    /** Host-supported actions for this room assembly. Availability and authority are checked again at execution. */
    val supportedActions: Set<AutomaticEndAction> = setOf(
        AutomaticEndAction.RETURN_TO_LOBBY, AutomaticEndAction.CLOSE_ROOM, AutomaticEndAction.RESTART_ROOM,
    ),
)

data class RecordedMatchResult(
    val source: RoomResultSource,
    val winners: List<String>,
    val losers: List<String>,
)

enum class AutomaticEndOperationState { PENDING, COMPLETED, FAILED, UNKNOWN }

/** Host operation identity and actual acceptance time; a plugin business key is not the operation ID. */
data class AutomaticEndOperation(
    val key: String,
    val submittedAt: Instant,
    val state: AutomaticEndOperationState = AutomaticEndOperationState.PENDING,
    val remainingDelay: Duration = Duration.ZERO,
)

sealed interface AutomaticEndDecision {
    data object Wait : AutomaticEndDecision
    data object UseDefault : AutomaticEndDecision
    data class Propose(
        val action: AutomaticEndAction,
        val delay: Duration = Duration.ZERO,
        val operationKey: String,
    ) : AutomaticEndDecision {
        init {
            require(!delay.isNegative && delay <= Duration.ofHours(1)) { "Invalid automatic-end delay" }
            require(operationKey.matches(OPERATION_KEY)) { "Invalid automatic-end operation key" }
        }

        private companion object {
            val OPERATION_KEY = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
        }
    }
}

fun interface AutomaticEndPolicy { fun decide(facts: AutomaticEndFacts): AutomaticEndDecision }

enum class AutomaticEndProtectionKind {
    /** All automatic disposal of this match, including custom/time-limit return, close and restart. */
    MATCH_DISPOSAL,
    /** Automatic disposal while fresh connection facts show no online remote humans. */
    EMPTY_ROOM,
    /** Reserved for Supervisor/allocator integration; acquisition is currently unsupported. */
    ORDINARY_RECLAIM,
}

data class AutomaticEndProtectionRequest(
    val scope: MessageScope,
    val kind: AutomaticEndProtectionKind,
    val reasonCode: String,
    val requestId: String,
    val requestedFor: Duration,
) {
    init {
        require(!requestedFor.isNegative && !requestedFor.isZero) { "Protection duration must be positive" }
        require(requestedFor <= Duration.ofHours(1)) { "Protection duration exceeds host policy limit" }
        require(reasonCode.matches(TOKEN)) { "Invalid protection reason code" }
        require(requestId.matches(TOKEN)) { "Invalid protection request id" }
    }

    private companion object {
        val TOKEN = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
    }
}

data class AutomaticEndProtection(
    val owner: PolicyId,
    val scope: MessageScope,
    val kind: AutomaticEndProtectionKind,
    val reasonCode: String,
    val requestId: String,
    val issuedAt: Instant,
    val deadline: Instant,
)

interface AutomaticEndProtectionRegistry {
    fun acquire(request: AutomaticEndProtectionRequest): ProtectionLease

    object Unsupported : AutomaticEndProtectionRegistry {
        override fun acquire(request: AutomaticEndProtectionRequest): ProtectionLease =
            throw UnsupportedCapabilityException(HostCapability.AUTOMATIC_END_PROTECTION)
    }
}

interface ProtectionLease : AutoCloseable {
    val protection: AutomaticEndProtection
    override fun close()
}
