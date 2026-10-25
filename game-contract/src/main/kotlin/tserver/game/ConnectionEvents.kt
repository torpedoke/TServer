package tserver.game

/** 官方回调产生的连接事实；不含官方连接对象，也不推断投降或胜负。 */
data class ConnectionEvent(
    val sessionId: SessionId,
    val instanceId: String,
    val player: PlayerId,
    val kind: Kind,
    val generationAtCallback: MatchGeneration,
    /** null 为首次注册；非空仅是官方重连提示，不作为身份关联依据。 */
    val previousName: String? = null,
) {
    enum class Kind { REGISTERED, CLOSED }
}
