package tserver.runtime

import tserver.game.rebuildRejection

import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.LobbyAssignment
import tserver.game.LockstepCommand
import tserver.game.MatchSnapshot
import tserver.game.OperationFailureCode
import tserver.game.OperationRejectionDetail
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.PlayerKickRequest
import tserver.game.RejectReason
import tserver.game.Submission
import tserver.game.MatchGeneration
import tserver.game.RoomActor
import tserver.game.RoomControllerAssignment
import tserver.game.ControllerStartRequest
import tserver.game.LobbyAction
import tserver.game.LobbyCatalog
import tserver.game.LobbyPosition
import tserver.game.LobbyRequest
import tserver.game.LobbySettingsPatch
import tserver.game.LobbyTeam
import tserver.game.StartingCredits
import tserver.game.GameplayContext
import tserver.game.UnitActionRequest
import tserver.game.UnitActionSubmission
import tserver.game.UnitGameplayFailure
import tserver.game.UnitQuery
import tserver.game.UnitQueryResult
import tserver.game.UnitRef
import tserver.game.validKickReason
import tserver.game.RoomRequestResult
import tserver.game.toRoomRequestResult
import java.util.logging.Level
import java.util.logging.Logger
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.LobbyWritePrecondition
import tserver.game.LobbyMemberPrecondition
import tserver.game.LobbyMemberReference
import tserver.game.LobbyOperationKind
import tserver.runtime.room.LobbyFactsProjector
import tserver.runtime.room.LobbyActionArguments
import tserver.runtime.room.LobbyActionProjection
import tserver.api.room.ConnectionView
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.runtime.policy.automaticEndEvidence

data class RoomRequestOutcome(val request: ControllerStartRequest, val result: OperationResult)

data class LobbyRequestOutcome(val request: LobbyRequest, val result: OperationResult)

data class PlayerKickOutcome(val request: PlayerKickRequest, val result: OperationResult)

/** Immutable queue cut captured before plugin callbacks; arrivals during a boundary wait for the next. */
internal class RoomInputBatch(
    val starts: List<ControllerStartRequest>, val lobby: List<LobbyRequest>,
    val kicks: List<PlayerKickRequest>, val text: List<tserver.game.PlayerTextCommand>,
)

data class RoomProcessingResult(
    val controllerUpdate: OperationResult?,
    val startRequests: List<RoomRequestOutcome>,
    val lobbyActions: List<LobbyRequestOutcome> = emptyList(),
    val kicks: List<PlayerKickOutcome> = emptyList(),
)

// 游戏会话, 参数的ports是无头适配器Adapter的能力接口, 不是端口这里.
// 管理战役室和房间生命周期
class GameSession(
    private val ports: GamePorts,
    private val hostPolicy: RoomHostPolicy = FirstPlayerHostPolicy,
    outcomePolicy: MatchOutcomePolicy = MatchOutcomePolicy.OBSERVE_ONLY,
    private val allowControllerReturn: Boolean = true,
    unitQueriesPerSecond: Int = 40,
    queryClock: () -> Long = System::nanoTime,
    /** 同一个门控覆盖房主、控制台和自动开局；不修改锁步/校验语义。 */
    private val startGuard: ((() -> OperationResult) -> OperationResult) = { start -> start() },
    lifecycleNanoTime: () -> Long = System::nanoTime,
    private val policyRuntime: RoomPolicyRuntime? = null,
    private var publishedRoomView: (() -> tserver.api.room.RoomViewSnapshot?)? = null,
    private val syncPendingProvider: () -> Int = { 0 },
) {
    fun syncPending(): Int = syncPendingProvider().coerceAtLeast(0)
    private val unitQueryLimiter = tserver.runtime.gameplay.UnitQueryRateLimiter(unitQueriesPerSecond, queryClock)
    private val lifecycle = SessionLifecycle(ports.lifecycle, nanoTime = lifecycleNanoTime,
        wallTime = { policyRuntime?.now() ?: java.time.Instant.now() })
    private val outcomes = SessionMatchOutcomes(outcomePolicy)
    private val fallbackIntents by lazy {
        tserver.runtime.policy.AutomaticEndIntentLedger(
            tserver.room.RoomRef(tserver.room.ServerRef(tserver.room.ClusterId("local"), tserver.room.ServerId("local")),
                tserver.room.RoomInstanceId(java.util.UUID.randomUUID().toString())),
            lifecycleNanoTime, java.time.Instant::now)
    }
    internal fun automaticEndIntentLedger() = policyRuntime?.intents ?: fallbackIntents

    /** 在会话循环中消费同一份快照；只发布新事件，不触发返厅或关房。 */
    fun pollMatchEvents(observation: MatchSnapshot = snapshot()): List<MatchEvent> = outcomes.observe(report(), observation)

    fun matchResult(): MatchResult? {
        val report = report()
        return outcomes.result()?.takeIf {
            it.context.sessionId == report.sessionId && it.context.generation == report.generation
        }
    }

    fun hasOfficialVictoryAnnouncement(): Boolean = outcomes.hasOfficialVictoryAnnouncement(report())

    fun lifecycleStatus(): SessionEndOperation? = lifecycle.status()

    fun lifecycleStatus(id: Long): SessionEndOperation? = lifecycle.status(id)

    fun lifecycleHistory(): List<SessionEndOperation> = lifecycle.history()

    fun lifecycleLastRequestOutcome(): SessionEndRequestOutcome? = lifecycle.lastRequestOutcome()

    /** Trusted host recovery, never a plugin-supplied administrative source. */
    fun recoverClose(operationId: Long, request: SessionEndRequest): OperationResult =
        if (lobbyPolicyReadOnly()) lobbyReadOnlyRejection() else lifecycle.recoverClose(operationId, request)

    fun lifecycleRemainingDelaySeconds(): Int? = lifecycle.remainingDelaySeconds()

    /** 由宿主会话循环调用；不会自行推断胜负或触发结束策略。 */
    fun pollLifecycle(): SessionEndOperation? {
        if (lobbyPolicyReadOnly()) return lifecycle.status()
        val status = lifecycle.poll()
        warmLobbyCatalog()
        return status
    }

    fun requestEnd(request: SessionEndRequest): OperationResult {
        if (request.target != SessionEndTarget.CLOSE) failedStart()?.let { return it }
        return if (lobbyPolicyReadOnly()) lobbyReadOnlyRejection() else lifecycle.request(request)
    }

    fun report(): EngineReport = ports.lifecycle.report()

    private fun failedStart(): OperationResult.Rejected? = report().startAttempt?.takeIf { it.rebuildRequired }?.rebuildRejection()

    fun observePolicyScope(scope: MessageScope) {
        val report = report()
        val matchId = report.matchTimeOrigin?.matchId?.takeIf {
            scope.phase == RoomPhase.IN_MATCH && report.phase == EnginePhase.IN_MATCH &&
                scope.sessionId == report.sessionId.value && scope.generation == report.generation.value
        }
        policyRuntime?.observeScope(scope, matchId)
        if (policyRuntime == null) automaticEndIntentLedger().observeScope(scope)
    }

    fun installPublishedRoomView(provider: () -> tserver.api.room.RoomViewSnapshot?) {
        publishedRoomView = provider
        policyRuntime?.installPublishedRoomView(provider)
    }

    fun phase(): EnginePhase = report().phase

    private var gateFactsRevision = 0L
    @Volatile private var lobbyWriteInProgress = false
    private var catalogCache: LobbyCatalog? = null
    private var catalogAttempt: Pair<tserver.game.SessionId, MatchGeneration>? = null

    private fun lobbyPolicyReadOnly(): Boolean = lobbyWriteInProgress || policyRuntime?.lobbyActionCallbackActive() == true

    private fun lobbyRejected(code: OperationFailureCode, reason: String,
                              legacy: RejectReason = RejectReason.INVALID_STATE): OperationResult.Rejected =
        OperationResult.Rejected(legacy, OperationRejectionDetail(code, "lobby-policy",
            mapOf("reason" to reason, tserver.game.EXECUTION_NOT_STARTED to "true")))

    private fun lobbyReadOnlyRejection() = lobbyRejected(OperationFailureCode.POLICY_DENIED, "POLICY_READ_ONLY")

    /** Total room gate. Applicant-specific facts exist only in ConnectionAdmissionRuntime. */
    fun admissionPolicyAllows(): Boolean {
        if (lobbyPolicyReadOnly() || report().startAttempt?.rebuildRequired == true ||
            automationCoordinator.lobbyWriteBlock(report()) != null) return false
        val runtime = policyRuntime ?: return true
        if (runtime.selection().admissionGates.isEmpty()) return true
        val sample = sampleGateFacts() ?: return false
        val evaluation = runtime.evaluateAdmission(sample.view.scope, sample.view, emptyList())
        return evaluation.decision == GateDecision.Allow && runtime.isCurrent(evaluation) && gateFactsCurrent(sample)
    }

    private data class GateSample(val report: EngineReport, val snapshot: MatchSnapshot,
                                  val view: tserver.api.room.RoomViewSnapshot)

    /** Direct successful backend sample, never the previous loop's cached roster or requested applicant. */
    private fun sampleGateFacts(): GateSample? { return try {
        val report = report()
        val phase = when (report.phase) {
            EnginePhase.LOBBY -> RoomPhase.LOBBY
            EnginePhase.IN_MATCH -> RoomPhase.IN_MATCH
            else -> return null
        }
        val room = ports.room.messageSnapshot() ?: return null
        val snapshot = snapshot()
        if (room.sessionId != report.sessionId || room.generation != report.generation || room.phase != report.phase ||
            snapshot.sessionId != report.sessionId || snapshot.generation != report.generation) return null
        val scope = MessageScope(report.sessionId.value, room.instanceId, report.generation.value, phase)
        val connections = snapshot.players.filter { it.connected && it.generation == snapshot.generation }.map { p ->
            ConnectionView(p.id.value, null, p.name, p.slot, (p.team as? LobbyTeam.Fixed)?.index,
                p.id == snapshot.controller, p.remoteHuman, p.ai, p.spectator, p.participantId?.value,
                authenticatedAccount = p.authenticatedAccount.toApiAuthenticatedAccount())
        }
        GateSample(report, snapshot, tserver.api.room.RoomViewSnapshot(scope, ++gateFactsRevision, snapshot.tick,
            connections, null, null, snapshot.teamsLocked))
    } catch (_: Exception) { null } }

    private fun gateFactsCurrent(sample: GateSample): Boolean = try {
        val report = report()
        val room = ports.room.messageSnapshot()
        val current = snapshot()
        report.sessionId == sample.report.sessionId && report.generation == sample.report.generation &&
            report.phase == sample.report.phase && room?.instanceId == sample.view.scope.instanceId &&
            room.sessionId == report.sessionId && room.generation == report.generation && room.phase == report.phase &&
            current.sessionId == sample.snapshot.sessionId && current.generation == sample.snapshot.generation &&
            current.players == sample.snapshot.players && current.controller == sample.snapshot.controller &&
            current.lobbySettings == sample.snapshot.lobbySettings && current.lobbyRules == sample.snapshot.lobbyRules &&
            current.teamsLocked == sample.snapshot.teamsLocked
    } catch (_: Exception) { false }

    private data class StartGateEvaluation(val result: OperationResult, val expected: LobbyWritePrecondition? = null)

    private fun evaluateStartGate(): StartGateEvaluation {
        val runtime = policyRuntime ?: return StartGateEvaluation(OperationResult.Accepted)
        if (runtime.selection().startGates.isEmpty()) return StartGateEvaluation(OperationResult.Accepted)
        val sample = sampleGateFacts() ?: return StartGateEvaluation(startRejected(OperationFailureCode.FACTS_UNAVAILABLE))
        if (sample.report.phase != EnginePhase.LOBBY) return StartGateEvaluation(startRejected(OperationFailureCode.WRONG_PHASE,
            mapOf("phase" to sample.report.phase.name)))
        val snapshot = sample.snapshot
        val players = snapshot.players
        val connected = players.filter { it.connected }
        if (players.size > tserver.api.LobbyState.MAX_MEMBERS || players.any { it.generation != snapshot.generation } ||
            players.map { it.id }.toSet().size != players.size || connected.map { it.slot }.toSet().size != connected.size) {
            return StartGateEvaluation(startRejected(OperationFailureCode.FACTS_UNAVAILABLE))
        }
        val expected = LobbyFactsProjector.precondition(sample.view.scope, snapshot)
        val evaluation = runtime.evaluateStart(sample.view.scope, tserver.room.GamePhase.LOBBY, sample.view)
        val denied = evaluation.decision as? GateDecision.Deny
        if (denied != null) return StartGateEvaluation(startRejected(OperationFailureCode.POLICY_DENIED,
            mapOf("reason" to denied.reason.name)))
        return if (runtime.isCurrent(evaluation) && gateFactsCurrent(sample))
            StartGateEvaluation(OperationResult.Accepted, expected)
        else StartGateEvaluation(startRejected(OperationFailureCode.STALE_FACTS))
    }

    private fun startRejected(code: OperationFailureCode, context: Map<String, String> = emptyMap()): OperationResult.Rejected =
        OperationResult.Rejected(RejectReason.INVALID_STATE, OperationRejectionDetail(code, "session", context + (tserver.game.EXECUTION_NOT_STARTED to "true")))

    internal val automationCoordinator = tserver.runtime.room.RoomAutomationCoordinator(this)

    fun snapshot(): MatchSnapshot = ports.observation.snapshot()

    /**
     * 插件单位读取入口。只在当前对局内同步采样；查询上限由引擎明确拒绝，
     * 本方法不截断结果，也不把捕获的旧快照当作当前状态。
     */
    /** 只读资源与单位查询共用会话限流、生命周期和采样完成后的上下文校验。 */
    fun readPlayerResources(query: tserver.game.PlayerResourceQuery): tserver.game.PlayerResourceResult {
        fun reject(reason: tserver.game.ResourceQueryFailure) = tserver.game.PlayerResourceResult.Rejected(reason)
        val before = report()
        if (before.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) return reject(tserver.game.ResourceQueryFailure.NOT_READY)
        val frozen = query.copy(resourceKeys = query.resourceKeys.toSet())
        if (!frozen.valid()) return reject(tserver.game.ResourceQueryFailure.INVALID_ARGUMENT)
        val expected: tserver.game.GameplayContext? = frozen.expectedContext
        if (expected != null && expected != gameplayContext(before)) return reject(tserver.game.ResourceQueryFailure.STALE_CONTEXT)
        if (!unitQueryLimiter.acquire()) return reject(tserver.game.ResourceQueryFailure.RATE_LIMITED)
        val result = try { ports.gameplay.readPlayerResources(frozen) } catch (_: Exception) {
            return reject(tserver.game.ResourceQueryFailure.ENGINE_FAILURE)
        }
        if (result is tserver.game.PlayerResourceResult.Rejected) return result
        val sample = (result as tserver.game.PlayerResourceResult.Available).snapshot
        val current = report()
        return when {
            current.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations() -> reject(tserver.game.ResourceQueryFailure.NOT_READY)
            sample.context != gameplayContext(current) || (expected != null && sample.context != expected) -> reject(tserver.game.ResourceQueryFailure.STALE_CONTEXT)
            sample.ownerSlot != frozen.ownerSlot || sample.resources.values.any { it.scope != tserver.game.ResourceScope.PLAYER } -> reject(tserver.game.ResourceQueryFailure.ENGINE_FAILURE)
            sample.tick < 0 || sample.resources.keys != frozen.resourceKeys -> reject(tserver.game.ResourceQueryFailure.ENGINE_FAILURE)
            sample.resources.values.any { !it.amount.isFinite() } -> reject(tserver.game.ResourceQueryFailure.INVALID_RESOURCE_VALUE)
            else -> result
        }
    }

    /** 只读资源与单位查询共用会话限流、生命周期和采样完成后的上下文校验。 */
    fun readUnitResources(query: tserver.game.UnitResourceQuery): tserver.game.UnitResourceResult {
        fun reject(reason: tserver.game.ResourceQueryFailure) = tserver.game.UnitResourceResult.Rejected(reason)
        val before = report()
        if (before.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) return reject(tserver.game.ResourceQueryFailure.NOT_READY)
        val frozen = query.copy(resourceKeys = query.resourceKeys.toSet())
        if (!frozen.valid()) return reject(tserver.game.ResourceQueryFailure.INVALID_ARGUMENT)
        val expected: tserver.game.GameplayContext? = frozen.target.context
        if (expected != null && expected != gameplayContext(before)) return reject(tserver.game.ResourceQueryFailure.STALE_CONTEXT)
        if (!unitQueryLimiter.acquire()) return reject(tserver.game.ResourceQueryFailure.RATE_LIMITED)
        val result = try { ports.gameplay.readUnitResources(frozen) } catch (_: Exception) {
            return reject(tserver.game.ResourceQueryFailure.ENGINE_FAILURE)
        }
        if (result is tserver.game.UnitResourceResult.Rejected) return result
        val sample = (result as tserver.game.UnitResourceResult.Available).snapshot
        val current = report()
        return when {
            current.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations() -> reject(tserver.game.ResourceQueryFailure.NOT_READY)
            sample.context != gameplayContext(current) || (expected != null && sample.context != expected) -> reject(tserver.game.ResourceQueryFailure.STALE_CONTEXT)
            sample.target != frozen.target -> reject(tserver.game.ResourceQueryFailure.ENGINE_FAILURE)
            sample.tick < 0 || sample.resources.keys != frozen.resourceKeys -> reject(tserver.game.ResourceQueryFailure.ENGINE_FAILURE)
            sample.resources.values.any { !it.amount.isFinite() } -> reject(tserver.game.ResourceQueryFailure.INVALID_RESOURCE_VALUE)
            else -> result
        }
    }

    fun readUnits(query: UnitQuery = UnitQuery()): UnitQueryResult {
        if (report().phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) {
            return UnitQueryResult.Rejected(UnitGameplayFailure.NOT_READY)
        }
        if (!query.valid()) {
            val reason = if (query.limit !in 1..MAX_UNIT_QUERY_LIMIT) {
                UnitGameplayFailure.LIMIT_EXCEEDED
            } else {
                UnitGameplayFailure.INVALID_ARGUMENT
            }
            return UnitQueryResult.Rejected(reason)
        }
        if (!unitQueryLimiter.acquire()) return UnitQueryResult.Rejected(UnitGameplayFailure.RATE_LIMITED)
        val result = try {
            ports.gameplay.readUnits(query)
        } catch (_: Exception) {
            return UnitQueryResult.Rejected(UnitGameplayFailure.ENGINE_FAILURE)
        }
        return when (result) {
            is UnitQueryResult.Rejected -> result
            is UnitQueryResult.Available -> {
                // 采样本身可能跨过 resync；以采样完成后的宿主上下文为准，不能拿调用前的
                // epoch 拒绝刚采样到的第一份新纪元结果。
                val current = report()
                if (current.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) {
                    UnitQueryResult.Rejected(UnitGameplayFailure.NOT_READY)
                } else if (result.snapshot.context != gameplayContext(current)) {
                    UnitQueryResult.Rejected(UnitGameplayFailure.STALE_CONTEXT)
                } else result
            }
        }
    }

    /** Read-only configuration/counters; no live writer and no inferred action availability. */
    fun readActionRules(): tserver.game.UnitActionRulesResult {
        fun ready(report: EngineReport) = report.phase in setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH) &&
            !lifecycle.blocksMutations()
        if (!ready(report())) return tserver.game.UnitActionRulesResult.Rejected(UnitGameplayFailure.NOT_READY)
        if (!unitQueryLimiter.acquire()) return tserver.game.UnitActionRulesResult.Rejected(UnitGameplayFailure.RATE_LIMITED)
        val result = try { ports.gameplay.readActionRules() } catch (_: Exception) {
            return tserver.game.UnitActionRulesResult.Rejected(UnitGameplayFailure.ENGINE_FAILURE)
        }
        return when (result) {
            is tserver.game.UnitActionRulesResult.Rejected -> result
            is tserver.game.UnitActionRulesResult.Available -> {
                val current = report()
                when {
                    !ready(current) -> tserver.game.UnitActionRulesResult.Rejected(UnitGameplayFailure.NOT_READY)
                    result.snapshot.context != gameplayContext(current) ->
                        tserver.game.UnitActionRulesResult.Rejected(UnitGameplayFailure.STALE_CONTEXT)
                    else -> result
                }
            }
        }
    }

    /** 与单位读取共用会话预算；整体失败不能返回部分统计。 */
    fun countUnits(query: tserver.game.UnitCountQuery): tserver.game.UnitCountResult {
        if (report().phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) {
            return tserver.game.UnitCountResult.Rejected(UnitGameplayFailure.NOT_READY)
        }
        if (!query.valid()) return tserver.game.UnitCountResult.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        if (!unitQueryLimiter.acquire()) return tserver.game.UnitCountResult.Rejected(UnitGameplayFailure.RATE_LIMITED)
        val result = try { ports.gameplay.countUnits(query) } catch (_: Exception) {
            return tserver.game.UnitCountResult.Rejected(UnitGameplayFailure.ENGINE_FAILURE)
        }
        return when (result) {
            is tserver.game.UnitCountResult.Rejected -> result
            is tserver.game.UnitCountResult.Available -> {
                val current = report()
                if (current.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) {
                    tserver.game.UnitCountResult.Rejected(UnitGameplayFailure.NOT_READY)
                } else if (result.snapshot.context != gameplayContext(current)) {
                    tserver.game.UnitCountResult.Rejected(UnitGameplayFailure.STALE_CONTEXT)
                } else result
            }
        }
    }

    /**
     * 插件单位写入入口。只表达无参数 Mod action，且只在对局阶段、结束流程空闲时提交。
     * operationId 的去重由持有插件租约的宿主层负责；这里校验当前上下文并让引擎二次校验引用。
     */
    fun submitUnitAction(operationId: String, request: UnitActionRequest): UnitActionSubmission {
        if (lobbyPolicyReadOnly()) return UnitActionSubmission.Rejected(UnitGameplayFailure.NOT_READY)
        val report = report()
        val context = gameplayContext(report)
        if (report.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) {
            return UnitActionSubmission.Rejected(UnitGameplayFailure.NOT_READY)
        }
        if (!operationId.matches(OPERATION_ID_PATTERN)) {
            return UnitActionSubmission.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        }
        if (request.target.context != context) {
            return UnitActionSubmission.Rejected(UnitGameplayFailure.STALE_CONTEXT)
        }
        if (request.target.id < 0 || request.actionId.isBlank() || '\u0000' in request.actionId) {
            return UnitActionSubmission.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        }
        val observation = snapshot()
        if (observation.sessionId != report.sessionId || observation.generation != report.generation) {
            return UnitActionSubmission.Rejected(UnitGameplayFailure.STALE_CONTEXT)
        }
        return try {
            ports.gameplay.submitUnitAction(request)
        } catch (_: Exception) {
            // 异常可能发生在引擎已入队之后；没有可确认的回执时只能报告 Unknown。
            UnitActionSubmission.Unknown(context)
        }
    }

    /**
     * 插件单位生成入口：只在对局阶段、结束流程空闲时；玩家存活与类型白名单由引擎侧再校验。
     */
    fun spawnUnit(request: tserver.game.UnitSpawnRequest): tserver.game.UnitSpawnSubmission {
        if (lobbyPolicyReadOnly()) return tserver.game.UnitSpawnSubmission.Rejected(UnitGameplayFailure.NOT_READY)
        val report = report()
        if (report.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) {
            return tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
        }
        if (!request.valid()) {
            return tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.INVALID_ARGUMENT)
        }
        val observation = snapshot()
        if (observation.sessionId != report.sessionId || observation.generation != report.generation) {
            return tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.STALE_CONTEXT)
        }
        return try {
            ports.gameplay.spawnUnit(request)
        } catch (_: Exception) {
            tserver.game.UnitSpawnSubmission.Unknown(gameplayContext(report))
        }
    }

    /** True only for a backend with the final context/participant guard; errors are unsupported. */
    fun supportsTrackedSpawns(): Boolean = try { ports.gameplay.supportsTrackedSpawns() } catch (_: Exception) { false }

    /** New tracked path never falls back to the old slot-only spawn API. */
    fun spawnGuardedUnit(request: tserver.game.GuardedUnitSpawnRequest,
        authorized: () -> Boolean = { true }): tserver.game.UnitSpawnSubmission {
        fun rejected(reason: UnitGameplayFailure) = tserver.game.UnitSpawnSubmission.Rejected(reason)
        if (lobbyPolicyReadOnly()) return rejected(UnitGameplayFailure.NOT_READY)
        if (!request.valid()) return rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        if (!supportsTrackedSpawns()) return rejected(UnitGameplayFailure.UNSUPPORTED)
        val before = try { report() } catch (_: Exception) { return rejected(UnitGameplayFailure.NOT_READY) }
        if (before.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) return rejected(UnitGameplayFailure.NOT_READY)
        if (gameplayContext(before) != request.expectedContext) return rejected(UnitGameplayFailure.STALE_CONTEXT)
        val sampled = try { snapshot() } catch (_: Exception) { return rejected(UnitGameplayFailure.NOT_READY) }
        val after = try { report() } catch (_: Exception) { return rejected(UnitGameplayFailure.NOT_READY) }
        if (after.phase != EnginePhase.IN_MATCH || lifecycle.blocksMutations()) return rejected(UnitGameplayFailure.NOT_READY)
        if (gameplayContext(after) != request.expectedContext || sampled.sessionId != after.sessionId ||
            sampled.generation != after.generation) return rejected(UnitGameplayFailure.STALE_CONTEXT)
        val start = sampled.startFacts ?: return rejected(UnitGameplayFailure.NOT_READY)
        val participants = sampled.startParticipants ?: return rejected(UnitGameplayFailure.NOT_READY)
        val origin = after.matchTimeOrigin ?: return rejected(UnitGameplayFailure.NOT_READY)
        if (origin.matchId.isBlank()) return rejected(UnitGameplayFailure.NOT_READY)
        if (before.matchTimeOrigin != origin || start.origin != origin || start.generation != after.generation)
            return rejected(UnitGameplayFailure.STALE_CONTEXT)
        if (participants.any { it.generation != after.generation || it.participantId == null } ||
            participants.map { it.participantId }.distinct().size != participants.size ||
            participants.map { it.slot }.distinct().size != participants.size)
            return rejected(UnitGameplayFailure.NOT_READY)
        val original = participants.singleOrNull { it.participantId == request.expectedParticipantId }
            ?: return rejected(UnitGameplayFailure.NOT_FOUND)
        if (original.slot != request.ownerSlot) return rejected(UnitGameplayFailure.STALE_CONTEXT)
        val currentCandidates = sampled.participants.filter { it.participantId == request.expectedParticipantId }
        if (currentCandidates.isEmpty()) return rejected(UnitGameplayFailure.NOT_FOUND)
        val current = currentCandidates.singleOrNull() ?: return rejected(UnitGameplayFailure.NOT_READY)
        if (current.generation != after.generation || current.slot != request.ownerSlot ||
            sampled.participants.any { it.slot == request.ownerSlot && it.participantId != request.expectedParticipantId })
            return rejected(UnitGameplayFailure.STALE_CONTEXT)
        if (original.spectator == null || current.spectator == null || current.ai == null)
            return rejected(UnitGameplayFailure.NOT_READY)
        if (original.spectator == true || current.spectator == true || (!current.remoteHuman && current.ai != true))
            return rejected(UnitGameplayFailure.NOT_AUTHORIZED)
        // Capability/report/observation callbacks may revoke the plugin lease while retaining valid facts.
        // Check once more after all those callbacks, outside locks, immediately before entering the backend.
        val permitted = try { authorized() } catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            tserver.runtime.plugin.rethrowFatalPluginError(error)
            false
        }
        if (!permitted) return rejected(UnitGameplayFailure.OWNER_CLOSED)
        // Full context, frozen start identity and current official Player identity are compared again
        // by the backend on the game thread. After crossing that call, failures can only be Unknown.
        return try { ports.gameplay.spawnGuardedUnit(request) } catch (_: Exception) {
            tserver.game.UnitSpawnSubmission.Unknown(request.expectedContext)
        }
    }

    private fun gameplayContext(report: EngineReport): GameplayContext =
        GameplayContext(report.sessionId, report.generation, report.epoch)

    /** Explicit directory reads may update a detached cache; observation/gates never scan catalogs. */
    fun lobbyCatalog(): LobbyCatalog? {
        if (lobbyPolicyReadOnly()) return cachedLobbyCatalog()
        val sampled = ports.observation.lobbyCatalog()
        catalogAttempt = report().let { it.sessionId to it.generation }
        catalogCache = sampled?.copy(
            maps = java.util.Collections.unmodifiableList(ArrayList(sampled.maps)),
            startingUnits = java.util.Collections.unmodifiableList(ArrayList(sampled.startingUnits)),
            disabledMapTypes = java.util.Collections.unmodifiableSet(LinkedHashSet(sampled.disabledMapTypes)))
        return catalogCache
    }

    fun cachedLobbyCatalog(): LobbyCatalog? = catalogCache?.takeIf { it.generation == report().generation }

    /** Host lifecycle/input boundary only. Never called by snapshot(), gate callbacks or plan reads. */
    private fun warmLobbyCatalog() {
        if (lobbyPolicyReadOnly()) return
        // Optional cache maintenance must not rethrow a report failure already owned by lifecycle.poll().
        val current = try { report() } catch (_: Exception) { return }
        if (current.phase != EnginePhase.LOBBY) return
        val context = current.sessionId to current.generation
        if (catalogAttempt == context) return
        catalogAttempt = context // A null/failing backend is attempted once, not polled every tick.
        catalogCache = try {
            val catalog = ports.observation.lobbyCatalog()?.takeIf { it.generation == current.generation }
            catalog?.copy(maps = java.util.Collections.unmodifiableList(ArrayList(catalog.maps)),
                startingUnits = java.util.Collections.unmodifiableList(ArrayList(catalog.startingUnits)),
                disabledMapTypes = java.util.Collections.unmodifiableSet(LinkedHashSet(catalog.disabledMapTypes)))
        } catch (_: Exception) { null }
    }

    fun supportsNativeLobbyGate(): Boolean = ports.room.supportsNativeLobbyGate()

    fun lobbyOperationSupport(): Set<LobbyOperationKind> = ports.room.lobbyOperationSupport()

    fun messageSnapshot(): tserver.game.MessageRoomSnapshot? = ports.room.messageSnapshot()

    fun supportsConnectionRedirect(): Boolean = ports.room.supportsConnectionRedirect()

    /** 调用者已通过宿主转移策略；实际连接复查及协议发送由适配器执行。 */
    fun redirectConnection(request: tserver.game.ConnectionRedirectRequest): tserver.room.RedirectSubmission =
        if (lobbyPolicyReadOnly()) tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.NOT_READY)
        else ports.room.redirectConnection(request)

    fun sendMessage(target: tserver.game.MessageConnectionRef, frame: tserver.game.ChatFrame): tserver.game.ChatSendResult =
        if (lobbyPolicyReadOnly()) tserver.game.ChatSendResult.Rejected(tserver.game.ChatSendFailure.NOT_READY)
        else ports.room.sendMessage(target, frame)

    fun drainTextCommands(): List<tserver.game.PlayerTextCommand> =
        if (lobbyPolicyReadOnly()) emptyList() else ports.room.drainTextCommands()

    fun completeTextCommand(input: tserver.game.PlayerTextCommand, result: tserver.game.RoomRequestResult) =
        if (lobbyPolicyReadOnly()) null else ports.room.completeTextCommand(input, result)

    fun roomRequestReceipt(id: tserver.game.RoomRequestId) = ports.room.roomRequestReceipt(id)
    fun roomRequestReceipts() = ports.room.roomRequestReceipts()
    fun roomRequestReceiptStats() = ports.room.roomRequestReceiptStats()

    /** Per invocation, including reentrant guards: only crossing the backend call boundary spends this proof. */
    private class RoomRequestSubmission {
        var enteredBackend = false
            private set
        fun invoke(action: () -> OperationResult): OperationResult {
            enteredBackend = true
            return action()
        }
    }

    private fun requestAcknowledgement(result: OperationResult, submission: RoomRequestSubmission): RoomRequestResult =
        if (result is OperationResult.Rejected && !submission.enteredBackend) RoomRequestResult.Rejected(result.reason, result.detail)
        else result.toRoomRequestResult()

    private fun combineRequestFailures(first: Throwable, second: Throwable): Throwable {
        if (first is InterruptedException || second is InterruptedException) Thread.currentThread().interrupt()
        val primary = when {
            first !is Exception -> first
            second !is Exception -> second
            first is InterruptedException -> first
            second is InterruptedException -> second
            else -> first
        }
        if (first !== second) primary.addSuppressed(if (primary === first) second else first)
        return primary
    }

    private fun processQueued(submission: RoomRequestSubmission, ack: (RoomRequestResult) -> Unit,
                              action: () -> OperationResult): OperationResult {
        val result = try { action() } catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            val rejected = OperationResult.Rejected(RejectReason.INVALID_STATE)
            try { ack(requestAcknowledgement(rejected, submission)) }
            catch (ackError: Throwable) { throw combineRequestFailures(error, ackError) }
            if (error !is Exception || error is InterruptedException) throw error
            LOG.log(Level.WARNING, "Queued room request failed", error)
            return rejected
        }
        ack(requestAcknowledgement(result, submission))
        return result
    }

    private fun <T, R> processQueuedBatch(requests: List<T>, ack: (T, RoomRequestResult) -> Unit,
                                        action: (T, RoomRequestSubmission) -> OperationResult,
                                        outcome: (T, OperationResult) -> R): List<R> = requests.mapIndexed { index, request ->
        try {
            val submission = RoomRequestSubmission()
            val result = processQueued(submission, { ack(request, it) }) { action(request, submission) }
            outcome(request, result)
        } catch (error: Throwable) {
            // Drain already marked the whole batch DISPATCHED. These tail handlers were never invoked.
            var failure = error
            for (tail in index + 1 until requests.size) {
                try { ack(requests[tail], RoomRequestResult.Rejected(RejectReason.INVALID_STATE)) }
                catch (ackError: Throwable) { failure = combineRequestFailures(failure, ackError) }
            }
            throw failure
        }
    }

    fun drainConnectionEvents(): List<tserver.game.ConnectionEvent> =
        if (lobbyPolicyReadOnly()) emptyList() else ports.room.drainConnectionEvents()

    fun sendPrivateChat(player: PlayerId, generation: MatchGeneration, text: String): OperationResult {
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        if (report().generation != generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        return ports.room.sendPrivateChat(player, generation, text)
    }

    fun load(): OperationResult = if (lobbyPolicyReadOnly()) lobbyReadOnlyRejection() else if (lifecycle.blocksMutations()) {
        OperationResult.Rejected(RejectReason.INVALID_STATE)
    } else ports.lifecycle.load()

    /**
     * Compatibility entry with no authenticated provenance. Never infer TRUSTED_HOST from Server.
     * Host commands and lease-bound plugin adapters must use the dedicated entries below.
     */
    fun applyLobbyAction(request: LobbyRequest): OperationResult =
        applyLobbyAction(request, RoomRequestSubmission(), LobbyCaller(LobbyActionSource.PLUGIN))

    /** Only the host's authenticated command/console dispatcher calls this; not a plugin capability. */
    internal fun applyTrustedLobbyAction(request: LobbyRequest): OperationResult =
        applyLobbyAction(request, RoomRequestSubmission(), trustedLobbyCaller(request.actor))

    /** Host input proved execution may have occurred, but could not confirm its effect. */
    internal fun recordTrustedLobbyUncertainty(snapshot: MatchSnapshot, instanceId: String) {
        automationCoordinator.recordExternalLobbyUncertainty(
            MessageScope(snapshot.sessionId.value, instanceId, snapshot.generation.value, RoomPhase.LOBBY),
            "HOST_LOBBY_EXECUTION_UNCERTAIN")
    }


    internal fun applyPluginLobbyAction(owner: String, request: LobbyRequest, expected: LobbyWritePrecondition,
                                        authorized: () -> Boolean = { true }): OperationResult {
        if (request.actor != RoomActor.Server) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        return applyLobbyAction(request, RoomRequestSubmission(), LobbyCaller(LobbyActionSource.PLUGIN, owner), expected, authorized)
    }

    private data class LobbyCaller(val source: LobbyActionSource, val owner: String? = null)

    private fun trustedLobbyCaller(actor: RoomActor) = LobbyCaller(
        if (actor is RoomActor.Player) LobbyActionSource.PLAYER else LobbyActionSource.TRUSTED_HOST)

    private data class LobbyWriteSample(val report: EngineReport, val scope: MessageScope,
                                       val snapshot: MatchSnapshot, val expected: LobbyWritePrecondition)

    /** One direct sample, detached before calling plugins; no cached room view or catalog. */
    private fun sampleLobbyWrite(): LobbyWriteSample? = try {
        val before = report()
        if (before.phase != EnginePhase.LOBBY || lifecycle.blocksMutations()) null else {
            val message = ports.room.messageSnapshot()
            val raw = snapshot()
            val after = report()
            if (message == null || message.phase != EnginePhase.LOBBY || after.phase != before.phase ||
                before.sessionId != after.sessionId || before.generation != after.generation ||
                message.sessionId != before.sessionId || message.generation != before.generation ||
                raw.sessionId != before.sessionId || raw.generation != before.generation ||
                raw.players.size > 1024 || raw.players.any { it.generation != raw.generation } ||
                raw.players.map { it.id }.distinct().size != raw.players.size ||
                raw.players.filter { it.connected }.map { it.slot }.distinct().size != raw.players.count { it.connected }) null
            else {
                val scope = MessageScope(before.sessionId.value, message.instanceId, before.generation.value, RoomPhase.LOBBY)
                LobbyWriteSample(before, scope, raw, LobbyFactsProjector.precondition(scope, raw))
            }
        }
    } catch (_: Exception) { null }

    private fun applyLobbyAction(request: LobbyRequest, submission: RoomRequestSubmission, caller: LobbyCaller,
                                 expected: LobbyWritePrecondition? = null, authorized: () -> Boolean = { true }): OperationResult {
        failedStart()?.let { return it }
        automationCoordinator.lobbyWriteBlock(report())?.let { return startRejected(
            OperationFailureCode.POLICY_DENIED, mapOf("coordination" to it)) }
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        if (automationCoordinator.collecting) return startRejected(OperationFailureCode.POLICY_DENIED,
            mapOf("coordination" to "OBSERVATION_READ_ONLY"))
        lobbyWriteInProgress = true
        try {
            if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
            if (caller.source == LobbyActionSource.PLAYER && request.actor !is RoomActor.Player)
                return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            val guarded = expected != null || policyRuntime?.lobbyActionSelection()?.isNotEmpty() == true
            val sample = if (guarded) sampleLobbyWrite() ?: return lobbyRejected(
                OperationFailureCode.FACTS_UNAVAILABLE, "FACTS_UNAVAILABLE") else null
            val report = sample?.report ?: report()
            if (report.phase != EnginePhase.LOBBY) return OperationResult.Rejected(phaseReason(report.phase))
            if (request.generation != report.generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
            val snapshot = sample?.snapshot ?: snapshot()
            if (snapshot.sessionId != report.sessionId || snapshot.generation != request.generation) {
                return OperationResult.Rejected(RejectReason.STALE_GENERATION)
            }
            if (expected != null && sample?.expected != expected) return lobbyRejected(OperationFailureCode.STALE_FACTS, "STALE_FACTS")
            validateLobbyRequest(request, snapshot)?.let { return it }
            val intent = if (sample != null) LobbyActionProjection.intent(request.action, sample.expected) else null
            return gateLobbyWrite(sample, caller, request.actor, intent, authorized) {
                submission.invoke {
                    if (sample == null) ports.room.applyLobbyAction(request)
                    else ports.room.applyGuardedLobbyAction(request, sample.expected)
                }
            }
        } finally {
            lobbyWriteInProgress = false
        }
    }

    /** Permissions and engine hard rules are prerequisites, never overridden by an Allow. */
    private fun validateLobbyRequest(request: LobbyRequest, snapshot: MatchSnapshot): OperationResult.Rejected? {
        val actor = request.actor
        if (actor is RoomActor.Player) {
            if (snapshot.players.none { it.id == actor.id && it.generation == request.generation &&
                    it.connected && it.remoteHuman && it.ai != true }) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            val own = when (val action = request.action) {
                is LobbyAction.MovePlayer -> action.player == actor.id
                is LobbyAction.SetTeam -> action.player == actor.id
                else -> false
            }
            if (snapshot.controller != actor.id && !own) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        if (!LobbyActionArguments.valid(request.action)) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        (request.action as? LobbyAction.UpdateSettings)?.patch?.let { patch ->
            val rules = snapshot.lobbyRules
            if (patch.revealedMap != null && rules?.revealedMap == null ||
                patch.roomLocked != null && rules?.roomLocked == null ||
                patch.unitCap != null && rules?.unitCap?.let { it in 1..1_000_000 } != true) {
                return lobbyRejected(OperationFailureCode.FACTS_UNAVAILABLE, "REQUESTED_RULE_NOT_OBSERVED")
            }
        }
        val target = when (val action = request.action) {
            is LobbyAction.RemovePlayer -> action.player
            is LobbyAction.MovePlayer -> action.player
            is LobbyAction.SetTeam -> action.player
            is LobbyAction.RemoveAi -> action.target.player
            else -> null
        }
        if (target != null && snapshot.players.none { it.id == target && it.generation == request.generation && it.connected }) {
            return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        }
        val expectedSlot = when (val action = request.action) {
            is LobbyAction.MovePlayer -> action.expectedSlot
            is LobbyAction.SetTeam -> action.expectedSlot
            else -> null
        }
        val expectedJoin = when (val action = request.action) {
            is LobbyAction.MovePlayer -> action.expectedJoinSequence
            is LobbyAction.SetTeam -> action.expectedJoinSequence
            else -> null
        }
        if (expectedSlot != null && snapshot.players.none { it.id == target && it.slot == expectedSlot } ||
            expectedJoin != null && snapshot.players.none { it.id == target && it.joinSequence == expectedJoin }) {
            return lobbyRejected(OperationFailureCode.STALE_FACTS, "STALE_MEMBER_REFERENCE")
        }
        fun exact(ref: LobbyMemberReference) = snapshot.players.singleOrNull { it.id == ref.player &&
            it.joinSequence == ref.joinSequence && it.slot == ref.slot && it.connected && it.generation == request.generation }
        when (val action = request.action) {
            is LobbyAction.RemoveAi -> if (exact(action.target)?.let { it.ai == true && !it.remoteHuman } != true)
                return lobbyRejected(OperationFailureCode.STALE_FACTS, "STALE_AI_REFERENCE")
            is LobbyAction.SwapPlayers -> if (exact(action.first) == null || exact(action.second) == null)
                return lobbyRejected(OperationFailureCode.STALE_FACTS, "STALE_MEMBER_REFERENCE")
            else -> Unit
        }
        val selfService = when (val action = request.action) {
            is LobbyAction.MovePlayer -> action.selfService
            is LobbyAction.SetTeam -> action.selfService
            else -> false
        }
        if (selfService && (actor !is RoomActor.Player || target != actor.id))
            return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        val assignment = request.action is LobbyAction.MovePlayer || request.action is LobbyAction.SetTeam ||
            request.action is LobbyAction.SwapPlayers
        if (assignment && snapshot.teamsLocked == true && actor is RoomActor.Player &&
            (selfService || snapshot.controller != actor.id)) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        if (request.action is LobbyAction.SetTeam && snapshot.lobbyRules?.fixedTeams == true)
            return lobbyRejected(OperationFailureCode.POLICY_DENIED, "FIXED_TEAMS")
        if ((request.action as? LobbyAction.MovePlayer)?.position == LobbyPosition.Spectator &&
            snapshot.lobbyRules?.allowSpectators == false) return lobbyRejected(OperationFailureCode.POLICY_DENIED, "SPECTATORS_DISABLED")
        // Directory, capacity, final authority, fixed-team move mapping and occupancy are checked by
        // the adapter again in the SAME final critical section as the complete expected fact guard.
        return null
    }

    private fun gateLobbyWrite(sample: LobbyWriteSample?, caller: LobbyCaller, actor: RoomActor,
                               intent: LobbyActionIntent?, authorized: () -> Boolean, submit: () -> OperationResult): OperationResult {
        val runtime = policyRuntime
        val selected = runtime?.lobbyActionSelection()?.isNotEmpty() == true
        var gateProof: tserver.runtime.policy.LobbyActionEvaluation? = null
        if (selected) {
            if (!supportsNativeLobbyGate()) return lobbyRejected(OperationFailureCode.FACTS_UNAVAILABLE,
                "NATIVE_LOBBY_GATE_UNSUPPORTED", RejectReason.UNSUPPORTED)
            val facts = (if (intent == null) null else sample?.let { lobbyActionFacts(it, caller, actor, intent) })
                ?: return lobbyRejected(OperationFailureCode.FACTS_UNAVAILABLE, "FACTS_UNAVAILABLE")
            val evaluation = requireNotNull(runtime).evaluateLobbyAction(facts)
            gateProof = evaluation
            if (evaluation.decision != GateDecision.Allow) return lobbyRejected(
                if (evaluation.failure == tserver.runtime.policy.LobbyActionPolicyFailure.STALE_FACTS) OperationFailureCode.STALE_FACTS
                else OperationFailureCode.POLICY_DENIED,
                evaluation.failure?.name ?: (evaluation.decision as? GateDecision.Deny)?.reason?.name ?: "POLICY")
            if (!runtime.isCurrent(evaluation)) return lobbyRejected(OperationFailureCode.STALE_FACTS, "STALE_POLICY")
            // Real fresh resample, not a second plugin invocation and not a replay of the old view.
            val current = sampleLobbyWrite() ?: return lobbyRejected(OperationFailureCode.FACTS_UNAVAILABLE, "FACTS_UNAVAILABLE")
            if (current.expected != sample?.expected || !runtime.isCurrent(evaluation))
                return lobbyRejected(OperationFailureCode.STALE_FACTS, "STALE_FACTS")
        }
        if (!safeLobbyAuthorization(authorized) || lifecycle.blocksMutations() ||
            gateProof?.let { runtime?.isCurrent(it) != true } == true)
            return lobbyRejected(OperationFailureCode.STALE_FACTS, "CALLER_REVOKED")
        // The adapter must compare ALL expected members/rules atomically with the write. No fallback
        // to unguarded execution is allowed for an expected request, even when no gates are selected.
        return submit()
    }

    private fun safeLobbyAuthorization(authorized: () -> Boolean): Boolean = try { authorized() } catch (_: Exception) { false }

    private fun lobbyActionFacts(sample: LobbyWriteSample, caller: LobbyCaller, actor: RoomActor,
                                 intent: LobbyActionIntent): LobbyActionFacts? {
        val prepared = LobbyActionProjection.prepare(sample.expected, caller.source, actor, caller.owner) ?: return null
        val runtime = policyRuntime ?: return null
        // Revision and policy ownership remain here, after the same validation prerequisites.
        return prepared.facts(runtime.roomRef(), sample.scope, ++gateFactsRevision, runtime.revision(), intent)
    }

    /** Compatibility entry; production separates capture/fact delivery from policy execution. */
    fun processPendingRoomRequests(pollEndLifecycle: Boolean = true): RoomProcessingResult =
        processCapturedRoomRequests(captureRoomInput(pollEndLifecycle, captureText = false))

    internal fun captureRoomInput(pollEndLifecycle: Boolean = true, captureText: Boolean = true): RoomInputBatch {
        if (lobbyPolicyReadOnly()) return RoomInputBatch(emptyList(), emptyList(), emptyList(), emptyList())
        ports.room.dispatchRequestNotifications()
        if (pollEndLifecycle) pollLifecycle() else warmLobbyCatalog()
        return RoomInputBatch(ports.room.drainStartRequests().toList(), ports.room.drainLobbyRequests().toList(),
            ports.room.drainKickRequests().toList(), if (captureText) (if (ports.room.supportsPlayerTextInputs()) ports.room.drainPlayerTextInputs()
                else ports.room.drainTextCommands()).toList() else emptyList())
    }

    internal fun processCapturedRoomRequests(input: RoomInputBatch): RoomProcessingResult {
        if (lobbyPolicyReadOnly()) return RoomProcessingResult(lobbyReadOnlyRejection(), emptyList())
        val update = if (phase() == EnginePhase.LOBBY) refreshRoomController() else null
        val outcomes = processQueuedBatch(input.starts,
            { request, result -> ports.room.completeStartRequest(request, result) },
            { request, submission -> requestStartMatch(request.actor, request.generation, submission) }, ::RoomRequestOutcome)
        val lobbyOutcomes = processQueuedBatch(input.lobby,
            { request, result -> ports.room.completeLobbyRequest(request, result) },
            { request, submission -> applyLobbyAction(request, submission, LobbyCaller(LobbyActionSource.PLAYER)) }, ::LobbyRequestOutcome)
        val kicks = processQueuedBatch(input.kicks,
            { request, result -> ports.room.completeKickRequest(request, result) },
            { request, submission -> kickPlayer(request, submission, LobbyCaller(LobbyActionSource.PLAYER)) }, ::PlayerKickOutcome)
        return RoomProcessingResult(update, outcomes, lobbyOutcomes, kicks)
    }

    /** Legacy context-free entry never claims an authenticated player/host origin. */
    fun kickPlayer(request: PlayerKickRequest): OperationResult =
        kickPlayer(request, RoomRequestSubmission(), LobbyCaller(LobbyActionSource.PLUGIN))

    internal fun kickTrustedPlayer(request: PlayerKickRequest): OperationResult =
        kickPlayer(request, RoomRequestSubmission(), trustedLobbyCaller(request.actor))

    internal fun kickPluginPlayer(owner: String, request: PlayerKickRequest, expected: LobbyWritePrecondition,
                                  authorized: () -> Boolean = { true }): OperationResult {
        if (request.actor != RoomActor.Server) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        return kickPlayer(request, RoomRequestSubmission(), LobbyCaller(LobbyActionSource.PLUGIN, owner), expected, authorized)
    }

    private fun kickPlayer(request: PlayerKickRequest, submission: RoomRequestSubmission, caller: LobbyCaller,
                           expected: LobbyWritePrecondition? = null, authorized: () -> Boolean = { true }): OperationResult {
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        if (automationCoordinator.collecting) return lobbyReadOnlyRejection()
        lobbyWriteInProgress = true
        try {
            if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
            if (caller.source == LobbyActionSource.PLAYER && request.actor !is RoomActor.Player)
                return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            val report = report()
            if (report.phase != EnginePhase.LOBBY && report.phase != EnginePhase.IN_MATCH)
                return OperationResult.Rejected(phaseReason(report.phase))
            if (request.sessionId != report.sessionId || request.generation != report.generation)
                return OperationResult.Rejected(RejectReason.STALE_GENERATION)
            // The new gate never grants match moderation. Match kicks retain ALL old permission checks.
            val guarded = report.phase == EnginePhase.LOBBY &&
                (expected != null || policyRuntime?.lobbyActionSelection()?.isNotEmpty() == true)
            if (expected != null && report.phase != EnginePhase.LOBBY)
                return lobbyRejected(OperationFailureCode.STALE_FACTS, "WRONG_PHASE")
            val sample = if (guarded) sampleLobbyWrite() ?: return lobbyRejected(OperationFailureCode.FACTS_UNAVAILABLE,
                "FACTS_UNAVAILABLE") else null
            if (expected != null && sample?.expected != expected) return lobbyRejected(OperationFailureCode.STALE_FACTS, "STALE_FACTS")
            val roster = sample?.snapshot ?: snapshot()
            if (roster.sessionId != request.sessionId || roster.generation != request.generation)
                return OperationResult.Rejected(RejectReason.STALE_GENERATION)
            val actor = request.actor
            if (actor is RoomActor.Player) {
                if (roster.controller != actor.id || roster.players.none {
                        it.id == actor.id && it.connected && it.remoteHuman && it.ai != true && it.generation == request.generation
                    } || actor.id == request.target) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            }
            if (!validKickReason(request.reason)) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
            if (roster.players.none { it.id == request.target && it.connected && it.remoteHuman && it.ai != true &&
                    it.generation == request.generation }) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
            if (report.phase == EnginePhase.IN_MATCH) {
                if (!safeLobbyAuthorization(authorized)) return lobbyRejected(OperationFailureCode.STALE_FACTS, "CALLER_REVOKED")
                return submission.invoke { ports.room.kickPlayer(request) }
            }
            val intent = sample?.let { LobbyActionIntent.KickPlayer(
                LobbyActionProjection.run { it.expected.members.single { p -> p.player == request.target && p.connected }.publicRef() }, request.reason) }
            return gateLobbyWrite(sample, caller, actor, intent, authorized) {
                submission.invoke {
                    if (sample == null) ports.room.kickPlayer(request)
                    else ports.room.kickGuardedPlayer(request, sample.expected)
                }
            }
        } finally {
            lobbyWriteInProgress = false
        }
    }

    /** 由会话编排器在战役室名册变化后串行调用；策略存在时由 CONTROLLER 统一评估。 */
    fun refreshRoomController(): OperationResult {
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (phase() != EnginePhase.LOBBY) return rejectedForPhase()
        val snapshot = snapshot()
        val decision = policyRuntime?.let { runtime ->
            val report = report()
            val room = ports.room.messageSnapshot() ?: return OperationResult.Rejected(RejectReason.INVALID_STATE)
            if (room.sessionId != report.sessionId || room.generation != report.generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
            val scope = MessageScope(report.sessionId.value, room.instanceId, report.generation.value, RoomPhase.LOBBY)
            val connections = snapshot.players.filter { it.connected && it.generation == snapshot.generation }.map { p -> ConnectionView(
                p.id.value, null, p.name, p.slot, (p.team as? LobbyTeam.Fixed)?.index,
                p.id == snapshot.controller, p.remoteHuman, p.ai, p.spectator, p.participantId?.value,
                authenticatedAccount = p.authenticatedAccount.toApiAuthenticatedAccount(),
            ) }
            runtime.evaluateController(scope, connections, snapshot.controller?.value) {
                hostPolicy.select(snapshot)?.let { ControllerDecision.Assign(it.value) } ?: ControllerDecision.NoController
            }.decision
        } ?: (hostPolicy.select(snapshot)?.let { ControllerDecision.Assign(it.value) } ?: ControllerDecision.NoController)
        val selected = when (decision) {
            is ControllerDecision.Assign -> PlayerId(decision.playerId)
            ControllerDecision.NoController -> null
            ControllerDecision.UseDefault -> hostPolicy.select(snapshot)
        }
        if (selected != null && !eligibleController(snapshot, selected)) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        if (selected == snapshot.controller) return OperationResult.Accepted
        return ports.room.assignController(RoomControllerAssignment(selected, snapshot.generation))
    }

    private fun eligibleController(snapshot: MatchSnapshot, player: PlayerId): Boolean = snapshot.players.any {
        it.id == player && it.generation == snapshot.generation && it.connected &&
            it.remoteHuman && it.ai != true
    }

    /** 仅供已认证连接产生的开局请求；调用者不能从聊天参数自行声明 actor。 */
    fun requestStartMatch(actor: PlayerId, generation: MatchGeneration): OperationResult =
        requestStartMatch(actor, generation, RoomRequestSubmission())

    private fun requestStartMatch(actor: PlayerId, generation: MatchGeneration,
                                  submission: RoomRequestSubmission): OperationResult {
        failedStart()?.let { return it }
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        automationCoordinator.startBlock(report())?.let {
            return startRejected(OperationFailureCode.POLICY_DENIED, mapOf("coordination" to it))
        }
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (phase() != EnginePhase.LOBBY) return rejectedForPhase()
        val snapshot = snapshot()
        if (generation != snapshot.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        if (snapshot.controller != actor || snapshot.players.none {
                it.id == actor && it.generation == generation && it.connected && it.remoteHuman
            }) {
            return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        return startGuard {
            val gate = evaluateStartGate()
            val rejected = gate.result as? OperationResult.Rejected
            if (rejected != null) rejected else submission.invoke {
                val request = ControllerStartRequest(actor, generation)
                gate.expected?.let { ports.room.startMatchAsController(request, it) }
                    ?: ports.room.startMatchAsController(request)
            }
        }
    }


    fun openLobby(): OperationResult {
        failedStart()?.let { return it }
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (report().phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        val result = ports.lifecycle.openLobby()
        if (result == OperationResult.Accepted) warmLobbyCatalog()
        return result
    }

    // 从战役室开始对局
    fun startMatch(): OperationResult = startMatch { true }

    /** Revalidate the initiating plugin after StartGate callbacks, immediately before engine submission. */
    internal fun startMatch(authorized: () -> Boolean): OperationResult {
        failedStart()?.let { return it }
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        automationCoordinator.startBlock(report())?.let {
            return startRejected(OperationFailureCode.POLICY_DENIED, mapOf("coordination" to it))
        }
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        // 启动检查, 现在是否在战役室, 允许开局吗?
        if (report().phase != EnginePhase.LOBBY) {
            // 不在战役室就拒绝
            return rejectedForPhase()
        }
        // 在战役室那就启动
        return startGuard {
            val gate = evaluateStartGate()
            val rejected = gate.result as? OperationResult.Rejected
            if (rejected != null) rejected
            else if (!authorized()) startRejected(OperationFailureCode.STALE_FACTS)
            else gate.expected?.let(ports.lifecycle::startMatch) ?: ports.lifecycle.startMatch()
        }
    }

    // 返回大厅
    fun returnToLobby(delaySeconds: Int = 0): OperationResult {
        val report = report()
        return requestEnd(SessionEndRequest(report.sessionId, report.generation,
            SessionEndTarget.RETURN_TO_LOBBY, SessionEndReason.ADMINISTRATIVE, delaySeconds))
    }

    /** Compatibility automation is always automatic; only CommandCall carries trusted human authority. */
    internal fun requestAutomaticReturn(owner: String, scope: MessageScope, delaySeconds: Int,
                                        active: () -> Boolean): OperationResult {
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        if (delaySeconds !in 0..3600) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        val report = report()
        if (scope.sessionId != report.sessionId.value || scope.generation != report.generation.value)
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        if (scope.phase != RoomPhase.IN_MATCH || report.phase != EnginePhase.IN_MATCH) return rejectedForPhase()
        observePolicyScope(scope)
        val ledger = automaticEndIntentLedger()
        ledger.reconcile(::lifecycleStatus)
        val proposal = tserver.api.policy.AutomaticEndDecision.Propose(
            tserver.api.policy.AutomaticEndAction.RETURN_TO_LOBBY, java.time.Duration.ofSeconds(delaySeconds.toLong()),
            "legacy-return-to-lobby")
        val plan = ledger.offer(owner, scope, null, tserver.api.policy.AutomaticEndIntentSource.LEGACY_AUTOMATION,
            proposal, SessionEndReason.POLICY, 0, policyRuntime?.revision() ?: 0,
            automaticEndEvidence(snapshot()), active)
        if (plan.proposal != proposal) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        tserver.runtime.policy.AutomaticEndIntentExecutor.execute(this, policyRuntime, ledger, plan, scope)
        return when (plan.state) {
            tserver.api.policy.AutomaticEndIntentState.PLANNED, tserver.api.policy.AutomaticEndIntentState.PENDING,
            tserver.api.policy.AutomaticEndIntentState.COMPLETED -> OperationResult.Accepted
            tserver.api.policy.AutomaticEndIntentState.STALE, tserver.api.policy.AutomaticEndIntentState.CANCELLED ->
                OperationResult.Rejected(RejectReason.STALE_GENERATION)
            else -> OperationResult.Rejected(plan.attempts.lastOrNull()?.rejectionCode?.let { code ->
                RejectReason.entries.firstOrNull { it.name == code }
            } ?: RejectReason.INVALID_STATE)
        }
    }

    /** 插件命令使用的应用入口；权限由当前真实连接与控制者事实再次确认。 */
    fun requestGamePause(actor: RoomActor, generation: MatchGeneration, paused: Boolean): tserver.game.GamePauseResult {
        val current = report()
        if (generation != current.generation) return tserver.game.GamePauseResult.STALE
        if (current.phase != EnginePhase.IN_MATCH) return tserver.game.GamePauseResult.WRONG_PHASE
        return ports.room.setGamePaused(tserver.game.GamePauseRequest(actor, current.sessionId, generation, paused))
    }

    fun requestReturnToLobby(actor: RoomActor, generation: MatchGeneration, delaySeconds: Int = 0): OperationResult {
        val report = report()
        if (generation != report.generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        if (report.phase != EnginePhase.IN_MATCH) return rejectedForPhase()
        if (actor is RoomActor.Player) {
            val snapshot = snapshot()
            if (!allowControllerReturn || snapshot.controller != actor.id || snapshot.players.none {
                    it.id == actor.id && it.connected && it.remoteHuman
                }) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        return returnToLobby(delaySeconds)
    }

    fun destroy(): OperationResult {
        val report = report()
        return requestEnd(SessionEndRequest(report.sessionId, report.generation,
            SessionEndTarget.CLOSE, SessionEndReason.ADMINISTRATIVE))
    }

    fun submit(command: LockstepCommand): Submission {
        if (lobbyPolicyReadOnly()) return Submission.Rejected(RejectReason.NOT_AUTHORIZED)
        if (lifecycle.blocksMutations()) return Submission.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (report.phase != EnginePhase.IN_MATCH) {
            return Submission.Rejected(phaseReason(report.phase))
        }
        if (command.generation != report.generation) {
            return Submission.Rejected(RejectReason.STALE_GENERATION)
        }
        // 尚未进入引擎的旧上下文明确拒绝；Unknown 只用于已经入队后失联的操作。
        if (command.epoch != report.epoch) return Submission.Rejected(RejectReason.STALE_GENERATION)
        return ports.lockstep.submit(command)
    }

    fun sendChat(text: String): OperationResult {
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        if (report().phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.room.sendChat(text)
    }

    fun disconnect(player: PlayerId): OperationResult {
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        val report = report()
        if (report.phase == EnginePhase.LOBBY && policyRuntime?.lobbyActionSelection()?.isNotEmpty() == true) {
            // Legacy lobby disconnect must not bypass selected moderation gates.
            return kickPlayer(PlayerKickRequest(RoomActor.Server, report.sessionId, report.generation, player))
        }
        if (report.phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.room.disconnect(player, report.generation)
    }

    fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult {
        if (lobbyPolicyReadOnly()) return lobbyReadOnlyRejection()
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (report.phase != EnginePhase.LOBBY) {
            return rejectedForPhase()
        }
        if (assignment.generation != report.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        return applyLobbyAction(LobbyRequest(RoomActor.Server, assignment.generation,
            LobbyAction.SetTeam(assignment.player, LobbyTeam.Fixed(assignment.team))))
    }

    private fun rejectedForPhase(): OperationResult = OperationResult.Rejected(phaseReason(report().phase))

    private fun phaseReason(phase: EnginePhase): RejectReason = when (phase) {
        EnginePhase.DESTROYED -> RejectReason.DESTROYED
        else -> RejectReason.INVALID_STATE
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(GameSession::class.java.name)
        const val MAX_UNIT_QUERY_LIMIT = 16384
        val OPERATION_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    }
}
