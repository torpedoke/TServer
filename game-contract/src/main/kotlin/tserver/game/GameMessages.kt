package tserver.game

/** 原版标签调色板语义；具体索引仅由官方适配器映射，不使用 ordinal。 */
enum class ChatColor { DEFAULT, GREEN, RED, BLUE, YELLOW, CYAN, WHITE, BLACK, PINK, ORANGE, PURPLE, GRAY }

sealed interface MessageAppearance {
    data object Plain : MessageAppearance
    data class ServerLabel(val color: ChatColor = ChatColor.DEFAULT) : MessageAppearance
}

/** 内部可信引用。instanceId 每个适配器实例唯一，player 不因开局而改变，重连则必须更新。 */
data class MessageConnectionRef(val sessionId: SessionId, val instanceId: String, val player: PlayerId)

/** 一次真实消息接收目标采样；不含官方连接对象。 */
data class MessageRoomSnapshot(
    val sessionId: SessionId,
    val instanceId: String,
    val generation: MatchGeneration,
    val phase: EnginePhase,
    val recipients: List<MessageConnectionRef>,
)

/** 单个已校验分段。实现必须再次校验格式与连接；Submitted 不证明对端收到或显示。 */
data class ChatFrame(val text: String, val appearance: MessageAppearance = MessageAppearance.ServerLabel())

enum class ChatSendFailure { NOT_READY, STALE_TARGET, INVALID_CONTENT, UNSUPPORTED, ENGINE_FAILURE }

sealed interface ChatSendResult {
    data object Submitted : ChatSendResult
    data class Rejected(val reason: ChatSendFailure) : ChatSendResult
}
