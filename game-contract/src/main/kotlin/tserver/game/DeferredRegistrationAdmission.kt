package tserver.game

import tserver.room.ConnectionId

/** Immutable host-observed input; names/fingerprints are client assertions, not authentication. */
data class RegistrationAttempt(
    val connection: ConnectionId,
    val query: String?,
    val claimedName: String?,
    val clientFingerprint: String?,
    val observedRemoteAddress: String?,
)

sealed interface DeferredRegistrationDecision {
    data object Pending : DeferredRegistrationDecision
    data object Allow : DeferredRegistrationDecision
    data class Deny(val reason: String) : DeferredRegistrationDecision
}

/** Every method is bounded/thread-safe: local atomic state only, no plugin closure, IO or wait. */
interface DeferredRegistrationTicket {
    fun poll(): DeferredRegistrationDecision
    /** Rechecks Allow, scope, identity, fixed deadline and disconnect/revocation validity. */
    fun validateAllow(): Boolean
    /** Idempotently invalidates this request; does not authorize kicking an admitted player. */
    fun cancel()
}

/** Optional protocol suspension capability; the old synchronous registration contract is unchanged. */
interface DeferredRegistrationAdmission : RegistrationAdmission {
    /** Network-thread entry: bounded copy/enqueue only; backend handles duplicate packets. */
    fun enqueue(attempt: RegistrationAttempt): DeferredRegistrationTicket
}
