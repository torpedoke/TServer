package tserver.api.policy

import tserver.api.HostCapability
import tserver.api.MessageScope
import tserver.api.Registration
import tserver.api.UnsupportedCapabilityException
import tserver.room.RoomRef
import java.time.Duration
import java.time.Instant

/** Source is bound by the host. A plugin cannot label an automatic action administrative. */
enum class AutomaticEndIntentSource { SELECTED_POLICY, DEFAULT_POLICY, LEGACY_AUTOMATION }
enum class AutomaticEndIntentState { REJECTED, PLANNED, PENDING, COMPLETED, FAILED, CANCELLED, STALE, UNKNOWN }
enum class AutomaticEndIntentBlocker {
    NONE, PROTECTION, EXISTING_OPERATION, FACTS_UNAVAILABLE, RETRY_BACKOFF, RETRY_EVIDENCE,
    /** The supervisor cannot take over until the admission and host work barriers are clear. */
    WORKER_BUSY,
}
enum class AutomaticEndIntentFailure {
    CAPACITY, PARAMETER_CONFLICT, OWNER_REVOKED, CONFIGURATION_CHANGED, STALE_SCOPE,
    FACTS_CHANGED, BACKEND_REJECTED, EXECUTION_FAILED, TIMED_OUT, CANCELLED, RETRY_EXHAUSTED, UNSUPPORTED_ACTION,
}

data class AutomaticEndIntentIdentity(val owner: String, val scope: MessageScope, val operationKey: String)

/** An execution attempt has its own host-issued operation id; null means no backend submission. */
data class AutomaticEndAttemptTransition(
    val state: AutomaticEndIntentState,
    val failure: AutomaticEndIntentFailure?,
    val observedAt: Instant,
)

data class AutomaticEndIntentAttempt(
    val number: Int,
    val operationId: String?,
    val attemptedAt: Instant,
    val factsRevision: Long,
    val configurationRevision: Long,
    val state: AutomaticEndIntentState,
    val failure: AutomaticEndIntentFailure?,
    val rejectionCode: String?,
    val retrySafe: Boolean,
    val transitions: List<AutomaticEndAttemptTransition>,
)

data class AutomaticEndIntentConflict(
    val id: String,
    val requestedAction: AutomaticEndAction,
    val requestedDelay: Duration,
    val observedAt: Instant,
)

/** Detached immutable snapshot. acceptedAt is absent for a refusal that never became a plan. */
data class AutomaticEndIntentReceipt(
    val id: String,
    val room: RoomRef,
    val identity: AutomaticEndIntentIdentity,
    val provider: PolicyId?,
    val source: AutomaticEndIntentSource,
    val action: AutomaticEndAction,
    val delay: Duration,
    val acceptedAt: Instant?,
    val remainingDelay: Duration,
    val factsRevision: Long,
    val configurationRevision: Long,
    val state: AutomaticEndIntentState,
    val blocker: AutomaticEndIntentBlocker,
    val failure: AutomaticEndIntentFailure?,
    val attempts: List<AutomaticEndIntentAttempt>,
    val conflicts: List<AutomaticEndIntentConflict>,
    val omittedConflictCount: Long,
    val revision: Long,
)

/** Process-local bounded history. Active and UNKNOWN records are never evicted to admit new work. */
data class AutomaticEndIntentHistory(
    val receipts: List<AutomaticEndIntentReceipt>,
    val evictedTerminalCount: Long,
    val capacityRefusalCount: Long,
)

enum class AutomaticEndIntentCancelResult { CANCELLED, NOT_FOUND, ALREADY_TERMINAL, CANNOT_CANCEL_SUBMITTED, STALE }
enum class AutomaticEndIntentRetryResult { REQUESTED, NOT_FOUND, NOT_RETRYABLE, BUDGET_EXHAUSTED, STALE }
fun interface AutomaticEndIntentListener { fun changed(receipt: AutomaticEndIntentReceipt) }

/**
 * Owner-scoped read/cancel/explicit-reevaluation capability; proposing remains in the selected policy.
 * No automatic retry is enabled by default. requestReevaluation spends a bounded host budget and still
 * requires changed relevant evidence, backoff and the original deadline. It never retries UNKNOWN.
 * Methods run on the host thread; notifications are delivered at a later host boundary, not reentrantly.
 */
interface AutomaticEndIntents {
    fun find(scope: MessageScope, operationKey: String): AutomaticEndIntentReceipt?
    fun get(id: String): AutomaticEndIntentReceipt?
    fun history(): AutomaticEndIntentHistory
    fun subscribe(listener: AutomaticEndIntentListener): Registration
    fun cancel(scope: MessageScope, operationKey: String): AutomaticEndIntentCancelResult
    fun requestReevaluation(scope: MessageScope, operationKey: String): AutomaticEndIntentRetryResult

    object Unsupported : AutomaticEndIntents {
        override fun find(scope: MessageScope, operationKey: String): AutomaticEndIntentReceipt? = unsupported()
        override fun get(id: String): AutomaticEndIntentReceipt? = unsupported()
        override fun history(): AutomaticEndIntentHistory = unsupported()
        override fun subscribe(listener: AutomaticEndIntentListener): Registration = unsupported()
        override fun cancel(scope: MessageScope, operationKey: String): AutomaticEndIntentCancelResult = unsupported()
        override fun requestReevaluation(scope: MessageScope, operationKey: String): AutomaticEndIntentRetryResult = unsupported()
        private fun <T> unsupported(): T = throw UnsupportedCapabilityException(HostCapability.AUTOMATIC_END_INTENTS)
    }
}
