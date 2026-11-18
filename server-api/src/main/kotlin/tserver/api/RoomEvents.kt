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
     * 客户端指纹（packet 110）；仅可作客户端声明的重连线索，不能代替 authenticatedAccount，
     * 不是认证凭据：同机重装会变，改过的客户端也能伪造。AI 或旧客户端为 null。
     */
    val clientFingerprint: String? = null,
    val authenticatedAccount: AuthenticatedAccount? = null,
)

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
    ) : RoomEvent
    /** 官方全灭字段的首次采样事实，而非胜负结论；每代每参赛者最多一次，不回放。
     * tick 是采样 tick，不保证等于字段实际变化时刻；离线与 AI 参赛者也可能出现。
     */
    data class PlayerWipedOut(
        override val scope: MessageScope,
        val participant: ResultParticipant,
        val sampledTick: Long,
    ) : RoomEvent
    data class MatchFinished(
        override val scope: MessageScope,
        val number: Long,
        val source: RoomResultSource,
        val winners: List<ResultParticipant>,
        val losers: List<ResultParticipant>,
    ) : RoomEvent
    /** 结束操作已受理，不是最终采样通知；延时内也可能无法读取单位/资源。 */
    data class ReturnStarted(
        override val scope: MessageScope,
        val operationId: Long,
        val delaySeconds: Int,
    ) : RoomEvent
    /** 已确认返厅；不携带最终单位/资源帧，不能用作旧局补读入口。 */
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

    /**
     * 查询本会话已观测的有限结果事实，不回放事件、不执行后端或监听器。
     * afterSequence >= 0，limit 为 1..64。非零游标必须携带原页的 expectedSession；
     * 初次查询用默认值，后续传 page.nextAfterSequence 和 page.session。
     * 仅宿主线程且当前插件租约有效时可用；不承诺跨会话/崩溃恢复或最终单位帧。
     */
    fun matchHistory(
        afterSequence: Long = 0,
        limit: Int = 32,
        expectedSession: tserver.api.match.MatchHistorySession? = null,
    ): tserver.api.match.MatchHistoryResult =
        tserver.api.match.MatchHistoryResult.Rejected(tserver.api.match.MatchHistoryFailure.UNSUPPORTED)

    object Unsupported : PluginEvents {
        override fun subscribe(listener: RoomEventListener): Registration =
            throw UnsupportedCapabilityException(HostCapability.EVENTS)
    }
}
