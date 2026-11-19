package tserver.api.policy

import tserver.api.HostCapability
import tserver.api.UnsupportedCapabilityException
import tserver.api.MessageScope
import tserver.api.Registration
import tserver.api.io.CancellationSignal
import tserver.room.ConnectionRef
import tserver.room.GamePhase
import tserver.room.RoomRef
import tserver.room.RoomSampleQuality
import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.LinkedHashSet

/** Independent request selection: room-wide admission gates remain a separate prerequisite. */
class ConnectionAdmissionSelection(policies: Set<PolicyId> = emptySet()) {
    /** Defensive snapshot: neither the caller nor a cast to MutableSet can change selection. */
    val policies: Set<PolicyId> = Collections.unmodifiableSet(LinkedHashSet(policies))
    init { require(this.policies.size <= 64) { "Too many connection admission policies" } }
    operator fun component1(): Set<PolicyId> = policies
    fun copy(policies: Set<PolicyId> = this.policies): ConnectionAdmissionSelection = ConnectionAdmissionSelection(policies)
    override fun equals(other: Any?): Boolean = other is ConnectionAdmissionSelection && policies == other.policies
    override fun hashCode(): Int = policies.hashCode()
    override fun toString(): String = "ConnectionAdmissionSelection(policies=$policies)"
}

enum class ConnectionAdmissionStage { RESERVE, DIRECT, CLAIM, FINAL_REGISTER }

/** Host-issued opaque correlation for one admission attempt across its policy stages. */
data class ConnectionAdmissionAttemptId(val value: String) {
    init { require(value.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}"))) { "Invalid connection admission attempt id" } }
}

/** A connection id, name, fingerprint or IP address is not an authenticated account. */
enum class AdmissionIdentityTrust { UNKNOWN, CLIENT_DECLARED, HOST_OBSERVED, AUTHENTICATED }
data class AdmissionIdentity(
    val declaredName: String? = null,
    val declaredFingerprint: String? = null,
    val observedAddress: String? = null,
    val verifiedSubject: String? = null,
    val trust: AdmissionIdentityTrust = AdmissionIdentityTrust.UNKNOWN,
) {
    init {
        require(listOf(declaredName, declaredFingerprint, observedAddress, verifiedSubject).all { it == null || it.length <= 512 })
        require((verifiedSubject != null) == (trust == AdmissionIdentityTrust.AUTHENTICATED)) {
            "Only host-authenticated identity may carry a verified subject"
        }
    }
}

/** Host-created immutable request facts, never the roster of already admitted players. */
data class ConnectionAdmissionFacts(
    /** Stage-local request evidence retained for existing consumers. */
    val requestId: String,
    val target: RoomRef,
    val source: ConnectionRef?,
    val connection: ConnectionRef?,
    val stage: ConnectionAdmissionStage,
    val requestedSeats: Int,
    val identity: AdmissionIdentity,
    val scope: MessageScope,
    val phase: GamePhase?,
    val sampleQuality: RoomSampleQuality,
    val factsRevision: Long,
    val configurationRevision: Long,
    /** Display only; enforcement uses the first acceptance's monotonic deadline. */
    val deadline: Instant,
    val remaining: Duration,
    val sampleRemaining: Duration,
    /** Stable for DIRECT/CLAIM and its FINAL_REGISTER stage. RESERVE is a separate attempt. */
    val attemptId: ConnectionAdmissionAttemptId = ConnectionAdmissionAttemptId(requestId),
)

enum class ConnectionAdmissionReason {
    POLICY, IDENTITY_UNAVAILABLE, FACTS_UNAVAILABLE, NOT_READY, CAPACITY, UNSUPPORTED,
    QUEUE_FULL, EXPIRED, CANCELLED, STALE, PROVIDER_UNAVAILABLE, HANDLER_FAILED, CONFLICT,
}
sealed interface ConnectionAdmissionDecision {
    /** Policy evidence only: does not reserve capacity, claim a token, or prove ADMITTED. */
    data object Allow : ConnectionAdmissionDecision
    data class Deny(val reason: ConnectionAdmissionReason) : ConnectionAdmissionDecision
}

/** A successful RESERVE is GRANTED. ADMITTED is emitted only after the client registration commits. */
enum class ConnectionAdmissionOutcomeState { GRANTED, ADMITTED, DENIED, EXPIRED, CANCELLED, STALE, UNKNOWN }

/** Host-thread terminal fact. It contains no client name, fingerprint, address or authenticated subject. */
data class ConnectionAdmissionOutcome(
    val attemptId: ConnectionAdmissionAttemptId,
    val target: RoomRef,
    val source: ConnectionRef?,
    val connection: ConnectionRef?,
    val scope: MessageScope?,
    val stage: ConnectionAdmissionStage,
    val state: ConnectionAdmissionOutcomeState,
    val reason: ConnectionAdmissionReason? = null,
)

/** Optional per-provider outcome consumer. Delivery is bounded and occurs at a later host boundary. */
fun interface ConnectionAdmissionOutcomeListener {
    fun onOutcome(outcome: ConnectionAdmissionOutcome)
}
interface ConnectionAdmissionCompletion {
    val cancellation: CancellationSignal
    /** Host-thread only; queues evidence for a later boundary. False for stale/duplicate/late calls. */
    fun complete(decision: ConnectionAdmissionDecision): Boolean
}
fun interface ConnectionAdmissionPolicy {
    /** Return promptly. Use PluginIo and its host-thread result callback for external checks. */
    fun evaluate(facts: ConnectionAdmissionFacts, completion: ConnectionAdmissionCompletion)
}
interface PluginConnectionAdmission {
    /** True only for a host capability backed by deferred registration; not a per-request Allow. */
    val supported: Boolean get() = true
    fun register(name: String, policy: ConnectionAdmissionPolicy): Registration
    /** Registers the same provider and an optional host-thread terminal observer. */
    fun register(
        name: String,
        policy: ConnectionAdmissionPolicy,
        outcomes: ConnectionAdmissionOutcomeListener,
    ): Registration = throw UnsupportedCapabilityException(HostCapability.CONNECTION_ADMISSION)
    object Unsupported : PluginConnectionAdmission {
        override val supported: Boolean get() = false
        override fun register(name: String, policy: ConnectionAdmissionPolicy): Registration =
            throw UnsupportedCapabilityException(HostCapability.CONNECTION_ADMISSION)
    }
}
