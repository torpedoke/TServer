package tserver.runtime

import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.LobbyAssignment
import tserver.game.LockstepCommand
import tserver.game.MatchSnapshot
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
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.ControllerDecision
import tserver.api.policy.GateDecision
import tserver.api.room.ConnectionView
import tserver.runtime.policy.RoomPolicyRuntime

data class RoomRequestOutcome(val request: ControllerStartRequest, val result: OperationResult)

data class LobbyRequestOutcome(val request: LobbyRequest, val result: OperationResult)

data class PlayerKickOutcome(val request: PlayerKickRequest, val result: OperationResult)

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
    }

    fun installPublishedRoomView(provider: () -> tserver.api.room.RoomViewSnapshot?) {
        publishedRoomView = provider
        policyRuntime?.installPublishedRoomView(provider)
    }

    fun phase(): EnginePhase = report().phase

    fun admissionPolicyAllows(): Boolean {
        if (policyRuntime == null || policyRuntime.selection().admissionGates.isEmpty()) return true
        val runtime = requireNotNull(policyRuntime)
        val report = report()
        val room = ports.room.messageSnapshot() ?: return false
        if (room.sessionId != report.sessionId || room.generation != report.generation) return false
        val scope = MessageScope(report.sessionId.value, room.instanceId, report.generation.value, RoomPhase.LOBBY)
        val snapshot = snapshot()
        val view = publishedRoomView?.invoke()
            ?: return runtime.selection().admissionGates.isEmpty()
        val requested = snapshot.players.map { p ->
            ConnectionView(p.id.value, null, p.name, p.slot, (p.team as? LobbyTeam.Fixed)?.index,
                p.id == snapshot.controller, p.remoteHuman, p.ai, p.spectator, p.participantId?.value)
        }
        return runtime.evaluateAdmission(scope, view, requested).decision == GateDecision.Allow
    }

    private fun evaluateStartGate(): OperationResult {
        val runtime = policyRuntime ?: return OperationResult.Accepted
        val room = ports.room.messageSnapshot() ?: return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val report = report()
        if (room.sessionId != report.sessionId || room.generation != report.generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        val view = publishedRoomView?.invoke() ?: return if (runtime.selection().startGates.isEmpty()) OperationResult.Accepted
            else OperationResult.Rejected(RejectReason.INVALID_STATE)
        val scope = MessageScope(report.sessionId.value, room.instanceId, report.generation.value, RoomPhase.LOBBY)
        return when (runtime.evaluateStart(scope, tserver.room.GamePhase.LOBBY, view).decision) {
            GateDecision.Allow -> OperationResult.Accepted
            is GateDecision.Deny -> OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
    }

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

    fun drainConnectionEvents(): List<tserver.game.ConnectionEvent> = ports.room.drainConnectionEvents()

    fun sendPrivateChat(player: PlayerId, generation: MatchGeneration, text: String): OperationResult {
        if (report().generation != generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        return ports.room.sendPrivateChat(player, generation, text)
    }

    fun load(): OperationResult = if (lifecycle.blocksMutations()) {
        OperationResult.Rejected(RejectReason.INVALID_STATE)
    } else ports.lifecycle.load()

    /** 服务端 API 入口，不替代原版默认命令链。来源身份由入口认证层建立。 */
    fun applyLobbyAction(request: LobbyRequest): OperationResult {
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
        return ports.room.applyLobbyAction(request)
    }

    private fun validLobbyArguments(action: LobbyAction): Boolean = when (action) {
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

    /** 由唯一会话循环驱动；网络回调只入队，不能同步调用本方法。 */
    fun processPendingRoomRequests(pollEndLifecycle: Boolean = true): RoomProcessingResult {
        if (pollEndLifecycle) pollLifecycle()
        val update = if (phase() == EnginePhase.LOBBY) refreshRoomController() else null
        val outcomes = ports.room.drainStartRequests().map { request ->
            RoomRequestOutcome(request, requestStartMatch(request.actor, request.generation))
        }
        val lobbyOutcomes = ports.room.drainLobbyRequests().map { request ->
            LobbyRequestOutcome(request, applyLobbyAction(request))
        }
        val kicks = ports.room.drainKickRequests().map { request -> PlayerKickOutcome(request, kickPlayer(request)) }
        return RoomProcessingResult(update, outcomes, lobbyOutcomes, kicks)
    }

    /** 控制台与已认证房间管理员共用；不把昵称、槽位作为执行时目标。 */
    fun kickPlayer(request: PlayerKickRequest): OperationResult {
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
        return ports.room.kickPlayer(request)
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
            val connections = snapshot.players.map { p -> ConnectionView(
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
    fun requestStartMatch(actor: PlayerId, generation: MatchGeneration): OperationResult {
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
            if (gate is OperationResult.Rejected) gate else ports.room.startMatchAsController(ControllerStartRequest(actor, generation))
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
    fun startMatch(): OperationResult {
        if (lifecycle.blocksMutations()) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        // 启动检查, 现在是否在战役室, 允许开局吗?
        if (report().phase != EnginePhase.LOBBY) {
            // 不在战役室就拒绝
            return rejectedForPhase()
        }
        // 在战役室那就启动
        return startGuard {
            val gate = evaluateStartGate()
            if (gate is OperationResult.Rejected) gate else ports.lifecycle.startMatch()
        }
    }

    // 返回大厅
    fun returnToLobby(delaySeconds: Int = 0): OperationResult {
        val report = report()
        return requestEnd(SessionEndRequest(report.sessionId, report.generation,
            SessionEndTarget.RETURN_TO_LOBBY, SessionEndReason.ADMINISTRATIVE, delaySeconds))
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
        const val MAX_UNIT_QUERY_LIMIT = 16384
        val OPERATION_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
    }
}
