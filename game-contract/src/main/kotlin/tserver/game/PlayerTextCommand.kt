package tserver.game

/** 仅由可信连接适配器创建。text 已去聊天前缀，尚未解析；不携带官方对象。 */
data class PlayerTextCommand(
    val player: PlayerId,
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val text: String,
    /** Exact received chat, including prefix/whitespace; never used as authentication. */
    val rawText: String = text,
    /** False for ordinary/native chat observations: do not parse or reply as a host command. */
    val dispatchCommand: Boolean = true,
    /** Adapter capture order; observations and commands share one frozen input cut. */
    val captureSequence: Long = 0,
    /** False is a conservative bounded-inbox history gap, not a fabricated player message. */
    val historyComplete: Boolean = true,
)
