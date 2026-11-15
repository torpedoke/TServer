package tserver.runtime.room

import tserver.runtime.toPublicStartAttempt

import tserver.api.*
import tserver.game.EnginePhase
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.RejectReason
import tserver.runtime.GameSession
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.Collections
import java.util.logging.Level
import java.util.logging.Logger

/** 一份插件租约一个实例；只在会话线程借出观察和开局能力。 */
internal class PluginRoomAutomationAdapter(
    private val owner: String,
    private val session: GameSession,
    private val active: () -> Boolean,
    private val coordinator: RoomAutomationCoordinator,
) : PluginRoomAutomation, AutoCloseable {
    constructor(owner: String, session: GameSession, active: () -> Boolean) :
        this(owner, session, active, session.automationCoordinator)
    constructor(session: GameSession, active: () -> Boolean) :
        this("test-plugin", session, active)

    private val lease = coordinator.lease(owner, active)
    private var callbackRaw: MatchSnapshot? = null
    private val ownerThread = Thread.currentThread()
    private var listener: RoomAutomationListener? = null
    private var subscriptionRevision = 0L
    private var changesOnly = false
    private var observationRequested = false
    private var sampleUnavailable = false
    private var capturedAwaitingObservation = false
    private var observing = false
    private var lastChanges: ChangeFacts? = null
    private var lastResultRevision = -1L
    private var lastObservationBoundary = -1L
    private var current: AutomationSnapshot? = null
    private var callbackOverlay: ExpectedLobbyState? = null
    private var submitted: MessageScope? = null
    private var closed = false
    // 仅保存已经在当前对局确认过的实例标识；不缓存名册或消息收件人。
    private var confirmedMatchScope: MessageScope? = null
    private var messageFailureReported = false
    private val logger = Logger.getLogger(javaClass.name)
    private val lobby = LobbyAutomation()
    private val callbackTiming = tserver.runtime.CallbackTiming(logger)

    override fun subscribe(listener: RoomAutomationListener): Registration = subscribe(listener, changesOnly = false)

    override fun subscribeChanges(listener: RoomAutomationListener): Registration = subscribe(listener, changesOnly = true)

    private fun subscribe(listener: RoomAutomationListener, changesOnly: Boolean): Registration {
        check(Thread.currentThread() === ownerThread && !closed && lease.live()) { "房间自动化租约无效" }
        check(this.listener == null) { "每个插件最多一个房间观察者" }
        clearObservationState()
        this.listener = listener
        this.changesOnly = changesOnly
        val revision = ++subscriptionRevision
        var registrationClosed = false
        return Registration {
            check(Thread.currentThread() === ownerThread) { "必须在宿主线程撤销观察" }
            if (!registrationClosed && subscriptionRevision == revision) {
                this.listener = null
                subscriptionRevision++
                clearObservationState()
            }
            registrationClosed = true
        }
    }

    override fun requestObservation(): Boolean {
        if (Thread.currentThread() !== ownerThread || closed || listener == null || !lease.live()) return false
        observationRequested = true
        return true
    }

    override fun drainExecutions(): AutomationExecutionBatch = lease.drain()

    internal fun captureObserver(): Long? {
        if (closed || listener == null || !lease.live()) return null
        // A captured input cut may fail before observe (for example session.snapshot throws).
        // Preserve revision-based capture, but wake on recovery even if the facts are identical.
        if (capturedAwaitingObservation) sampleUnavailable = true
        capturedAwaitingObservation = true
        return subscriptionRevision
    }

    internal fun observeCaptured(snapshot: MatchSnapshot, confirmedScope: MessageScope?, revision: Long) {
        if (subscriptionRevision == revision) observe(snapshot, confirmedScope)
    }

    fun observe(snapshot: MatchSnapshot, confirmedScope: MessageScope? = null) {
        check(Thread.currentThread() === ownerThread)
        if (closed || !lease.live() || observing) return
        val callback = listener ?: return
        val revision = subscriptionRevision
        val ownBoundary = coordinator.idle
        if (!ownBoundary && !coordinator.collecting) return
        if (ownBoundary) coordinator.begin(snapshot)
        observing = true
        capturedAwaitingObservation = false
        try {
            observeInBoundary(snapshot, confirmedScope, callback, revision)
        } finally {
            current = null
            callbackRaw = null
            callbackOverlay = null
            try {
                // Even a sleeping changes observer must let admitted continuations make progress.
                if (ownBoundary) try {
                    coordinator.executeLobby()
                    coordinator.executeLifecycle()
                } finally { if (!coordinator.idle) coordinator.abort() }
            } finally { observing = false }
        }
    }

    private fun observeInBoundary(snapshot: MatchSnapshot, confirmedScope: MessageScope?,
                                  callback: RoomAutomationListener, revision: Long) {
        val fact = try {
            sample(snapshot, confirmedScope)
        } catch (error: Exception) {
            // 生命周期报告不可读时不借出操作能力，也不影响其他插件的房间回调。
            logger.log(Level.WARNING, "房间自动化采样失败", error)
            null
        }
        if (subscriptionRevision != revision || closed || !lease.live()) return
        if (fact == null) {
            sampleUnavailable = true
            return
        }
        val changes = if (changesOnly) ChangeFacts(fact.scope, fact.syncPending, coordinator.observationFacts()) else null
        val resultRevision = lease.resultRevision
        if (changesOnly && (lastObservationBoundary == coordinator.observationBoundary ||
                !observationRequested && !sampleUnavailable && lastChanges == changes && lastResultRevision == resultRevision)) return

        // Consume only work known before entering user code. Requests/results produced in observe
        // (or the later execution phase) remain dirty for the next legal observation boundary.
        lastChanges = changes
        lastResultRevision = resultRevision
        lastObservationBoundary = coordinator.observationBoundary
        observationRequested = false
        sampleUnavailable = false
        if (submitted != fact.scope || lease.lastStart?.let {
                it.scope == fact.scope && it.state == AutomationExecutionState.REJECTED
            } == true) submitted = null
        current = fact
        callbackRaw = snapshot
        callbackOverlay = ExpectedLobbyState(fact, fixedTeams(snapshot))
        try {
            callbackTiming.measure("plugin $owner automation observe") { callback.observe(fact) }
        } catch (error: Throwable) {
            coordinator.discard(lease)
            rethrowFatalPluginError(error)
            logger.log(Level.WARNING, "房间自动化观察失败", error)
        }
    }

    private data class ChangeFacts(
        val scope: MessageScope,
        val syncPending: Int,
        val room: RoomAutomationCoordinator.ObservationFacts,
    )

    private fun clearObservationState() {
        lastChanges = null
        lastResultRevision = -1L
        lastObservationBoundary = -1L
        observationRequested = false
        sampleUnavailable = false
        capturedAwaitingObservation = false
        current = null
        callbackRaw = null
        callbackOverlay = null
        confirmedMatchScope = null
        messageFailureReported = false
    }

    override fun requestStart(snapshot: AutomationSnapshot): RoomStartResult {
        if (Thread.currentThread() !== ownerThread || closed || !active() || current !== snapshot) {
            return RoomStartResult.STALE
        }
        if (snapshot.scope.phase != RoomPhase.LOBBY) return RoomStartResult.WRONG_PHASE
        if (snapshot.syncPending > 0) return RoomStartResult.UNAVAILABLE
        if (submitted == snapshot.scope) return RoomStartResult.STALE
        // 观察期间其他插件/官方请求可能修改名册；执行前重新采样，不能用旧人数开局。
        val fresh = sample(session.snapshot()) ?: return RoomStartResult.STALE
        if (fresh != snapshot || !coordinator.originalFactsCurrent()) return RoomStartResult.STALE
        val result = coordinator.submitStart(lease, snapshot.scope, executionGuard(snapshot))
        if (result == RoomStartResult.ACCEPTED) submitted = snapshot.scope
        return result
    }

    override fun requestGamePause(snapshot: AutomationSnapshot, paused: Boolean): RoomStartResult {
        if (Thread.currentThread() !== ownerThread || closed || !active() || current !== snapshot) return RoomStartResult.STALE
        if (snapshot.scope.phase != RoomPhase.IN_MATCH) return RoomStartResult.WRONG_PHASE
        if (!coordinator.originalFactsCurrent()) return RoomStartResult.STALE
        return coordinator.submitGamePause(lease, snapshot.scope, paused, executionGuard(snapshot))
    }

    override fun requestReturnToLobby(snapshot: AutomationSnapshot, delaySeconds: Int): RoomReturnResult {
        if (Thread.currentThread() !== ownerThread || closed || !active() || current !== snapshot) return RoomReturnResult.STALE
        if (snapshot.scope.phase != RoomPhase.IN_MATCH) return RoomReturnResult.WRONG_PHASE
        if (!coordinator.originalFactsCurrent()) return RoomReturnResult.STALE
        return coordinator.submitReturn(lease, snapshot.scope, delaySeconds, executionGuard(snapshot))
    }

    private fun executionGuard(snapshot: AutomationSnapshot): () -> Boolean {
        val capturedRevision = subscriptionRevision
        return { capturedRevision == subscriptionRevision && executionCurrent(snapshot) }
    }

    /** A retained plan does not borrow the next callback. Same subscription/lease, fresh coordinator-owned scope/facts. */
    private fun continuationGuard(): () -> Boolean {
        val capturedRevision = subscriptionRevision
        return { capturedRevision == subscriptionRevision && !closed && lease.live() && listener != null }
    }

    private fun executionCurrent(snapshot: AutomationSnapshot): Boolean {
        if (closed || !active() || listener == null) return false
        val report = session.report()
        if (report.sessionId.value != snapshot.scope.sessionId || report.generation.value != snapshot.scope.generation ||
            (if (report.phase == EnginePhase.LOBBY) RoomPhase.LOBBY else if (report.phase == EnginePhase.IN_MATCH) RoomPhase.IN_MATCH else null) != snapshot.scope.phase) return false
        val fresh = sample(session.snapshot()) ?: return false
        // Controller/teams may legitimately change after observation; the coordinator owns
        // their execution checks. Recheck sync independently at the execution boundary.
        return fresh.scope == snapshot.scope &&
            (snapshot.scope.phase != RoomPhase.LOBBY || fresh.syncPending == snapshot.syncPending)
    }

    override val lobbyAutomation: PluginLobbyAutomation get() = lobby

    private inner class LobbyAutomation : PluginLobbyAutomation {
        override fun snapshot(snapshot: AutomationSnapshot): LobbyStateResult {
            callbackFailure(snapshot)?.let { return LobbyStateResult.Rejected(it) }
            return coordinator.snapshot(lease, snapshot.scope)
        }

        override fun submit(snapshot: AutomationSnapshot, operationKey: String, plan: LobbyPlan): LobbyPlanSubmission {
            callbackFailure(snapshot)?.let { return LobbyPlanSubmission.Rejected(it) }
            return coordinator.submitPlan(lease, snapshot.scope, operationKey, plan, continuationGuard())
        }

        override fun operation(id: LobbyOperationId): LobbyPlanLookup {
            if (Thread.currentThread() !== ownerThread) return LobbyPlanLookup.Rejected(LobbyPlanCode.STALE)
            if (closed || !lease.live()) return LobbyPlanLookup.Rejected(LobbyPlanCode.OWNER_CLOSED)
            return coordinator.operation(lease, id)
        }

        override fun cancel(id: LobbyOperationId): LobbyCancelResult {
            if (Thread.currentThread() !== ownerThread) return LobbyCancelResult.Rejected(LobbyPlanCode.STALE)
            if (closed || !lease.live()) return LobbyCancelResult.Rejected(LobbyPlanCode.OWNER_CLOSED)
            return coordinator.cancel(lease, id)
        }

        private fun callbackFailure(snapshot: AutomationSnapshot): LobbyPlanCode? = when {
            Thread.currentThread() !== ownerThread || closed || !lease.live() || current !== snapshot -> LobbyPlanCode.STALE
            snapshot.scope.phase != RoomPhase.LOBBY -> LobbyPlanCode.WRONG_PHASE
            else -> null
        }

        override fun players(snapshot: AutomationSnapshot): LobbyPlayersResult {
            val context = validate(snapshot, null, null)
            if (context is LobbyValidation.Rejected) return LobbyPlayersResult.Rejected(context.result)
            context as LobbyValidation.Ready
            val teamsLocked = context.raw.teamsLocked
            return LobbyPlayersResult.Available(context.raw.players
                .filter { it.generation == context.raw.generation }
                .map { player ->
                    LobbyPlayerState(
                        player.id.value,
                        player.slot,
                        context.teams[player.slot],
                        player.connected,
                        player.ai,
                        player.spectator,
                    )
                }
                .sortedBy { it.playerId }, teamsLocked)
        }

        override fun setTeam(snapshot: AutomationSnapshot, playerId: String, team: Int,
                             expectedSlot: Int?): LobbyAutomationResult =
            execute(snapshot, playerId, expectedSlot) { id ->
                tserver.game.LobbyAction.SetTeam(PlayerId(id), tserver.game.LobbyTeam.Fixed(team), expectedSlot)
            }

        override fun movePlayer(snapshot: AutomationSnapshot, playerId: String, slot: Int?,
                                team: Int?, expectedSlot: Int?): LobbyAutomationResult {
            return execute(snapshot, playerId, expectedSlot) { id ->
                tserver.game.LobbyAction.MovePlayer(
                    PlayerId(id),
                    slot?.let { tserver.game.LobbyPosition.Slot(it) } ?: tserver.game.LobbyPosition.Spectator,
                    team?.let { tserver.game.LobbyTeam.Fixed(it) },
                    expectedSlot,
                )
            }
        }

        override fun setMap(snapshot: AutomationSnapshot, map: LobbyMapSelection): LobbyAutomationResult {
            val context = validate(snapshot, null, null)
            if (context is LobbyValidation.Rejected) return context.result
            if (map.id.isBlank() || map.id.length > 1024 || map.id.any(Char::isISOControl))
                return LobbyAutomationResult.INVALID_ARGUMENT
            val patch = tserver.game.LobbySettingsPatch(map = tserver.game.LobbyMapSelection(
                tserver.game.LobbyMapType.valueOf(map.type.name), tserver.game.LobbyMapId(map.id)))
            return coordinator.submitLobby(lease, snapshot.scope,
                tserver.game.LobbyAction.UpdateSettings(patch), executionGuard(snapshot))
        }

        override fun updateSettings(
            snapshot: AutomationSnapshot,
            aiDifficulty: LobbyAiDifficulty?,
            startingUnits: String?,
            fog: LobbyFogMode?,
            startingCredits: LobbyStartingCredits?,
            incomeMultiplier: Float?,
            noNukes: Boolean?,
            sharedControl: Boolean?,
            teamsLocked: Boolean?,
        ): LobbyAutomationResult {
            if (aiDifficulty == null && startingUnits == null && fog == null &&
                startingCredits == null && incomeMultiplier == null && noNukes == null &&
                sharedControl == null && teamsLocked == null
            ) return LobbyAutomationResult.INVALID_ARGUMENT
            val context = validate(snapshot, null, null)
            if (context is LobbyValidation.Rejected) return context.result
            context as LobbyValidation.Ready
            val patch = tserver.game.LobbySettingsPatch(
                aiDifficulty = aiDifficulty?.let {
                    tserver.game.AiDifficulty.valueOf(it.name)
                },
                startingUnits = startingUnits?.let { tserver.game.StartingUnitsId(it) },
                fog = fog?.let { tserver.game.FogMode.valueOf(it.name) },
                startingCredits = startingCredits?.let {
                    when (it) {
                        LobbyStartingCredits.Default -> tserver.game.StartingCredits.Default
                        is LobbyStartingCredits.Preset -> tserver.game.StartingCredits.Preset(it.index)
                    }
                },
                incomeMultiplier = incomeMultiplier,
                noNukes = noNukes,
                sharedControl = sharedControl,
                teamsLocked = teamsLocked,
            )
            if (patch == tserver.game.LobbySettingsPatch()) {
                // 编译期仍消费 teamsLocked 契约；若上游暂未保存该字段，不能让空 patch 伪装成功。
                return LobbyAutomationResult.UNAVAILABLE
            }
            val request = tserver.game.LobbyRequest(
                tserver.game.RoomActor.Server,
                tserver.game.MatchGeneration(context.scope.generation),
                tserver.game.LobbyAction.UpdateSettings(patch),
            )
            return coordinator.submitLobby(lease, snapshot.scope, request.action, executionGuard(snapshot))
        }

        private fun execute(
            snapshot: AutomationSnapshot,
            playerId: String,
            expectedSlot: Int?,
            action: (String) -> tserver.game.LobbyAction,
        ): LobbyAutomationResult {
            val context = validate(snapshot, playerId, expectedSlot)
            if (context is LobbyValidation.Rejected) return context.result
            context as LobbyValidation.Ready
            val request = tserver.game.LobbyRequest(
                tserver.game.RoomActor.Server,
                tserver.game.MatchGeneration(context.scope.generation),
                action(playerId),
            )
            return coordinator.submitLobby(lease, snapshot.scope, request.action, executionGuard(snapshot))
        }

        private fun validate(snapshot: AutomationSnapshot, playerId: String?, expectedSlot: Int?): LobbyValidation {
            if (Thread.currentThread() !== ownerThread || closed || !active() || current !== snapshot) {
                return LobbyValidation.Rejected(LobbyAutomationResult.STALE)
            }
            if (snapshot.scope.phase != RoomPhase.LOBBY) {
                return LobbyValidation.Rejected(LobbyAutomationResult.WRONG_PHASE)
            }
            if (!coordinator.originalFactsCurrent()) return LobbyValidation.Rejected(LobbyAutomationResult.STALE)
            val raw = callbackRaw ?: return LobbyValidation.Rejected(LobbyAutomationResult.STALE)
            val fresh = sample(raw) ?: return LobbyValidation.Rejected(LobbyAutomationResult.STALE)
            val expected = callbackOverlay ?: return LobbyValidation.Rejected(LobbyAutomationResult.STALE)
            val teams = fixedTeams(raw)
            if (fresh != expected.snapshot || teams != expected.teams) {
                return LobbyValidation.Rejected(LobbyAutomationResult.STALE)
            }
            if (playerId != null) {
                val player = fresh.players.singleOrNull { it.id == playerId }
                    ?: return LobbyValidation.Rejected(LobbyAutomationResult.INVALID_ARGUMENT)
                if (!player.connected) return LobbyValidation.Rejected(LobbyAutomationResult.CONFLICT)
                if (expectedSlot != null && player.slot != expectedSlot) {
                    return LobbyValidation.Rejected(LobbyAutomationResult.CONFLICT)
                }
            }
            return LobbyValidation.Ready(fresh.scope, raw, teams)
        }

    }

    private sealed interface LobbyValidation {
        data class Ready(
            val scope: MessageScope,
            val raw: MatchSnapshot,
            val teams: Map<Int, Int>,
        ) : LobbyValidation
        data class Rejected(val result: LobbyAutomationResult) : LobbyValidation
    }

    private data class ExpectedLobbyState(
        val snapshot: AutomationSnapshot,
        val teams: Map<Int, Int>,
    )

    private fun fixedTeams(snapshot: MatchSnapshot): Map<Int, Int> = snapshot.players
        .filter { it.generation == snapshot.generation }
        .mapNotNull { player ->
            (player.team as? tserver.game.LobbyTeam.Fixed)?.let { player.slot to it.index }
        }
        .toMap()

    private fun sample(snapshot: MatchSnapshot, observedScope: MessageScope? = null): AutomationSnapshot? {
        val report = session.report()
        if (snapshot.sessionId != report.sessionId || snapshot.generation != report.generation) {
            confirmedMatchScope = null
            return null
        }
        val phase = when (report.phase) {
            EnginePhase.LOBBY -> RoomPhase.LOBBY
            EnginePhase.IN_MATCH -> RoomPhase.IN_MATCH
            else -> { confirmedMatchScope = null; return null }
        }
        confirmedMatchScope = confirmedMatchScope?.takeIf {
            phase == RoomPhase.IN_MATCH && it.sessionId == report.sessionId.value &&
                it.generation == report.generation.value && it.phase == phase
        }
        // MatchStarted 可能已在本轮通知中发出，而第二次消息读取恰好失败。
        // 复用宿主通知阶段的已验证作用域，仍须与当前生命周期和本轮名册一致。
        observedScope?.takeIf {
            phase == RoomPhase.IN_MATCH && it.sessionId == report.sessionId.value &&
                it.generation == report.generation.value && it.phase == phase
        }?.let { confirmedMatchScope = it }
        val room = try {
            session.messageSnapshot()
        } catch (error: Exception) {
            if (!messageFailureReported) logger.log(Level.WARNING,
                "消息快照不可读；已确认对局仍推进自动化，不借出消息目标或大厅开局能力", error)
            messageFailureReported = true
            null
        }
        if (room != null && (room.sessionId != report.sessionId || room.generation != report.generation ||
                room.phase != report.phase)) {
            // 已知冲突不是短暂不可用，不能把旧标识当作当前作用域。
            confirmedMatchScope = null
            return null
        }
        val scope = if (room != null) {
            messageFailureReported = false
            MessageScope(report.sessionId.value, room.instanceId, report.generation.value, phase).also {
                confirmedMatchScope = it.takeIf { phase == RoomPhase.IN_MATCH }
            }
        } else {
            // 只给已经确认的同一局兜底；从未确认、新代次和大厅仍 fail closed。
            confirmedMatchScope ?: return null
        }
        val players = snapshot.players.filter { it.generation == report.generation }.map {
            AutomationPlayer(it.id.value, it.slot, it.connected, it.remoteHuman, it.ai, it.spectator)
        }.sortedBy { it.id }
        return AutomationSnapshot(scope, Collections.unmodifiableList(players),
            controller = snapshot.controller?.value, syncPending = session.syncPending(),
            startAttempt = snapshot.startAttempt?.toPublicStartAttempt())
    }

    override fun close() {
        check(Thread.currentThread() === ownerThread)
        lease.revoke()
        closed = true
        listener = null
        subscriptionRevision++
        clearObservationState()
    }
}
