package tserver.api

data class RoomMember(
    val target: MessageTarget,
    val name: String,
    val slot: Int,
    val team: Int?,
    val controller: Boolean,
    /** 本代次参赛身份；大厅尚未分配时为 null。跨重连是否稳定由宿主身份策略决定。 */
    val participantId: String? = null,
    /**
     * 客户端指纹（packet 110 的 networkClientId）。只能用作用户账号标识，
     * 不是认证凭据：同机重装会变，改过的客户端也能伪造。AI 或旧客户端为 null。
     */
    val clientFingerprint: String? = null,
) {
    /** 保持旧插件按 5 参数构造的二进制兼容（新增默认参数会改变 JVM 构造签名）。 */
    constructor(
        target: MessageTarget,
        name: String,
        slot: Int,
        team: Int?,
        controller: Boolean,
    ) : this(target, name, slot, team, controller, null)

    /** 保持只带 participantId 的 6 参数构造器（搜打撤插件第一版就是这样构造的）。 */
    constructor(
        target: MessageTarget,
        name: String,
        slot: Int,
        team: Int?,
        controller: Boolean,
        participantId: String?,
    ) : this(target, name, slot, team, controller, participantId, null)
}

enum class RoomEventOrigin { OFFICIAL_CALLBACK, SNAPSHOT_DIFF, RECONCILED_SNAPSHOT }

enum class RoomResultSource { OFFICIAL_VICTORY_ANNOUNCEMENT, INFERRED_STANDARD_ELIMINATION }
enum class RoomReturnFailure { REJECTED, TIMED_OUT, CONTEXT_CHANGED, EXECUTION_FAILED, UNKNOWN }

/** 结果参赛者可能已离线；它不是消息接收目标。 */
data class ResultParticipant(val participantId: String, val name: String, val slot: Int, val team: Int?)

/** 宿主串行发布事实，不提供官方对象；订阅注册与回调均在宿主会话线程执行。 */
sealed interface RoomEvent {
    val scope: MessageScope

    /** 已认证的新连接；IN_MATCH 只表示局内接入，不凭昵称判断它是重连。 */
    data class PlayerJoined(
        override val scope: MessageScope,
        val player: RoomMember,
        val origin: RoomEventOrigin = RoomEventOrigin.SNAPSHOT_DIFF,
        val reconnected: Boolean = false,
    ) : RoomEvent
    data class PlayerLeft(
        override val scope: MessageScope,
        val player: RoomMember,
        val origin: RoomEventOrigin = RoomEventOrigin.SNAPSHOT_DIFF,
    ) : RoomEvent
    /** number 是本会话成功开局序号，不是内部代次。 */
    data class MatchStarted(
        override val scope: MessageScope,
        val number: Long,
        /** 开局时已确认的真人参赛者快照，供插件建立业务身份映射。 */
        val players: List<RoomMember> = emptyList(),
    ) : RoomEvent {
        /** 保持旧插件按 2 参数构造的二进制兼容。 */
        constructor(scope: MessageScope, number: Long) : this(scope, number, emptyList())
    }
    data class MatchFinished(
        override val scope: MessageScope,
        val number: Long,
        val source: RoomResultSource,
        val winners: List<ResultParticipant>,
        val losers: List<ResultParticipant>,
    ) : RoomEvent
    data class ReturnStarted(
        override val scope: MessageScope,
        val operationId: Long,
        val delaySeconds: Int,
    ) : RoomEvent
    data class ReturnedToLobby(override val scope: MessageScope, val operationId: Long) : RoomEvent
    data class ReturnFailed(
        override val scope: MessageScope,
        val operationId: Long,
        val reason: RoomReturnFailure,
    ) : RoomEvent
}

/** 宿主线程短回调：不得同步等待 IO/Future；后台结果须经宿主支持的入口重新校验后提交。 */
fun interface RoomEventListener { fun onEvent(event: RoomEvent) }

interface PluginEvents {
    /** 不回放旧事件；关闭注册、插件停用或启用失败会撤销订阅。 */
    fun subscribe(listener: RoomEventListener): Registration
}
