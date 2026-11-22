package tserver.game

data class LobbyAssignment(
    val player: PlayerId,
    val generation: MatchGeneration,
    val team: Int,
)

/** null 表示撤销控制权；代次用于阻止旧请求作用到新对局。 */
data class RoomControllerAssignment(val player: PlayerId?, val generation: MatchGeneration)

data class ControllerStartRequest(val actor: PlayerId, val generation: MatchGeneration)

/** 官方适配边界仍使用真实连接引用；跨房寻址在 runtime 完成，不把集群对象交给引擎。 */
data class ConnectionRedirectRequest(
    val target: MessageConnectionRef,
    val endpoint: tserver.room.RedirectEndpoint,
)

enum class GamePauseResult { APPLIED, WRONG_PHASE, NOT_ALLOWED, STALE, UNSUPPORTED, UNKNOWN }
data class GamePauseRequest(val actor: RoomActor, val sessionId: SessionId, val generation: MatchGeneration, val paused: Boolean)

interface RoomControl {
    /** 执行边界再次校验连接、权限、代次；UNKNOWN 不代表没有副作用。 */
    fun setGamePaused(request: GamePauseRequest): GamePauseResult = GamePauseResult.UNSUPPORTED

    /** Only actually implemented guarded operations may be advertised. */
    fun lobbyOperationSupport(): Set<LobbyOperationKind> = emptySet()

    /** True only after every native lobby write, including self moves, passes the host gate. */
    fun supportsNativeLobbyGate(): Boolean = false

    /** Entire guard is revalidated under the final game-thread roster/rules lock before any write. */
    fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)

    /** Connection incarnation and complete visible facts must still match before disconnecting. */
    fun kickGuardedPlayer(request: PlayerKickRequest, expected: LobbyWritePrecondition): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)

    /** Host request-processing boundary: send a bounded batch of deferred request notifications.
     * Network callbacks and non-blocking drains must not wait for this delivery.
     */
    fun dispatchRequestNotifications() {}

    /** Trusted host acknowledgements only; Accepted never asserts engine/client completion. */
    fun completeStartRequest(request: ControllerStartRequest, result: RoomRequestResult): RoomRequestReceipt? = null

    fun completeLobbyRequest(request: LobbyRequest, result: RoomRequestResult): RoomRequestReceipt? = null

    fun completeKickRequest(request: PlayerKickRequest, result: RoomRequestResult): RoomRequestReceipt? = null

    /** Includes parse/permission rejection and uncertain dispatch; no untyped payload API. */
    fun completeTextCommand(request: PlayerTextCommand, result: RoomRequestResult): RoomRequestReceipt? = null

    /** null may mean unsupported, outside the declared terminal-retention window, or a receipt gap. */
    fun roomRequestReceipt(id: RoomRequestId): RoomRequestReceipt? = null

    /** Bounded retained snapshots, not an unbounded lifecycle ledger. */
    fun roomRequestReceipts(): List<RoomRequestReceipt> = emptyList()

    /** Exposes admission backpressure and any unreceipted rejections, if supported. */
    fun roomRequestReceiptStats(): RoomRequestReceiptStats? = null

    /** 只有适配器实现并启用真实发送路径后才报告支持。 */
    fun supportsConnectionRedirect(): Boolean = false

    /** 不限制为战役室；runtime 决定阶段与离场策略，适配器执行前复查真实连接。 */
    fun redirectConnection(request: ConnectionRedirectRequest): tserver.room.RedirectSubmission =
        tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.UNSUPPORTED)

    /** 独立于普通断开和返厅；执行时复查代次、控制者及真实目标连接。 */
    fun kickPlayer(request: PlayerKickRequest): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)

    /** 官方管理按钮只入队，实际授权和执行由会话循环完成。 */
    fun drainKickRequests(): List<PlayerKickRequest> = emptyList()

    /** 在会话编排线程采样；未提供能力或未就绪时为 null。 */
    fun messageSnapshot(): MessageRoomSnapshot? = null

    /** 只发往显式连接，不允许退回广播；在游戏线程再次验证连接。 */
    fun sendMessage(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult =
        ChatSendResult.Rejected(ChatSendFailure.UNSUPPORTED)

    /** 非阻塞取走有界文字输入队列；具体命令解析在 runtime。 */
    fun drainTextCommands(): List<PlayerTextCommand> = emptyList()

    /** Commands plus untracked raw observations in one frozen adapter cut. Legacy command receipts stay unchanged. */
    fun drainPlayerTextInputs(): List<PlayerTextCommand> = drainTextCommands()
    /** Explicit opt-in avoids bypassing legacy RoomControl decorators that override only drainTextCommands. */
    fun supportsPlayerTextInputs(): Boolean = false

    /** 非阻塞取走官方注册完成／关闭事实；空列表不是“没有人在线”。 */
    fun drainConnectionEvents(): List<ConnectionEvent> = emptyList()

    /** 只发给指定玩家连接；目标离线或代次过期时拒绝，禁止退回广播。 */
    fun sendPrivateChat(player: PlayerId, generation: MatchGeneration, text: String): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)

    /** 仅限战役室。执行前在游戏线程再次校验身份、代次、目标及原版规则。
     * 复用官方执行器；Accepted 不是全客户端已应用的证明。不支持时不得伪装成功。
     */
    fun applyLobbyAction(request: LobbyRequest): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)

    /**
     * 取走官方网络回调收到的房主房间操作（当前只有加 AI）。
     * 与开局请求同构：回调只入队，由房间编排线程消费并在游戏线程二次校验。
     */
    fun drainLobbyRequests(): List<LobbyRequest> = emptyList()


    /**
     * Drain start requests received by the official network callback.
     * Implementations must be non-blocking; callers execute the returned requests
     * on the room/game orchestration thread.
     */
    fun drainStartRequests(): List<ControllerStartRequest> = emptyList()

    /** 在游戏线程校验目标仍在线且是远程真人，再设置协议权限并更新房间名单。
     * Accepted 后 observation 才能报告该授权；不得只修改显示用的 HOST 标记。
     */
    fun assignController(assignment: RoomControllerAssignment): OperationResult

    /** 执行前在游戏线程再次校验代次、战役室状态、连接及当前控制权，防止快照之后失效。 */
    fun startMatchAsController(request: ControllerStartRequest): OperationResult

    /** Conditional controller start. The same detached facts are tested under the final start lock. */
    fun startMatchAsController(request: ControllerStartRequest, expected: LobbyWritePrecondition): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)

    /** 服务端主动发送官方系统消息广播；不是冒用某个玩家身份发言。欢迎内容由插件决定。 */
    fun sendChat(text: String): OperationResult

    fun disconnect(player: PlayerId, generation: MatchGeneration): OperationResult

    /** 兼容已有调用；新功能使用 applyLobbyAction，具体适配时应汇入同一执行路径。 */
    fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult
}
