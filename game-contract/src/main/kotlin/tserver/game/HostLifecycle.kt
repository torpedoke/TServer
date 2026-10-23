package tserver.game

interface HostLifecycle {
    /** 引擎当前阶段。这是事实，会话阶段向它对齐。 */
    fun report(): EngineReport

    /**
     * 校验并加载官方包。引擎及游戏线程准备完成后进入 READY，仍未开房。
     * 缺少 `game-lib.jar` 或 `assets/` 时拒绝，阶段保持 [EnginePhase.ABSENT]。
     */
    fun load(): OperationResult

    /**
     * 用官方网络创建战役室。成功后阶段为 [EnginePhase.LOBBY]。
     * 不开始对局。
     */
    fun openLobby(): OperationResult

    /** 从战役室开始对局。当前切片不实现，调用应拒绝。 */
    fun startMatch(): OperationResult

    /** 对局结束后回到战役室。当前切片不实现，调用应拒绝。 */
    fun returnToLobby(): OperationResult

    /**
     * 断开连接并释放引擎。可以重复调用。
     * 完成后阶段为 [EnginePhase.DESTROYED]，未完成的操作必须得到明确结果。
     */
    fun destroy(): OperationResult
}
