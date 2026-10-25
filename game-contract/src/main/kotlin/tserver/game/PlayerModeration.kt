package tserver.game

/** 定向踢人；目标为连接身份，不是昵称、槽位或可跨重连复用的参赛身份。 */
data class PlayerKickRequest(
    val actor: RoomActor,
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val target: PlayerId,
    val reason: String = "管理员将你移出了房间。",
)

/** 官方 writeUTF 有长度限制，控制字符也不能进入客户端提示框。 */
fun validKickReason(reason: String): Boolean =
    reason.isNotBlank() && reason.length <= 256 && reason.none { it.isISOControl() }
