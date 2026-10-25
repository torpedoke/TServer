package tserver.runtime.application

import tserver.api.application.ApplicationSnapshot
import tserver.api.application.OperationFailure
import tserver.api.application.OperationState
import tserver.api.application.ServerAction

/** 仅由应用编排线程调用；launcher 对接已有 RoomHost/GameSession，不运行插件闭包。 */
interface ApplicationBackend {
    fun snapshot(): ApplicationSnapshot
    fun execute(action: ServerAction): BackendExecution
}

sealed interface BackendExecution {
    data class Finished(val result: BackendResult) : BackendExecution
    data class Pending(val operation: PendingApplicationOperation) : BackendExecution
}

fun interface PendingApplicationOperation {
    /** null 表示尚未确认；不可重发已经提交的引擎调用。 */
    fun poll(): BackendResult?
}

data class BackendResult(
    val state: OperationState,
    val failure: OperationFailure? = null,
    val detail: String? = null,
) {
    init {
        require(state in setOf(OperationState.COMPLETED, OperationState.FAILED,
            OperationState.CANCELLED, OperationState.UNKNOWN))
    }
}
