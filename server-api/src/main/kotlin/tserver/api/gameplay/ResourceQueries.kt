package tserver.api.gameplay

/** 实际储存归属；单位查询中的 PLAYER 值属于其当前 owner，不是每个单位独立持有。 */
enum class ResourceScope { PLAYER, UNIT }

data class ResourceAmount(val amount: Double, val scope: ResourceScope)

/** 整体拒绝，不返回部分数值，也不以 0 代替未知或失败。 */
enum class ResourceQueryFailure {
    UNSUPPORTED,
    /** 阶段不可读或生命周期结束屏障生效（包括延时返厅）；不承诺稍后同局恢复可读。 */
    NOT_READY, STALE_CONTEXT, INVALID_ARGUMENT, NOT_FOUND,
    UNKNOWN_RESOURCE, RESOURCE_SCOPE_MISMATCH, INVALID_RESOURCE_VALUE,
    ENGINE_FAILURE, OWNER_CLOSED, WRONG_THREAD, BUDGET_EXCEEDED, RATE_LIMITED,
}

/**
 * 查询当前槽位玩家的全局资源（含 credits），不合并同队玩家、不汇总单位局部资源。
 * resourceKeys 是原版精确内部键：credits、g_<资源节名>；不使用 displayName 或自动小写。
 * expectedContext 可用于绑定此前观察；null 表示读取当前对局。ownerSlot 不是永久账号身份。
 * 结束操作一经受理，延迟期间也可能 NOT_READY；不提供最终帧或返厅后补读。
 */
data class PlayerResourceQuery(
    val ownerSlot: Int,
    val resourceKeys: Set<String>,
    val expectedContext: GameplayContext? = null,
) {
    fun valid(): Boolean = ownerSlot >= 0 && validResourceKeys(resourceKeys) && (expectedContext == null || validResourceContext(expectedContext))
}

/**
 * 只读取指定引用；旧 epoch/代次的引用必须拒绝，不能按 ID 重新绑定。
 * 内部键支持 g_<资源节名>、l_<资源节名> 和 credits/energy/hp/shield/ammo。
 * 全局资源返回 PLAYER scope，局部和单位内置资源返回 UNIT scope；不可逐单位累加 PLAYER 值。
 * includeDead 只允许读取仍在官方单位表中的死亡对象，不保证尸体或资源永久保留。
 * 同样受结束屏障约束；includeDead 不能越过延时返厅或关闭阶段。
 */
data class UnitResourceQuery(
    val target: UnitRef,
    val resourceKeys: Set<String>,
    val includeDead: Boolean = false,
) {
    fun valid(): Boolean = target.id >= 0 && validResourceKeys(resourceKeys) && validResourceContext(target.context)
}

internal fun validResourceContext(context: GameplayContext): Boolean =
    context.sessionId.isNotBlank() && context.sessionId.length <= 256 && context.sessionId.none(Char::isISOControl) && context.generation >= 0 && context.epoch >= 0

internal fun validResourceKeys(keys: Set<String>): Boolean = keys.size in 1..64 &&
    keys.all { it.isNotBlank() && it.length <= 128 && it.none(Char::isISOControl) }

/** 同一游戏线程采样的不可变副本；tick 是模拟 tick，不证明资源已经可最终结算。 */
data class PlayerResourceSnapshot(
    val context: GameplayContext,
    val tick: Long,
    val ownerSlot: Int,
    val team: Int,
    val resources: Map<String, ResourceAmount>,
)

data class UnitResourceSnapshot(
    val target: UnitRef,
    val tick: Long,
    val ownerSlot: Int?,
    val team: Int?,
    val dead: Boolean,
    val resources: Map<String, ResourceAmount>,
) {
    val context: GameplayContext get() = target.context
}

sealed interface PlayerResourceResult {
    data class Available(val snapshot: PlayerResourceSnapshot) : PlayerResourceResult
    data class Rejected(val reason: ResourceQueryFailure, val resourceKey: String? = null) : PlayerResourceResult
}

sealed interface UnitResourceResult {
    data class Available(val snapshot: UnitResourceSnapshot) : UnitResourceResult
    data class Rejected(val reason: ResourceQueryFailure, val resourceKey: String? = null) : UnitResourceResult
}
