package tserver.game

/** 对局代次内也可能因 quick resync/存档重载推进；所有单位引用和写操作必须绑定。 */
@JvmInline
value class SimulationEpoch(val value: Long)

data class GameplayContext(
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val epoch: SimulationEpoch,
)

/** 内容身份声明本身不构成授权；校验证据必须由宿主提供并绑定当前上下文。 */
data class ModCapabilityGrant(
    val capabilityId: String,
    val modId: String,
    val protocolVersion: Int,
    val contentDigest: String,
) {
    init {
        require(capabilityId.isNotBlank() && modId.isNotBlank() && protocolVersion > 0 &&
            contentDigest.matches(Regex("[0-9a-f]{64}"))) { "Mod 能力声明不完整" }
    }
}

data class GameplayOperationRequest(
    val context: GameplayContext,
    val operationId: String,
    val actor: RoomActor,
    val grant: ModCapabilityGrant,
) {
    init {
        require(operationId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))) { "operationId 格式无效" }
    }
}

sealed interface GameplayOperationState {
    data class Submitted(val operationId: String, val targetTick: Long) : GameplayOperationState
    data class EffectObserved(val operationId: String, val tick: Long) : GameplayOperationState
    data class Rejected(val operationId: String, val reason: String) : GameplayOperationState
    /** 重载、超时、崩溃或缺口之后不能重发；先按 operationId 对账。 */
    data class Unknown(val operationId: String, val reason: UnknownReason) : GameplayOperationState

    enum class UnknownReason { RELOADED, TIMED_OUT, RECEIPT_GAP, ENGINE_STOPPED }
}

/** 权限、授予和上下文校验之后才能进入具体 Mod action 的编码器。 */
fun interface GameplayOperationAuthorizer {
    fun authorize(request: GameplayOperationRequest): RejectReason?
}

class GameplayOperationGate(
    private val context: () -> GameplayContext,
    private val authorizer: GameplayOperationAuthorizer,
    /** 宿主登记的内容和协议证据；默认关闭，不能由请求者自报已验证。 */
    private val verifiedGrant: (GameplayContext, String) -> ModCapabilityGrant? = { _, _ -> null },
) {
    fun validate(request: GameplayOperationRequest): RejectReason? {
        val current = context()
        if (request.context != current) return RejectReason.STALE_GENERATION
        if (verifiedGrant(current, request.grant.capabilityId) != request.grant) return RejectReason.NOT_AUTHORIZED
        return authorizer.authorize(request)
    }
}
