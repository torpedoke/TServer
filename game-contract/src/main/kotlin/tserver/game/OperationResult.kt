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

sealed interface OperationResult {
    data object Accepted : OperationResult

    data class Rejected(val reason: RejectReason) : OperationResult
}
