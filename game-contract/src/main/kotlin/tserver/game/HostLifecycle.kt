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

    /**
     * 可信服务端从战役室请求开局；玩家使用 RoomControl.startMatchAsController 鉴权入口。
     * Accepted 表示请求受理，实际地图加载及 IN_MATCH 阶段以 report 为准。
     * 不支持的实现明确拒绝。
     */
    fun startMatch(): OperationResult

    /**
     * Conditional start for a StartGate decision. The adapter must compare this detached lobby
     * precondition with the authoritative roster and rules at the final game-thread boundary.
     * Implementations without that boundary reject without starting.
     */
    fun startMatch(expected: LobbyWritePrecondition): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)

    /**
     * 请求在 delaySeconds 秒后返回战役室（0–3600）；0 表示下一次官方更新立即处理。
     * Accepted 只表示请求被接收，完成须以 report 为准。
     * 完成时报告 LOBBY，并推进 generation，使上局引用及排队请求失效。
     * 不支持时明确拒绝；适配器负责官方线程调度、清理和客户端返厅。
     */
    fun returnToLobby(delaySeconds: Int = 0): OperationResult

    /** 会话循环驱动已接收的异步结束操作；不重发请求，异常代表结果不确定。 */
    fun pollLifecycle() {}

    /**
     * 断开连接并释放引擎。可以重复调用。
     * 完成后阶段为 [EnginePhase.DESTROYED]，未完成的操作必须得到明确结果。
     * Accepted 必须表示资源已释放；Rejected 后允许重复调用继续清理。
     * DESTROYED 本身只说明不可继续使用，不足以证明资源释放成功。
     */
    fun destroy(): OperationResult
}
