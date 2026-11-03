package tserver.runtime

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
import tserver.api.policy.ControllerDecision
import tserver.api.policy.GateDecision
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
) {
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
    fun recoverClose(operationId: Long, request: SessionEndRequest): OperationResult = lifecycle.recoverClose(operationId, request)

    fun lifecycleRemainingDelaySeconds(): Int? = lifecycle.remainingDelaySeconds()

    /** 由宿主会话循环调用；不会自行推断胜负或触发结束策略。 */
    fun pollLifecycle(): SessionEndOperation? = lifecycle.poll()

    fun requestEnd(request: SessionEndRequest): OperationResult = lifecycle.request(request)

    fun report(): EngineReport = ports.lifecycle.report()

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

    /** Total room gate. Applicant-specific facts exist only in ConnectionAdmissionRuntime. */
    fun admissionPolicyAllows(): Boolean {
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
                p.id == snapshot.controller, p.remoteHuman, p.ai, p.spectator, p.participantId?.value)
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
            current.lobbySettings == sample.snapshot.lobbySettings && current.teamsLocked == sample.snapshot.teamsLocked
    } catch (_: Exception) { false }

    private fun evaluateStartGate(): OperationResult {
        val runtime = policyRuntime ?: return OperationResult.Accepted
        if (runtime.selection().startGates.isEmpty()) return OperationResult.Accepted
        val sample = sampleGateFacts() ?: return startRejected(OperationFailureCode.FACTS_UNAVAILABLE)
        if (sample.report.phase != EnginePhase.LOBBY) return startRejected(OperationFailureCode.WRONG_PHASE,
            mapOf("phase" to sample.report.phase.name))
        val evaluation = runtime.evaluateStart(sample.view.scope, tserver.room.GamePhase.LOBBY, sample.view)
        val denied = evaluation.decision as? GateDecision.Deny
        if (denied != null) return startRejected(OperationFailureCode.POLICY_DENIED, mapOf("reason" to denied.reason.name))
        return if (runtime.isCurrent(evaluation) && gateFactsCurrent(sample)) OperationResult.Accepted
            else startRejected(OperationFailureCode.STALE_FACTS)
    }

    private fun startRejected(code: OperationFailureCode, context: Map<String, String> = emptyMap()): OperationResult.Rejected =
        OperationResult.Rejected(RejectReason.INVALID_STATE, OperationRejectionDetail(code, "session", context + (tserver.game.EXECUTION_NOT_STARTED to "true")))

    internal val automationCoordinator = tserver.runtime.room.RoomAutomationCoordinator(this)

    fun snapshot(): MatchSnapshot = ports.observation.snapshot()

    /**
     * 插件单位读取入口。只在当前对局内同步采样；查询上限由引擎明确拒绝，
     * 本方法不截断结果，也不把捕获的旧快照当作当前状态。
     */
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

    private fun gameplayContext(report: EngineReport): GameplayContext =
        GameplayContext(report.sessionId, report.generation, report.epoch)

    fun lobbyCatalog(): LobbyCatalog? = ports.observation.lobbyCatalog()

    fun messageSnapshot(): tserver.game.MessageRoomSnapshot? = ports.room.messageSnapshot()

    fun supportsConnectionRedirect(): Boolean = ports.room.supportsConnectionRedirect()

    /** 调用者已通过宿主转移策略；实际连接复查及协议发送由适配器执行。 */
    fun redirectConnection(request: tserver.game.ConnectionRedirectRequest): tserver.room.RedirectSubmission =
        ports.room.redirectConnection(request)

    fun sendMessage(target: tserver.game.MessageConnectionRef, frame: tserver.game.ChatFrame): tserver.game.ChatSendResult =
        ports.room.sendMessage(target, frame)

    fun drainTextCommands(): List<tserver.game.PlayerTextCommand> = ports.room.drainTextCommands()

    fun completeTextCommand(input: tserver.game.PlayerTextCommand, result: tserver.game.RoomRequestResult) =
        ports.room.completeTextCommand(input, result)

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

    fun drainConnectionEvents(): List<tserver.game.ConnectionEvent> = ports.room.drainConnectionEvents()

    fun sendPrivateChat(player: PlayerId, generation: MatchGeneration, text: String): OperationResult {
        if (report().generation != generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        return ports.room.sendPrivateChat(player, generation, text)
    }

    fun load(): OperationResult = if (lifecycle.blocksMutations()) {
        OperationResult.Rejected(RejectReason.INVALID_STATE)
    } else ports.lifecycle.load()

    /** 服务端 API 入口，不替代原版默认命令链。来源身份由入口认证层建立。 */
    fun applyLobbyAction(request: LobbyRequest): OperationResult = applyLobbyAction(request, RoomRequestSubmission())

    private fun applyLobbyAction(request: LobbyRequest, submission: RoomRequestSubmission): OperationResult {
        if (automationCoordinator.collecting) return startRejected(OperationFailureCode.POLICY_DENIED,
            mapOf("coordination" to "OBSERVATION_READ_ONLY"))
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (report.phase != EnginePhase.LOBBY) return OperationResult.Rejected(phaseReason(report.phase))
        if (request.generation != report.generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        val snapshot = snapshot()
        if (snapshot.sessionId != report.sessionId || snapshot.generation != request.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        val actor = request.actor
        if (actor is RoomActor.Player) {
            if (snapshot.players.none {
                    it.id == actor.id && it.generation == request.generation && it.connected && it.remoteHuman
                }) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            val changesOwnAssignment = when (val action = request.action) {
                is LobbyAction.MovePlayer -> action.player == actor.id
                is LobbyAction.SetTeam -> action.player == actor.id
                else -> false
            }
            if (snapshot.controller != actor.id && !changesOwnAssignment) {
                return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            }
        }
        if (!validLobbyArguments(request.action)) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        val target = when (val action = request.action) {
            is LobbyAction.RemovePlayer -> action.player
            is LobbyAction.MovePlayer -> action.player
            is LobbyAction.SetTeam -> action.player
            else -> null
        }
        if (target != null && snapshot.players.none {
                it.id == target && it.generation == request.generation && it.connected
            }) {
            return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        }
        val expectedSlot = when (val action = request.action) {
            is LobbyAction.MovePlayer -> action.expectedSlot
            is LobbyAction.SetTeam -> action.expectedSlot
            else -> null
        }
        if (expectedSlot != null && snapshot.players.none { it.id == target && it.slot == expectedSlot }) {
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        // 锁定规则、目录成员资格、槽位容量和官方参数映射在适配器执行时再次检查。
        return submission.invoke { ports.room.applyLobbyAction(request) }
    }

    internal fun validLobbyArguments(action: LobbyAction): Boolean = when (action) {
        is LobbyAction.UpdateSettings -> with(action.patch) {
            val selectedMap = map
            val units = startingUnits
            val credits = startingCredits
            val income = incomeMultiplier
            this != LobbySettingsPatch() &&
                (selectedMap == null || selectedMap.id.value.isNotBlank()) &&
                (units == null || units.value.isNotBlank()) &&
                (credits !is StartingCredits.Preset || credits.index in 0..8) &&
                (income == null || income.isFinite() && income > 0f)
        }
        is LobbyAction.MovePlayer -> (action.expectedSlot?.let { it >= 0 } ?: true) &&
            (action.team?.let(::validLobbyTeam) ?: true) && when (val position = action.position) {
            is LobbyPosition.Slot -> position.index >= 0
            LobbyPosition.Spectator -> true
        }
        is LobbyAction.SetTeam -> (action.expectedSlot?.let { it >= 0 } ?: true) && validLobbyTeam(action.team)
        LobbyAction.AddAi, is LobbyAction.RemovePlayer -> true
    }

    private fun validLobbyTeam(team: LobbyTeam): Boolean = when (team) {
        is LobbyTeam.Fixed -> team.index in 0..99
        LobbyTeam.Auto -> true
    }

    /** Compatibility entry; production separates capture/fact delivery from policy execution. */
    fun processPendingRoomRequests(pollEndLifecycle: Boolean = true): RoomProcessingResult =
        processCapturedRoomRequests(captureRoomInput(pollEndLifecycle, captureText = false))

    internal fun captureRoomInput(pollEndLifecycle: Boolean = true, captureText: Boolean = true): RoomInputBatch {
        ports.room.dispatchRequestNotifications()
        if (pollEndLifecycle) pollLifecycle()
        return RoomInputBatch(ports.room.drainStartRequests().toList(), ports.room.drainLobbyRequests().toList(),
            ports.room.drainKickRequests().toList(), if (captureText) ports.room.drainTextCommands().toList() else emptyList())
    }

    internal fun processCapturedRoomRequests(input: RoomInputBatch): RoomProcessingResult {
        val update = if (phase() == EnginePhase.LOBBY) refreshRoomController() else null
        val outcomes = processQueuedBatch(input.starts,
            { request, result -> ports.room.completeStartRequest(request, result) },
            { request, submission -> requestStartMatch(request.actor, request.generation, submission) }, ::RoomRequestOutcome)
        val lobbyOutcomes = processQueuedBatch(input.lobby,
            { request, result -> ports.room.completeLobbyRequest(request, result) },
            { request, submission -> applyLobbyAction(request, submission) }, ::LobbyRequestOutcome)
        val kicks = processQueuedBatch(input.kicks,
            { request, result -> ports.room.completeKickRequest(request, result) },
            { request, submission -> kickPlayer(request, submission) }, ::PlayerKickOutcome)
        return RoomProcessingResult(update, outcomes, lobbyOutcomes, kicks)
    }

    /** 控制台与已认证房间管理员共用；不把昵称、槽位作为执行时目标。 */
    fun kickPlayer(request: PlayerKickRequest): OperationResult = kickPlayer(request, RoomRequestSubmission())

    private fun kickPlayer(request: PlayerKickRequest, submission: RoomRequestSubmission): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (report.phase != EnginePhase.LOBBY && report.phase != EnginePhase.IN_MATCH) {
            return OperationResult.Rejected(phaseReason(report.phase))
        }
        if (request.sessionId != report.sessionId || request.generation != report.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        val roster = snapshot()
        if (roster.sessionId != request.sessionId || roster.generation != request.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        val actor = request.actor
        if (actor is RoomActor.Player) {
            val actorId = actor.id
            if (roster.controller != actorId || roster.players.none {
                    it.id == actorId && it.connected && it.remoteHuman && it.ai != true &&
                        it.generation == request.generation
                } || actorId == request.target) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        if (!validKickReason(request.reason)) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        if (roster.players.none {
                it.id == request.target && it.connected && it.remoteHuman && it.ai != true &&
                    it.generation == request.generation
            }) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        return submission.invoke { ports.room.kickPlayer(request) }
    }

    /** 由会话编排器在战役室名册变化后串行调用；策略存在时由 CONTROLLER 统一评估。 */
    fun refreshRoomController(): OperationResult {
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
            if (gate is OperationResult.Rejected) gate else submission.invoke {
                ports.room.startMatchAsController(ControllerStartRequest(actor, generation))
            }
        }
    }


    fun openLobby(): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (report().phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.lifecycle.openLobby()
    }

    // 从战役室开始对局
    fun startMatch(): OperationResult = startMatch { true }

    /** Revalidate the initiating plugin after StartGate callbacks, immediately before engine submission. */
    internal fun startMatch(authorized: () -> Boolean): OperationResult {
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
            if (gate is OperationResult.Rejected) gate
            else if (!authorized()) startRejected(OperationFailureCode.STALE_FACTS)
            else ports.lifecycle.startMatch()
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
        if (report().phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.room.sendChat(text)
    }

    fun disconnect(player: PlayerId): OperationResult {
        val report = report()
        if (report.phase == EnginePhase.DESTROYED) {
            return OperationResult.Rejected(RejectReason.DESTROYED)
        }
        return ports.room.disconnect(player, report.generation)
    }

    fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (report.phase != EnginePhase.LOBBY) {
            return rejectedForPhase()
        }
        if (assignment.generation != report.generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        return ports.room.assignLobbyTeam(assignment)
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
