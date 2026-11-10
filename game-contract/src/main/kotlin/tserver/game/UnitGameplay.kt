package tserver.game

/** 全部字段来自一次游戏线程采样；引用在 resync、返厅或新局后失效。 */
data class UnitRef(val context: GameplayContext, val id: Long)

data class UnitQuery(
    val ownerSlot: Int? = null,
    val typeKey: String? = null,
    val includeDead: Boolean = false,
    val tags: Boolean = false,
    val memory: Boolean = false,
    val actions: Boolean = false,
    val limit: Int = 2048,
    val unitId: Long? = null,
    val memoryKeys: Set<String>? = null,
) {
    fun valid(): Boolean = limit in 1..16384 && (ownerSlot == null || ownerSlot >= 0) &&
        (typeKey == null || typeKey.length <= 128 && typeKey.isNotBlank()) &&
        (unitId == null || unitId >= 0) && (memoryKeys == null || memory && memoryKeys.size <= 128 &&
            memoryKeys.all { it.length <= 128 && it.isNotBlank() && it == it.lowercase(java.util.Locale.ROOT) })
}

sealed interface UnitMemoryValue {
    data class Number(val value: Double) : UnitMemoryValue
    data class Bool(val value: Boolean) : UnitMemoryValue
    data class Text(val value: String?) : UnitMemoryValue
    /** null 是有类型的空单位引用；Missing 才是缺值。 */
    data class Unit(val value: UnitRef?) : UnitMemoryValue
    data object Missing : UnitMemoryValue
    data class Unsupported(val type: String) : UnitMemoryValue
}

data class UnitView(
    val ref: UnitRef,
    val typeKey: String,
    val ownerSlot: Int?,
    val team: Int?,
    val hp: Double,
    val maxHp: Double,
    val x: Double,
    val y: Double,
    val dead: Boolean,
    /** null 表示未采样或该原版类型无自定义标签；空集合表示已采样且为空。 */
    val instanceTags: Set<String>?,
    val declaredTags: Set<String>?,
    /** null 表示未采样；已采样但无 scope 时为空。不存在的键由 get 返回 null。 */
    val memory: Map<String, UnitMemoryValue>?,
    /** 官方真实 ID（显式 c... 或自动编号）；只公开已授权、可执行的无参数 Mod action。 */
    val actionIds: List<String>?,
    val displayName: String? = null,
)

data class UnitSnapshot(val context: GameplayContext, val tick: Long, val units: List<UnitView>)

enum class UnitGameplayFailure {
    UNSUPPORTED, NOT_READY, STALE_CONTEXT, INVALID_ARGUMENT, NOT_FOUND, ACTION_UNAVAILABLE,
    LIMIT_EXCEEDED, ENGINE_FAILURE, OWNER_CLOSED, WRONG_THREAD, DUPLICATE_OPERATION, LEDGER_FULL,
    NOT_AUTHORIZED,
    BUDGET_EXCEEDED, RATE_LIMITED,
}

sealed interface UnitQueryResult {
    data class Available(val snapshot: UnitSnapshot) : UnitQueryResult
    data class Rejected(val reason: UnitGameplayFailure) : UnitQueryResult
}

data class UnitCountQuery(val typeKeys: Set<String>, val ownerSlots: Set<Int>? = null, val includeDead: Boolean = false) {
    fun valid(): Boolean = typeKeys.size in 1..64 && typeKeys.all { it.isNotBlank() && it.length <= 128 } &&
        (ownerSlots == null || ownerSlots.size <= 256 && ownerSlots.all { it >= 0 })
}
data class UnitCount(val ownerSlot: Int?, val typeKey: String, val count: Long)
data class UnitCountSnapshot(val context: GameplayContext, val tick: Long, val counts: List<UnitCount>)
sealed interface UnitCountResult {
    data class Available(val snapshot: UnitCountSnapshot) : UnitCountResult
    data class Rejected(val reason: UnitGameplayFailure) : UnitCountResult
}

/** Native ID or action:<loaded section suffix>; resolved by the core per target unit. */
data class UnitActionRequest(val target: UnitRef, val actionId: String)

/**
 * 由宿主在指定玩家的位置上生成一个 Mod 单位。typeKey 必须在宿主白名单 `gameplay.spawn_units` 内，
 * 且只能命中 Mod 自定义类型（原版内置类型不走这条入口）。
 */
data class UnitSpawnRequest(
    val ownerSlot: Int,
    val typeKey: String,
    val x: Double,
    val y: Double,
) {
    fun valid(): Boolean = ownerSlot >= 0 && typeKey.isNotBlank() && typeKey.length <= 128 &&
        x.isFinite() && y.isFinite() && kotlin.math.abs(x) <= MAX_COORDINATE && kotlin.math.abs(y) <= MAX_COORDINATE

    companion object {
        const val MAX_COORDINATE = 100_000.0
    }
}

/**
 * 受最终 game-thread guard 保护的生成请求；不得退化为仅按槽位定位的旧 UnitSpawnRequest。
 * 后端须证明当前 context、可信开局参赛身份与当前槽位目标仍一致，然后沿既有白名单锁步通道提交。
 */
data class GuardedUnitSpawnRequest(
    val expectedContext: GameplayContext,
    val expectedParticipantId: MatchParticipantId,
    val ownerSlot: Int,
    val typeKey: String,
    val x: Double,
    val y: Double,
) {
    fun valid(): Boolean = expectedContext.sessionId.value.isNotBlank() && expectedContext.sessionId.value.length <= 256 &&
        expectedContext.sessionId.value.none { it.isISOControl() } && expectedContext.generation.value >= 0 && expectedContext.epoch.value >= 0 &&
        expectedParticipantId.value.isNotBlank() && expectedParticipantId.value.length <= 256 &&
        expectedParticipantId.value.none { it.isISOControl() } && typeKey.none { it.isISOControl() } &&
        UnitSpawnRequest(ownerSlot, typeKey, x, y).valid()
}

sealed interface UnitSpawnSubmission {
    /** 已进入官方锁步队列；不保证本 tick 就出现在单位表里，需要重新采样确认。 */
    data class Queued(val context: GameplayContext, val targetTick: Long) : UnitSpawnSubmission
    /** 可能已进入官方队列；不得按拒绝退款或自动重发，需重新采样/人工核对。 */
    data class Unknown(val context: GameplayContext) : UnitSpawnSubmission
    data class Rejected(val reason: UnitGameplayFailure) : UnitSpawnSubmission
}

sealed interface UnitActionSubmission {
    /** 只证明进入官方锁步队列；没有声明效果已发生或客户端已确认。 */
    data class Queued(val context: GameplayContext, val targetTick: Long) : UnitActionSubmission
    data class Rejected(val reason: UnitGameplayFailure) : UnitActionSubmission
    /** 可能已经入队，禁止自动重试。 */
    data class Unknown(val context: GameplayContext) : UnitActionSubmission
}

interface UnitGameplay {
    /** 只读资源查询，与 readUnits 共用宿主线程/租约和查询限流；不授予资源写入。 */
    fun readPlayerResources(query: PlayerResourceQuery): PlayerResourceResult =
        PlayerResourceResult.Rejected(ResourceQueryFailure.UNSUPPORTED)

    fun readUnitResources(query: UnitResourceQuery): UnitResourceResult =
        UnitResourceResult.Rejected(ResourceQueryFailure.UNSUPPORTED)

    fun readActionRules(): UnitActionRulesResult = UnitActionRulesResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
    fun countUnits(query: UnitCountQuery): UnitCountResult = UnitCountResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
    fun readUnits(query: UnitQuery = UnitQuery()): UnitQueryResult =
        UnitQueryResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
    fun submitUnitAction(request: UnitActionRequest): UnitActionSubmission =
        UnitActionSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)

    fun spawnUnit(request: UnitSpawnRequest): UnitSpawnSubmission =
        UnitSpawnSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)

    /** 仅已装配最终上下文/参赛身份 guard 的后端返回 true；不代表白名单授予写权限。 */
    fun supportsTrackedSpawns(): Boolean = false

    /** 默认绝不转调旧 spawn；明确拒绝表示未入队，跨入队边界的超时/异常必须报告 Unknown。 */
    fun spawnGuardedUnit(request: GuardedUnitSpawnRequest): UnitSpawnSubmission =
        UnitSpawnSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)
}
