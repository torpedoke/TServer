package tserver.game

/** 仅由可信连接适配器创建。text 已去聊天前缀，尚未解析；不携带官方对象。 */
data class PlayerTextCommand(
    val player: PlayerId,
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val text: String,
)
