package tserver.game

/** 拒绝原因 枚举 */
enum class RejectReason {
    UNSUPPORTED,
    INVALID_STATE,
    STALE_GENERATION,
    DESTROYED,
    INVALID_CONFIGURATION,
    LOAD_FAILED,
    RELEASE_FAILED,
    OPEN_FAILED,
    NOT_AUTHORIZED,
    INVALID_ARGUMENT,
}

/**
 * Stable machine-readable failure codes for operation diagnostics.
 *
 * This is intentionally separate from [RejectReason]: existing callers commonly exhaustively
 * match the legacy reason enum, while new diagnostic detail can evolve without forcing them to
 * handle every new failure category.
 */
enum class OperationFailureCode {
    NO_FREE_SLOTS,
    HANDSHAKES_PENDING,
    MAP_NOT_SELECTED,
    MAP_SOURCE_UNAVAILABLE,
    MAP_TYPE_UNSUPPORTED,
    MAP_CAPACITY_MISMATCH,
    ALREADY_STARTING,
    POLICY_DENIED,
    ENGINE_START_REJECTED,
    START_LOAD_FAILED,
    START_EXECUTION_UNCERTAIN,
    START_FAILED_REBUILD_REQUIRED,
    ENGINE_OPERATION_UNCONFIRMED,
    MOD_SYNC_PENDING,
    FACTS_UNAVAILABLE,
    STALE_FACTS,
    WRONG_PHASE,
}

/**
 * Structured context for a rejected operation.
 *
 * [layer] names the boundary that rejected the operation (for example, `session`, `engine`,
 * `map`, or `admission`). [context] must contain privacy-safe scalar values only.
 */
class OperationRejectionDetail(
    val code: OperationFailureCode,
    val layer: String,
    context: Map<String, String> = emptyMap(),
) {
    /** Detached snapshot, even when the caller bypasses the factory. */
    val context: Map<String, String> = java.util.Collections.unmodifiableMap(LinkedHashMap(context))

    override fun equals(other: Any?): Boolean =
        other is OperationRejectionDetail && code == other.code && layer == other.layer && context == other.context

    override fun hashCode(): Int {
        var result = code.hashCode()
        result = 31 * result + layer.hashCode()
        result = 31 * result + context.hashCode()
        return result
    }

    override fun toString(): String = "OperationRejectionDetail(code=$code, layer=$layer, context=$context)"
}

/** Compatibility factory; construction itself already snapshots and freezes the context. */
fun operationRejectionDetail(
    code: OperationFailureCode,
    layer: String,
    context: Map<String, String> = emptyMap(),
): OperationRejectionDetail = OperationRejectionDetail(code, layer, context)

/**
 * Set to `"true"` only when the rejecting layer has positive evidence that no engine/client
 * execution started. It allows a legacy uncertain reason to become a definite room-request
 * rejection without treating a diagnostic code alone as proof.
 */
const val EXECUTION_NOT_STARTED: String = "executionNotStarted"

sealed interface OperationResult {
    data object Accepted : OperationResult

    data class Rejected(
        val reason: RejectReason,
        val detail: OperationRejectionDetail? = null,
    ) : OperationResult
}
