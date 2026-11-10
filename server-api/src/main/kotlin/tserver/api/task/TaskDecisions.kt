package tserver.api.task

import tserver.api.io.IoValue

/** 只组装决定，不执行副作用、不自动重试，也不选择任务结束或孩子关闭策略。 */
object TaskDecisions {
    /**
     * 进入新步骤并安排一个延后执行的 effect；即使 phase 同名也换代，旧步骤回调失效。
     * effect 的键/输入可独立于 phase/state；省略时只是使用同名/同值的便利写法。
     * 参数合法性、配额与执行仍由既有任务运行时校验。
     */
    @JvmStatic @JvmOverloads
    fun enterWithEffect(
        phase: String,
        state: IoValue,
        effectKey: String = phase,
        effectValue: IoValue = state,
    ): TaskDecision.Goto = TaskDecision.Goto(phase, state, listOf(TaskCommand.Effect(effectKey, effectValue)))

    /**
     * 进入新步骤并安排一次 timer；不自动执行任何 effect，也不决定 Timer 到达后的跳转。
     * timerKey 显式指定，避免隐藏键与业务的其它定时器冲突；timerValue 不默认携带整个状态。
     * 即使 phase 同名也换代；若需要保留本步骤的其它结果，应直接使用 Stay + After。
     */
    @JvmStatic @JvmOverloads
    fun enterWithTimer(
        phase: String,
        state: IoValue,
        timerKey: String,
        delayMillis: Long,
        timerValue: IoValue = IoValue.Null,
    ): TaskDecision.Goto = TaskDecision.Goto(phase, state, listOf(TaskCommand.After(timerKey, delayMillis, timerValue)))
}
