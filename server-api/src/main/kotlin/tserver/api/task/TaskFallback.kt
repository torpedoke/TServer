package tserver.api.task

/**
 * 显式选用的 reducer 末尾兜底，不改变 TaskDefinition 的默认语义。
 * 只处理调用者交给 handle 的事件；先匹配的业务分支仍可覆盖任何行为。
 * 错误结果、孩子关闭策略和未处理事件行为全部由调用者指定，不自动重试/补偿。
 */
class TaskFallback(
    private val effectFailure: TaskResult,
    private val timeout: TaskResult,
    private val children: ChildClosePolicy,
    private val graceMillis: Long,
    private val unhandled: TaskReducer,
) {
    init {
        require(effectFailure.kind != TaskResultKind.SUCCESS && timeout.kind != TaskResultKind.SUCCESS) {
            "Error fallback must not silently report success"
        }
        require(graceMillis in 0..86_400_000L)
    }

    fun handle(turn: TaskTurn): TaskDecision = when (turn.event) {
        is TaskEvent.EffectFailed -> TaskDecision.Finish(effectFailure, children, graceMillis)
        TaskEvent.TimedOut -> TaskDecision.Finish(timeout, children, graceMillis)
        else -> unhandled.reduce(turn)
    }
}
