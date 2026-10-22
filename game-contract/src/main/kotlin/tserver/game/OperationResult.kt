package tserver.game

enum class RejectReason {
    UNSUPPORTED,
    INVALID_STATE,
    STALE_GENERATION,
    DESTROYED,
}

sealed interface OperationResult {
    data object Accepted : OperationResult

    data class Rejected(val reason: RejectReason) : OperationResult
}
