package tserver.api.gameplay

/**
 * 对局单位读写 API（插件侧 DTO）。
 *
 * 这些类型是宿主契约的独立镜像：插件只依赖 server-api，不依赖引擎契约模块。
 * 所有值都是一次采样的不可变副本，不含任何引擎对象，也不含连接凭据。
 *
 * 授权模型：
 * - 普通插件被视为可信的同 JVM 代码，通过 [PluginGameplay] 提交的写入由宿主记为
 *   Server 来源，不需要、也不接受插件自报的 Mod 能力声明。
 * - 具体 Mod action 是否允许，只由宿主配置（如 `gameplay.unit_actions=<typeKey>/<actionId>,...`）
 *   决定。插件无法自行启用写能力，只能查询宿主已启用的子集。
 * - 白名单为空时读取仍可用，但 `UnitView.actionIds` 只反映当时可用副本，通常为空；
 *   `submit` 返回 [UnitGameplayFailure.NOT_AUTHORIZED]。
 */

/** 一次模拟上下文：会话 + 对局代次 + 模拟纪元。引用在 resync、返厅或新局后失效。 */
data class GameplayContext(
    val sessionId: String,
    val generation: Long,
    val epoch: Long,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId 不能为空" }
        require(generation >= 0) { "generation 不能为负" }
        require(epoch >= 0) { "epoch 不能为负" }
    }
}

/** 单位引用；只在与其 [GameplayContext] 完全一致的当前对局内可用。 */
data class UnitRef(val context: GameplayContext, val id: Long)

/**
 * 读查询。[limit] 有界，超过上限的请求被拒绝而不是静默截断。
 * [unitId] 仅展开指定单位；[memoryKeys] 为 null 时读取全部、空集合不读取值，
 * 非空集合最多 128 个小写键（每键最多 128 个 code unit），并要求 [memory] 为 true。
 * 宿主另施加累计扫描/扩展字段/字节/时间预算及插件和会话共享限流，整体拒绝超限查询。
 */
data class UnitQuery(
    val ownerSlot: Int? = null,
    val typeKey: String? = null,
    val includeDead: Boolean = false,
    val tags: Boolean = false,
    val memory: Boolean = false,
    val actions: Boolean = false,
    val limit: Int = DEFAULT_LIMIT,
    val unitId: Long? = null,
    val memoryKeys: Set<String>? = null,
) {
    fun valid(): Boolean = limit in 1..MAX_LIMIT && (ownerSlot == null || ownerSlot >= 0) &&
        (typeKey == null || typeKey.length <= 128 && typeKey.isNotBlank()) &&
        (unitId == null || unitId >= 0) && (memoryKeys == null || memory && memoryKeys.size <= 128 &&
            memoryKeys.all { it.length <= 128 && it.isNotBlank() && it == it.lowercase(java.util.Locale.ROOT) })

    companion object {
        const val DEFAULT_LIMIT: Int = 2048
        const val MAX_LIMIT: Int = 16384
    }
}

/** 单位内存值；[Missing] 才是缺值，[Unit] 的 null 是有类型的空引用。 */
sealed interface UnitMemoryValue {
    data class Number(val value: Double) : UnitMemoryValue
    data class Bool(val value: Boolean) : UnitMemoryValue
    /** 保留官方有类型的空字符串引用，不与 Missing 合并。 */
    data class Text(val value: String?) : UnitMemoryValue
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
    /** null 表示未采样；空集合表示已采样且为空。 */
    val instanceTags: Set<String>? = null,
    val declaredTags: Set<String>? = null,
    /** null 表示未采样；不存在的键由 get 返回 null。 */
    val memory: Map<String, UnitMemoryValue>? = null,
    /**
     * 当时可执行的 Mod action 原生 ID（显式 `c...` 或引擎自动编号，例如 `_0`）。
     * 只包含宿主白名单允许、且引擎在该次采样报告为可用的子集；未采样时为 null。
     */
    val actionIds: List<String>? = null,
    /** 原版当前语言的单位类型显示名；不可用时为 null。不是类型唯一键。 */
    val displayName: String? = null,
)

data class UnitSnapshot(val context: GameplayContext, val tick: Long, val units: List<UnitView>)

enum class UnitGameplayFailure {
    /** 宿主未装配单位能力。 */
    UNSUPPORTED,

    /** 引擎不在可读写状态或结束屏障已生效；仍显示对局中也可能不可查询。 */
    NOT_READY,

    /** 上下文已过期（resync、返厅、新局或旧纪元）。 */
    STALE_CONTEXT,
    INVALID_ARGUMENT,
    NOT_FOUND,

    /** 该 action 不在宿主白名单内，或引擎当时报告不可用。 */
    ACTION_UNAVAILABLE,

    /** 请求超出宿主上限；宿主不会静默截断。 */
    LIMIT_EXCEEDED,
    ENGINE_FAILURE,

    /** 宿主已关闭或插件租约已失效。 */
    OWNER_CLOSED,

    /** 调用发生在宿主线程之外。 */
    WRONG_THREAD,

    /** 同一 operationId 已使用过，重复请求不会再次入队。 */
    DUPLICATE_OPERATION,

    /** 去重账本已满，暂时无法接受新的 operationId。 */
    LEDGER_FULL,
    NOT_AUTHORIZED,
    /** 单次扫描、扩展字段、字节或协作时间预算耗尽；没有部分快照。 */
    BUDGET_EXCEEDED,
    /** 插件或会话的滚动窗口查询额度耗尽。 */
    RATE_LIMITED,
}

sealed interface UnitQueryResult {
    data class Available(val snapshot: UnitSnapshot) : UnitQueryResult
    data class Rejected(val reason: UnitGameplayFailure) : UnitQueryResult
}

/**
 * 无参数 Mod action 写入：只表达“对某单位请求官方 action”，不允许任意字段 set。
 * [target] 的上下文必须与当前对局一致。
 */
data class UnitActionRequest(val target: UnitRef, val actionId: String)

sealed interface UnitActionSubmission {
    /** 只证明进入官方锁步队列；不声明效果已发生，也不代表客户端已确认。 */
    data class Queued(val context: GameplayContext, val targetTick: Long) : UnitActionSubmission

    data class Rejected(val reason: UnitGameplayFailure) : UnitActionSubmission

    /** 写入可能已入队，禁止自动重试；重复使用同一 operationId 会被拒绝为 DUPLICATE_OPERATION。 */
    data class Unknown(val context: GameplayContext) : UnitActionSubmission
}

/**
 * 插件侧单位读写入口。
 *
 * 线程与租约：只能在插件宿主线程（插件回调的执行线程）同步调用；跨线程调用返回
 * [UnitGameplayFailure.WRONG_THREAD]。插件停用、宿主关闭或会话换代后，捕获的旧实例
 * 只会返回 [UnitGameplayFailure.OWNER_CLOSED] 或 [UnitGameplayFailure.STALE_CONTEXT]。
 *
 * 阶段：读仅在对局内可用；写同样只在 IN_MATCH 且宿主已为该 typeKey/actionId 白名单放行时可用。
 *
 * 去重：宿主为每个插件维护有界 operationId 账本，同一 operationId 不会再次入队（包括
 * 结果为 [UnitActionSubmission.Unknown] 的情况）。账本不跨进程持久化，因此本 API
 * 不承诺 exactly-once，跨重启去重需由调用方按自己的记录对账。
 */
sealed interface UnitSpawnSubmission {
    /** 已进入官方锁步队列；不保证立刻出现在单位表里，需要重新 readUnits 确认。 */
    data class Queued(val targetTick: Long) : UnitSpawnSubmission
    /** 可能已入队，不能据此退款或自动重发；需重新观察效果。 */
    data object Unknown : UnitSpawnSubmission
    data class Rejected(val reason: UnitGameplayFailure) : UnitSpawnSubmission
}

interface PluginGameplay {
    /** 只读资源查询，与 readUnits 共用宿主线程/租约和查询限流；不授予资源写入。 */
    fun readPlayerResources(query: PlayerResourceQuery): PlayerResourceResult =
        PlayerResourceResult.Rejected(ResourceQueryFailure.UNSUPPORTED)

    fun readUnitResources(query: UnitResourceQuery): UnitResourceResult =
        UnitResourceResult.Rejected(ResourceQueryFailure.UNSUPPORTED)

    /** Read-only host policy and direct-client counters; available in lobby and match, never grants write authority. */
    fun readActionRules(): UnitActionRulesResult = UnitActionRulesResult.Rejected(UnitGameplayFailure.UNSUPPORTED)

    fun readUnits(query: UnitQuery = UnitQuery()): UnitQueryResult

    /** actionId accepts a native ID or action:<section suffix>; the core resolves/authorizes it per unit. */
    fun submit(operationId: String, target: UnitRef, actionId: String): UnitActionSubmission

    /**
     * 在指定玩家的位置上生成一个 Mod 单位。typeKey 必须在宿主 `gameplay.spawn_units` 白名单内，
     * 宿主会先确认该玩家仍在局内且未失败，再走官方锁步命令队列。
     */
    fun spawnUnit(ownerSlot: Int, typeKey: String, x: Double, y: Double): UnitSpawnSubmission =
        UnitSpawnSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)

    /** 实际后端已接入最终上下文/参赛身份 guard 才为 true；不代表 typeKey 白名单已放行。 */
    fun supportsTrackedSpawns(): Boolean = false

    /**
     * 当前插件租约内有界关联：同 key/完整 request 返回同 ID 与已有证据，不同 request 为 KEY_CONFLICT。
     * 已登记 key（包括拒绝/UNKNOWN）不会因 scope 变化或查询而删除；满额拒绝新 key，不淘汰旧 key。
     * 与 submit 的旧 action key 是独立 namespace。不能用此接口推断 exactly-once、创建因果或效果 ACK；
     * whenAvailable/readUnits 仍只是观察，持久资产、退款及跨重启恢复须由业务对账。
     */
    fun spawnTracked(operationKey: String, request: TrackedUnitSpawnRequest): TrackedSpawnSubmission =
        TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.UNSUPPORTED)

    /** 仅本租约、宿主线程查询已有不可变证据；不调用引擎、不重试提交。 */
    fun spawnOperation(id: TrackedSpawnId): TrackedSpawnLookup =
        TrackedSpawnLookup.Rejected(TrackedSpawnFailure.UNSUPPORTED)

    /** 默认实现：宿主未装配单位能力的旧宿主。 */
    object Unsupported : PluginGameplay {
        override fun readUnits(query: UnitQuery): UnitQueryResult =
            UnitQueryResult.Rejected(UnitGameplayFailure.UNSUPPORTED)

        override fun submit(operationId: String, target: UnitRef, actionId: String): UnitActionSubmission =
            UnitActionSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)
    }
}

/** operationId 的格式约束；与宿主账本一致，避免长短不一的重试键。 */
fun validOperationId(operationId: String): Boolean =
    operationId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))
