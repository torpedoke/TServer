package tserver.runtime.gameplay

import tserver.api.gameplay.GameplayContext
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.TrackedSpawnFailure
import tserver.api.gameplay.TrackedSpawnId
import tserver.api.gameplay.TrackedSpawnLookup
import tserver.api.gameplay.TrackedSpawnOperation
import tserver.api.gameplay.TrackedSpawnOutcome
import tserver.api.gameplay.TrackedSpawnSubmission
import tserver.api.gameplay.TrackedSpawnUncertainty
import tserver.api.gameplay.TrackedUnitSpawnRequest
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
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.LinkedHashSet
import java.util.UUID

/**
 * 把 server-api 的独立 DTO 映射到引擎契约，并把能力限定在一次插件租约内。
 *
 * [active] 与 [ownerThread] 由 [tserver.runtime.plugin.PluginHost] 提供；本类不暴露
 * [GameSession]，也不允许插件传入引擎契约对象。operationId 账本按插件实例保留，
 * 旧 action 满 4096 后拒绝新写入；tracked spawn 另计至多 512 条，避免淘汰旧键后重复入队。
 */
internal class PluginGameplayAdapter(
    private val session: GameSession,
    private val active: () -> Boolean,
    private val ownerThread: Thread = Thread.currentThread(),
    private val ledgerLimit: Int = DEFAULT_LEDGER_LIMIT,
    private val queryLimiter: UnitQueryRateLimiter = UnitQueryRateLimiter(10),
    private val trackedSpawnLedgerLimit: Int = DEFAULT_TRACKED_SPAWN_LEDGER_LIMIT,
) : PluginGameplay, tserver.api.gameplay.PluginUnitOperations {
    init {
        require(ledgerLimit in 1..DEFAULT_LEDGER_LIMIT) { "去重账本上限必须在 1..$DEFAULT_LEDGER_LIMIT" }
    }

    private val operations = LinkedHashSet<String>()

    // 独立于旧 action namespace：最多 512 条，租约存活期间不淘汰、不因 scope 变化清空。
    private val trackedSpawnsByKey = linkedMapOf<String, TrackedSpawnOperation>()
    private val trackedSpawnsById = hashMapOf<TrackedSpawnId, TrackedSpawnOperation>()
    private val trackedSpawnPrefix = UUID.randomUUID().toString()
    private var trackedSpawnSequence = 0L
    private var trackedLeaseClosed = false
    private var samplingTrackedActive = false
    private var probingTrackedSupport = false

    init { require(trackedSpawnLedgerLimit in 1..DEFAULT_TRACKED_SPAWN_LEDGER_LIMIT) }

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

    override fun readActionRules(): tserver.api.gameplay.UnitActionRulesResult {
        if (!isActive()) return tserver.api.gameplay.UnitActionRulesResult.Rejected(UnitGameplayFailure.OWNER_CLOSED)
        if (Thread.currentThread() !== ownerThread) return tserver.api.gameplay.UnitActionRulesResult.Rejected(UnitGameplayFailure.WRONG_THREAD)
        if (!queryLimiter.acquire()) return tserver.api.gameplay.UnitActionRulesResult.Rejected(UnitGameplayFailure.RATE_LIMITED)
        return when (val result = session.readActionRules()) {
            is tserver.game.UnitActionRulesResult.Rejected -> tserver.api.gameplay.UnitActionRulesResult.Rejected(result.reason.toApi())
            is tserver.game.UnitActionRulesResult.Available -> {
                val snapshot = result.snapshot
                tserver.api.gameplay.UnitActionRulesResult.Available(tserver.api.gameplay.UnitActionRulesSnapshot(
                    snapshot.context.toApi(), snapshot.revision, snapshot.rules.map {
                        tserver.api.gameplay.UnitActionRule(it.typeKey, it.actionSelector, it.serverAllowed, it.clientDenied,
                            tserver.api.gameplay.UnitActionClientScope.valueOf(it.clientScope.name))
                    }, snapshot.deniedClientCommands, snapshot.failedClientChecks))
            }
        }
    }

    private fun tserver.game.ResourceQueryFailure.toApi() = tserver.api.gameplay.ResourceQueryFailure.valueOf(name)
    private fun Map<String, tserver.game.ResourceAmount>.resourcesToApi(): Map<String, tserver.api.gameplay.ResourceAmount> =
        java.util.Collections.unmodifiableMap(mapValues { (_, value) ->
            tserver.api.gameplay.ResourceAmount(value.amount, tserver.api.gameplay.ResourceScope.valueOf(value.scope.name))
        })

    override fun readPlayerResources(query: tserver.api.gameplay.PlayerResourceQuery): tserver.api.gameplay.PlayerResourceResult {
        fun reject(reason: tserver.api.gameplay.ResourceQueryFailure) = tserver.api.gameplay.PlayerResourceResult.Rejected(reason)
        if (!isActive()) return reject(tserver.api.gameplay.ResourceQueryFailure.OWNER_CLOSED)
        if (Thread.currentThread() !== ownerThread) return reject(tserver.api.gameplay.ResourceQueryFailure.WRONG_THREAD)
        val frozen = query.copy(resourceKeys = query.resourceKeys.toSet())
        if (!frozen.valid()) return reject(tserver.api.gameplay.ResourceQueryFailure.INVALID_ARGUMENT)
        if (!queryLimiter.acquire()) return reject(tserver.api.gameplay.ResourceQueryFailure.RATE_LIMITED)
        return when (val result = session.readPlayerResources(tserver.game.PlayerResourceQuery(frozen.ownerSlot, frozen.resourceKeys, frozen.expectedContext?.toGame()))) {
            is tserver.game.PlayerResourceResult.Rejected -> tserver.api.gameplay.PlayerResourceResult.Rejected(result.reason.toApi(), result.resourceKey)
            is tserver.game.PlayerResourceResult.Available -> {
                val sample = result.snapshot
                tserver.api.gameplay.PlayerResourceResult.Available(tserver.api.gameplay.PlayerResourceSnapshot(
                    sample.context.toApi(), sample.tick, sample.ownerSlot, sample.team, sample.resources.resourcesToApi()))
            }
        }
    }

    override fun readUnitResources(query: tserver.api.gameplay.UnitResourceQuery): tserver.api.gameplay.UnitResourceResult {
        fun reject(reason: tserver.api.gameplay.ResourceQueryFailure) = tserver.api.gameplay.UnitResourceResult.Rejected(reason)
        if (!isActive()) return reject(tserver.api.gameplay.ResourceQueryFailure.OWNER_CLOSED)
        if (Thread.currentThread() !== ownerThread) return reject(tserver.api.gameplay.ResourceQueryFailure.WRONG_THREAD)
        val frozen = query.copy(resourceKeys = query.resourceKeys.toSet())
        if (!frozen.valid()) return reject(tserver.api.gameplay.ResourceQueryFailure.INVALID_ARGUMENT)
        if (!queryLimiter.acquire()) return reject(tserver.api.gameplay.ResourceQueryFailure.RATE_LIMITED)
        return when (val result = session.readUnitResources(tserver.game.UnitResourceQuery(frozen.target.toGame(), frozen.resourceKeys, frozen.includeDead))) {
            is tserver.game.UnitResourceResult.Rejected -> tserver.api.gameplay.UnitResourceResult.Rejected(result.reason.toApi(), result.resourceKey)
            is tserver.game.UnitResourceResult.Available -> {
                val sample = result.snapshot
                tserver.api.gameplay.UnitResourceResult.Available(tserver.api.gameplay.UnitResourceSnapshot(
                    UnitRef(sample.target.context.toApi(), sample.target.id), sample.tick, sample.ownerSlot, sample.team, sample.dead, sample.resources.resourcesToApi()))
            }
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

    override fun supportsTrackedSpawns(): Boolean {
        if (trackedAccessFailure() != null) return false
        val supported = trackedBackendSupported()
        return supported && trackedAccessFailure() == null
    }

    override fun spawnTracked(operationKey: String, request: TrackedUnitSpawnRequest): TrackedSpawnSubmission {
        trackedAccessFailure()?.let { return TrackedSpawnSubmission.Rejected(it) }
        if (operationKey.length !in 1..128 || !validOperationId(operationKey)) {
            return TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.INVALID_ARGUMENT)
        }
        trackedSpawnsByKey[operationKey]?.let { previous ->
            return if (previous.request == request) TrackedSpawnSubmission.Recorded(previous, duplicate = true)
            else TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.KEY_CONFLICT)
        }
        if (!request.valid()) return TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.INVALID_ARGUMENT)
        if (trackedSpawnsByKey.size >= trackedSpawnLedgerLimit) {
            return TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.LEDGER_FULL)
        }

        // 仅 owner-thread 访问；不在任何账本锁下执行活性/后端回调。
        // 先登记，能力探测或后端的重入查询/同键提交也只能看见同一条提交中证据。
        val pending = TrackedSpawnOperation(
            TrackedSpawnId("$trackedSpawnPrefix:${++trackedSpawnSequence}"), operationKey, request,
            TrackedSpawnOutcome.Unknown(request.context, TrackedSpawnUncertainty.SUBMISSION_IN_PROGRESS),
        )
        recordTrackedSpawn(pending)
        val outcome = try {
            when {
                !trackedBackendSupported() -> TrackedSpawnOutcome.Rejected(UnitGameplayFailure.UNSUPPORTED)
                trackedAccessFailure() != null -> TrackedSpawnOutcome.Rejected(UnitGameplayFailure.OWNER_CLOSED)
                else -> trackedOutcome(session.spawnGuardedUnit(tserver.game.GuardedUnitSpawnRequest(
                    request.context.toGame(), tserver.game.MatchParticipantId(request.expectedParticipantId),
                    request.ownerSlot, request.typeKey, request.x, request.y,
                ), authorized = { trackedAccessFailure() == null }), request)
            }
        } catch (error: Throwable) {
            val unknown = TrackedSpawnOutcome.Unknown(request.context, TrackedSpawnUncertainty.BACKEND_EXCEPTION)
            recordTrackedSpawn(pending.copy(outcome = unknown))
            if (error is InterruptedException) Thread.currentThread().interrupt()
            rethrowFatalPluginError(error)
            unknown
        }
        // 跨后端调用后不能因 lease 关闭/epoch 改变把可能入队的结果改称“明确未执行”。
        val completed = pending.copy(outcome = outcome)
        recordTrackedSpawn(completed)
        return TrackedSpawnSubmission.Recorded(completed)
    }

    override fun spawnOperation(id: TrackedSpawnId): TrackedSpawnLookup {
        trackedAccessFailure()?.let { return TrackedSpawnLookup.Rejected(it) }
        if (id.value.isBlank() || id.value.length > 128 || id.value.any { it.isISOControl() }) {
            return TrackedSpawnLookup.Rejected(TrackedSpawnFailure.INVALID_ARGUMENT)
        }
        // 不读当前场景、不调用 capability/backend；保留旧 scope 的证据，而非据查询触发重发。
        return trackedSpawnsById[id]?.let { TrackedSpawnLookup.Found(it) } ?: TrackedSpawnLookup.Missing
    }

    private fun recordTrackedSpawn(operation: TrackedSpawnOperation) {
        trackedSpawnsByKey[operation.operationKey] = operation
        trackedSpawnsById[operation.id] = operation
    }

    private fun trackedBackendSupported(): Boolean {
        if (probingTrackedSupport) return false
        probingTrackedSupport = true
        return try { session.supportsTrackedSpawns() } catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            rethrowFatalPluginError(error)
            false
        } finally { probingTrackedSupport = false }
    }

    private fun trackedAccessFailure(): TrackedSpawnFailure? {
        if (Thread.currentThread() !== ownerThread) return TrackedSpawnFailure.WRONG_THREAD
        if (trackedLeaseClosed || samplingTrackedActive) return TrackedSpawnFailure.OWNER_CLOSED
        samplingTrackedActive = true
        val live = try { active() } catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            rethrowFatalPluginError(error)
            false
        } finally { samplingTrackedActive = false }
        if (!live) trackedLeaseClosed = true
        return if (trackedLeaseClosed) TrackedSpawnFailure.OWNER_CLOSED else null
    }

    private fun trackedOutcome(result: tserver.game.UnitSpawnSubmission, request: TrackedUnitSpawnRequest): TrackedSpawnOutcome =
        when (result) {
            is tserver.game.UnitSpawnSubmission.Rejected -> TrackedSpawnOutcome.Rejected(result.reason.toApi())
            is tserver.game.UnitSpawnSubmission.Queued -> {
                val context = result.context.trackedReceiptContext()
                if (context == request.context && result.targetTick >= 0) TrackedSpawnOutcome.Queued(context, result.targetTick)
                else TrackedSpawnOutcome.Unknown(request.context, TrackedSpawnUncertainty.INVALID_BACKEND_RECEIPT,
                    context, result.targetTick)
            }
            is tserver.game.UnitSpawnSubmission.Unknown -> {
                val context = result.context.trackedReceiptContext()
                TrackedSpawnOutcome.Unknown(request.context,
                    if (context == request.context) TrackedSpawnUncertainty.BACKEND_UNKNOWN
                    else TrackedSpawnUncertainty.INVALID_BACKEND_RECEIPT, context)
            }
        }

    private fun tserver.game.GameplayContext.trackedReceiptContext(): GameplayContext? {
        // 不可信回执也不能绕过有界账本的字符串上限；非法值只保留 INVALID_BACKEND_RECEIPT。
        if (sessionId.value.length > 256 || sessionId.value.any { it.isISOControl() }) return null
        return try { toApi() } catch (_: IllegalArgumentException) { null }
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
        displayName = displayName,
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
        const val DEFAULT_TRACKED_SPAWN_LEDGER_LIMIT = 512
    }
}
