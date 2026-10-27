package tserver.api.match

/** 一次真实开局的标识；不随该局的重同步或连接变化而改变。 */
@JvmInline value class MatchId(val value: String)

/** 此值只用于定位，不能凭自行构造的内容取得宿主操作权限。 */
data class MatchRef(val matchId: MatchId, val sessionId: String, val generation: Long)
