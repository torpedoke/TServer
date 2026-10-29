package tserver.room

/** 首版只接受 DNS/IPv4 风格主机名；IPv6 地址语法待适配器单独验证。禁止地址中夹带路由/query。 */
data class RedirectEndpoint(val host: String, val port: Int, val query: String? = null) {
    init {
        require(host.length in 1..253 && host.split('.').all { label ->
            label.length in 1..63 && label.matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?"))
        }) { "Invalid redirect host" }
        require(port in 1..65535) { "Invalid redirect port" }
        require(query == null || query.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid redirect query" }
    }

    /** 地址编码仅由协议适配器调用；日志应使用已脱敏的 toString。 */
    fun wireAddress(): String = "$host:$port" + (query?.let { "/$it" } ?: "")
    override fun toString(): String = "$host:$port" + if (query == null) "" else "/<redacted>"
}

/** 不透明 bearer 凭据；不允许其默认字符串表现暴露给日志。 */
class HandoffToken(val value: String) {
    init { require(value.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid handoff token" } }
    override fun toString(): String = "HandoffToken(<redacted>)"
    override fun equals(other: Any?): Boolean = other is HandoffToken && value == other.value
    override fun hashCode(): Int = value.hashCode()
}

data class ConnectionState(val ref: ConnectionRef, val role: RoomRole, val gamePhase: GamePhase?) {
    init { require(role == RoomRole.GAME || gamePhase == null) }
}

sealed interface RedirectSubmission {
    /** 已交给本地网络发送路径，不证明客户端收到或目标接纳。 */
    data object Submitted : RedirectSubmission
    data class Rejected(val reason: RoomFailure) : RedirectSubmission
    /** 可能已经提交，禁止盲目重发。 */
    data object Unknown : RedirectSubmission
}

/** 宿主 SPI；具体发送必须复查当前连接，不能把 DTO 当成授权证明。 */
interface ConnectionTransport {
    val capabilities: Set<RoomCapability>
    /** null 表示未就绪/不支持；空列表仅表示本次采样没有连接。 */
    fun snapshot(): List<ConnectionState>? = null
    fun connection(ref: ConnectionRef): ConnectionState?
    fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission =
        RedirectSubmission.Rejected(RoomFailure.UNSUPPORTED)
    fun message(ref: ConnectionRef, text: String): RoomResult<Unit> = RoomResult.Rejected(RoomFailure.UNSUPPORTED)
    fun question(ref: ConnectionRef, questionId: String, text: String): RoomResult<Unit> =
        RoomResult.Rejected(RoomFailure.UNSUPPORTED)
}
