package tserver.runtime.gameplay

import tserver.api.gameplay.GameplayContext
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitMemoryValue
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitSpawnSubmission
import tserver.api.gameplay.UnitRef
import tserver.api.gameplay.UnitSnapshot
import tserver.api.gameplay.UnitView
import tserver.api.gameplay.validOperationId
import tserver.runtime.GameSession
import java.util.LinkedHashSet

/**
 * 把 server-api 的独立 DTO 映射到引擎契约，并把能力限定在一次插件租约内。
 *
 * [active] 与 [ownerThread] 由 [tserver.runtime.plugin.PluginHost] 提供；本类不暴露
 * [GameSession]，也不允许插件传入引擎契约对象。operationId 账本按插件实例保留，
 * 满 4096 后拒绝新写入，避免淘汰旧键后重复入队。
 */
internal class PluginGameplayAdapter(
    private val session: GameSession,
    private val active: () -> Boolean,
    private val ownerThread: Thread = Thread.currentThread(),
    private val ledgerLimit: Int = DEFAULT_LEDGER_LIMIT,
    private val queryLimiter: UnitQueryRateLimiter = UnitQueryRateLimiter(10),
) : PluginGameplay, tserver.api.gameplay.PluginUnitOperations {
    init {
        require(ledgerLimit in 1..DEFAULT_LEDGER_LIMIT) { "去重账本上限必须在 1..$DEFAULT_LEDGER_LIMIT" }
    }

    private val operations = LinkedHashSet<String>()

    override fun count(query: tserver.api.gameplay.UnitCountQuery): tserver.api.gameplay.UnitCountResult {
        if (!isActive()) return tserver.api.gameplay.UnitCountResult.Rejected(UnitGameplayFailure.OWNER_CLOSED)
        if (Thread.currentThread() !== ownerThread) return tserver.api.gameplay.UnitCountResult.Rejected(UnitGameplayFailure.WRONG_THREAD)
        if (!query.valid()) return tserver.api.gameplay.UnitCountResult.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        if (!queryLimiter.acquire()) return tserver.api.gameplay.UnitCountResult.Rejected(UnitGameplayFailure.RATE_LIMITED)
        return when (val result = session.countUnits(tserver.game.UnitCountQuery(query.typeKeys, query.ownerSlots, query.includeDead))) {
            is tserver.game.UnitCountResult.Rejected -> tserver.api.gameplay.UnitCountResult.Rejected(result.reason.toApi())
            is tserver.game.UnitCountResult.Available -> tserver.api.gameplay.UnitCountResult.Available(
                tserver.api.gameplay.UnitCountSnapshot(result.snapshot.context.toApi(), result.snapshot.tick,
                    result.snapshot.counts.map { tserver.api.gameplay.UnitCount(it.ownerSlot, it.typeKey, it.count) }))
        }
    }

    override fun readUnits(query: UnitQuery): UnitQueryResult {
        if (!isActive()) return UnitQueryResult.Rejected(UnitGameplayFailure.OWNER_CLOSED)
        if (Thread.currentThread() !== ownerThread) {
            return UnitQueryResult.Rejected(UnitGameplayFailure.WRONG_THREAD)
        }
        if (!query.valid()) {
            return UnitQueryResult.Rejected(
                if (query.limit !in 1..UnitQuery.MAX_LIMIT) UnitGameplayFailure.LIMIT_EXCEEDED
                else UnitGameplayFailure.INVALID_ARGUMENT,
            )
        }
        if (!queryLimiter.acquire()) return UnitQueryResult.Rejected(UnitGameplayFailure.RATE_LIMITED)
        return when (val result = session.readUnits(query.toGame())) {
            is tserver.game.UnitQueryResult.Rejected ->
                UnitQueryResult.Rejected(result.reason.toApi())
            is tserver.game.UnitQueryResult.Available ->
                UnitQueryResult.Available(result.snapshot.toApi())
        }
    }

    override fun spawnUnit(ownerSlot: Int, typeKey: String, x: Double, y: Double): UnitSpawnSubmission {
        if (!isActive()) return UnitSpawnSubmission.Rejected(UnitGameplayFailure.OWNER_CLOSED)
        if (Thread.currentThread() !== ownerThread) {
            return UnitSpawnSubmission.Rejected(UnitGameplayFailure.WRONG_THREAD)
        }
        val request = tserver.game.UnitSpawnRequest(ownerSlot, typeKey, x, y)
        if (!request.valid()) return UnitSpawnSubmission.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        return when (val result = session.spawnUnit(request)) {
            is tserver.game.UnitSpawnSubmission.Queued -> UnitSpawnSubmission.Queued(result.targetTick)
            is tserver.game.UnitSpawnSubmission.Unknown -> UnitSpawnSubmission.Unknown
            is tserver.game.UnitSpawnSubmission.Rejected -> UnitSpawnSubmission.Rejected(result.reason.toApi())
        }
    }

    override fun submit(operationId: String, target: UnitRef, actionId: String): UnitActionSubmission {
        if (!isActive()) return UnitActionSubmission.Rejected(UnitGameplayFailure.OWNER_CLOSED)
        if (Thread.currentThread() !== ownerThread) {
            return UnitActionSubmission.Rejected(UnitGameplayFailure.WRONG_THREAD)
        }
        if (!validOperationId(operationId) || target.id < 0 || actionId.isBlank() ||
            '\u0000' in actionId
        ) {
            return UnitActionSubmission.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        }

        // 先登记再跨入会话，确保引擎异常/Unknown 之后的同 ID 重试不会再次入队。
        synchronized(operations) {
            if (operationId in operations) {
                return UnitActionSubmission.Rejected(UnitGameplayFailure.DUPLICATE_OPERATION)
            }
            if (operations.size >= ledgerLimit) {
                return UnitActionSubmission.Rejected(UnitGameplayFailure.LEDGER_FULL)
            }
            operations += operationId
        }

        return when (val result = session.submitUnitAction(
            operationId,
            tserver.game.UnitActionRequest(
                tserver.game.UnitRef(target.context.toGame(), target.id),
                actionId,
            ),
        )) {
            is tserver.game.UnitActionSubmission.Queued ->
                UnitActionSubmission.Queued(result.context.toApi(), result.targetTick)
            is tserver.game.UnitActionSubmission.Rejected ->
                UnitActionSubmission.Rejected(result.reason.toApi())
            is tserver.game.UnitActionSubmission.Unknown ->
                UnitActionSubmission.Unknown(result.context.toApi())
        }
    }

    private fun isActive(): Boolean = try {
        active()
    } catch (_: Exception) {
        false
    }

    private fun UnitQuery.toGame() = tserver.game.UnitQuery(
        ownerSlot = ownerSlot,
        typeKey = typeKey,
        includeDead = includeDead,
        tags = tags,
        memory = memory,
        actions = actions,
        limit = limit,
        unitId = unitId,
        memoryKeys = memoryKeys?.toSet(),
    )

    private fun UnitRef.toGame() = tserver.game.UnitRef(context.toGame(), id)

    private fun GameplayContext.toGame() =
        tserver.game.GameplayContext(
            tserver.game.SessionId(sessionId),
            tserver.game.MatchGeneration(generation),
            tserver.game.SimulationEpoch(epoch),
        )

    private fun tserver.game.GameplayContext.toApi() =
        GameplayContext(sessionId.value, generation.value, epoch.value)

    private fun tserver.game.UnitSnapshot.toApi() = UnitSnapshot(
        context.toApi(),
        tick,
        java.util.Collections.unmodifiableList(units.map { it.toApi() }),
    )

    private fun tserver.game.UnitView.toApi() = UnitView(
        ref = UnitRef(ref.context.toApi(), ref.id),
        typeKey = typeKey,
        ownerSlot = ownerSlot,
        team = team,
        hp = hp,
        maxHp = maxHp,
        x = x,
        y = y,
        dead = dead,
        instanceTags = instanceTags?.let(::immutableSet),
        declaredTags = declaredTags?.let(::immutableSet),
        memory = memory?.mapValues { (_, value) -> value.toApi() }?.let {
            java.util.Collections.unmodifiableMap(LinkedHashMap(it))
        },
        actionIds = actionIds?.let {
            java.util.Collections.unmodifiableList(ArrayList(it))
        },
    )

    private fun tserver.game.UnitMemoryValue.toApi(): UnitMemoryValue = when (this) {
        is tserver.game.UnitMemoryValue.Number -> UnitMemoryValue.Number(value)
        is tserver.game.UnitMemoryValue.Bool -> UnitMemoryValue.Bool(value)
        is tserver.game.UnitMemoryValue.Text -> UnitMemoryValue.Text(value)
        is tserver.game.UnitMemoryValue.Unit -> UnitMemoryValue.Unit(value?.let {
            UnitRef(it.context.toApi(), it.id)
        })
        tserver.game.UnitMemoryValue.Missing -> UnitMemoryValue.Missing
        is tserver.game.UnitMemoryValue.Unsupported -> UnitMemoryValue.Unsupported(type)
    }

    private fun tserver.game.UnitGameplayFailure.toApi(): UnitGameplayFailure = when (this) {
        tserver.game.UnitGameplayFailure.UNSUPPORTED -> UnitGameplayFailure.UNSUPPORTED
        tserver.game.UnitGameplayFailure.NOT_READY -> UnitGameplayFailure.NOT_READY
        tserver.game.UnitGameplayFailure.STALE_CONTEXT -> UnitGameplayFailure.STALE_CONTEXT
        tserver.game.UnitGameplayFailure.INVALID_ARGUMENT -> UnitGameplayFailure.INVALID_ARGUMENT
        tserver.game.UnitGameplayFailure.NOT_FOUND -> UnitGameplayFailure.NOT_FOUND
        tserver.game.UnitGameplayFailure.ACTION_UNAVAILABLE -> UnitGameplayFailure.ACTION_UNAVAILABLE
        tserver.game.UnitGameplayFailure.LIMIT_EXCEEDED -> UnitGameplayFailure.LIMIT_EXCEEDED
        tserver.game.UnitGameplayFailure.ENGINE_FAILURE -> UnitGameplayFailure.ENGINE_FAILURE
        tserver.game.UnitGameplayFailure.OWNER_CLOSED -> UnitGameplayFailure.OWNER_CLOSED
        tserver.game.UnitGameplayFailure.WRONG_THREAD -> UnitGameplayFailure.WRONG_THREAD
        tserver.game.UnitGameplayFailure.DUPLICATE_OPERATION -> UnitGameplayFailure.DUPLICATE_OPERATION
        tserver.game.UnitGameplayFailure.LEDGER_FULL -> UnitGameplayFailure.LEDGER_FULL
        tserver.game.UnitGameplayFailure.NOT_AUTHORIZED -> UnitGameplayFailure.NOT_AUTHORIZED
        tserver.game.UnitGameplayFailure.BUDGET_EXCEEDED -> UnitGameplayFailure.BUDGET_EXCEEDED
        tserver.game.UnitGameplayFailure.RATE_LIMITED -> UnitGameplayFailure.RATE_LIMITED
    }

    private fun immutableSet(values: Set<String>): Set<String> =
        java.util.Collections.unmodifiableSet(LinkedHashSet(values))

    private companion object {
        const val DEFAULT_LEDGER_LIMIT = 4096
    }
}
