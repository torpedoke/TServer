package tserver.runtime.application

import tserver.api.application.ApplicationSnapshot
import tserver.api.application.OperationFailure
import tserver.api.application.OperationState
import tserver.api.application.ServerAction

/**
 * 仅由应用编排线程调用；runtime 对接 RoomHost/GameSession，不运行插件闭包。
 * execute/poll 是串行入口，超时检查不能抢占正在执行的调用；禁止在这里同步等待数据库或网络 IO。
 * 需要异步确认时返回 Pending，poll 只检查已发布结果，不阻塞、不重发操作。
 */
interface ApplicationBackend {
    /** Only reads an owner-published immutable cache. */
    fun roomDiagnostics(): tserver.api.application.RoomDiagnosticsReport = tserver.api.application.RoomDiagnosticsReport.Unsupported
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
