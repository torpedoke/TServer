package tserver.api.gameplay

/**
 * 一次可关联的单位生成意图。context 与 expectedParticipantId 必须来自宿主可信的当前比赛事实，
 * 不能从 ownerSlot、姓名、连接 ID 或客户端指纹猜测参赛身份。
 * sessionId/participantId 最多 256 个 code unit，typeKey 最多 128 个，均不允许 ISO 控制字符。
 * 坐标必须有限且绝对值不超过 100000；ownerSlot 的实际容量上限由后端最终验证。
 */
data class TrackedUnitSpawnRequest(
    val context: GameplayContext,
    val expectedParticipantId: String,
    val ownerSlot: Int,
    val typeKey: String,
    val x: Double,
    val y: Double,
) {
    fun valid(): Boolean = context.sessionId.isNotBlank() && context.sessionId.length <= 256 &&
        context.sessionId.none { it.isISOControl() } && context.generation >= 0 && context.epoch >= 0 &&
        expectedParticipantId.isNotBlank() && expectedParticipantId.length <= 256 && expectedParticipantId.none { it.isISOControl() } &&
        ownerSlot >= 0 && typeKey.isNotBlank() && typeKey.length <= 128 && typeKey.none { it.isISOControl() } &&
        x.isFinite() && y.isFinite() && kotlin.math.abs(x) <= 100_000.0 && kotlin.math.abs(y) <= 100_000.0
}

/** 宿主发放的不透明 ID；只能由发起操作的同一插件租约查询，不是跨重启的持久凭据。 */
data class TrackedSpawnId(val value: String)

/** 入口/查询拒绝；不表示任何已有 operation 的执行结果发生变化。 */
enum class TrackedSpawnFailure { UNSUPPORTED, OWNER_CLOSED, WRONG_THREAD, INVALID_ARGUMENT, KEY_CONFLICT, LEDGER_FULL }

enum class TrackedSpawnUncertainty {
    /** 已登记，尚在同步调用提交路径；重入查询不触发第二次提交。 */
    SUBMISSION_IN_PROGRESS,
    BACKEND_UNKNOWN,
    /** 后端调用可能已入队，异常不能推断为没有副作用。 */
    BACKEND_EXCEPTION,
    /** 后端返回了上下文不符、非法 tick 等不可信回执；不能按明确拒绝处理。 */
    INVALID_BACKEND_RECEIPT,
}

sealed interface TrackedSpawnOutcome {
    /** 仅证明进入 lockstep 队列；targetTick 不是生效 tick，不是客户端或效果 ACK。 */
    data class Queued(val context: GameplayContext, val targetTick: Long) : TrackedSpawnOutcome

    /** 宿主/后端确认本次没有入队；该 key 仍保留，重试同 key 不会再次调用后端。 */
    data class Rejected(val reason: UnitGameplayFailure) : TrackedSpawnOutcome

    /**
     * 保留请求上下文及不确定原因。reportedContext 在可安全复制的格式/长度范围内保留后端回执，
     * reportedTargetTick 记录原始 tick；这些字段不代表已获确认，更不能据此退款或自动重发。
     */
    data class Unknown(
        val context: GameplayContext,
        val reason: TrackedSpawnUncertainty,
        val reportedContext: GameplayContext? = null,
        val reportedTargetTick: Long? = null,
    ) : TrackedSpawnOutcome
}

/** 不可变的单次账本快照；后续查询可以从提交中更新为最终入队/拒绝/未知证据。 */
data class TrackedSpawnOperation(
    val id: TrackedSpawnId,
    /** 可能含业务私有信息；只随本租约的提交/查询返回，不应用作公共日志或诊断字段。 */
    val operationKey: String,
    val request: TrackedUnitSpawnRequest,
    val outcome: TrackedSpawnOutcome,
)

sealed interface TrackedSpawnSubmission {
    /** 只表示已登记；包括明确未执行的 Rejected，调用方必须检查 operation.outcome。 */
    data class Recorded(val operation: TrackedSpawnOperation, val duplicate: Boolean = false) : TrackedSpawnSubmission
    /** 没有为这次调用登记新的操作；KEY_CONFLICT 不修改既有证据。 */
    data class Rejected(val reason: TrackedSpawnFailure) : TrackedSpawnSubmission
}

sealed interface TrackedSpawnLookup {
    data class Found(val operation: TrackedSpawnOperation) : TrackedSpawnLookup
    /** 只说明本租约没有该 ID，不能当作“没有生成过”的证明。 */
    data object Missing : TrackedSpawnLookup
    data class Rejected(val reason: TrackedSpawnFailure) : TrackedSpawnLookup
}
