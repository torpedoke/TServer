package tserver.api

/** API 10: queue admission is distinct from execution and from client acknowledgement. */
enum class AutomationOperationKind { SET_TEAM, MOVE_PLAYER, UPDATE_SETTINGS, START, RETURN_TO_LOBBY, PAUSE, RESUME }
enum class AutomationExecutionState {
    /** Engine result and a subsequent authoritative lobby observation agree. Not a client ACK. */
    CONFIRMED,
    /** Accepted by the lifecycle executor; a protected return plan may still be waiting.
     * Use subsequent phase/lifecycle facts for completion, not this state alone. */
    SUBMITTED,
    /** No execution of this request started. */
    REJECTED,
    /** Execution may have started or its effect could not be confirmed. Never blindly retry. */
    UNKNOWN,
}

data class AutomationExecutionResult(
    val sequence: Long,
    val boundary: Long,
    val scope: MessageScope,
    val kind: AutomationOperationKind,
    val state: AutomationExecutionState,
    /** Stable machine code, no player names, exception bodies or engine objects. */
    val code: String,
)

/** Detached ordered receipts; a bounded legacy backlog explicitly reports evicted entries. */
class AutomationExecutionBatch(
    results: List<AutomationExecutionResult> = emptyList(),
    val droppedThroughSequence: Long? = null,
    val supported: Boolean = true,
) {
    val results: List<AutomationExecutionResult> = java.util.Collections.unmodifiableList(ArrayList(results))
}
