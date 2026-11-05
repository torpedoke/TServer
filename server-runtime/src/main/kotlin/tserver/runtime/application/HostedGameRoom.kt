package tserver.runtime.application

import tserver.game.EnginePhase
import tserver.game.ChatColor
import tserver.game.LobbyTeam
import tserver.game.MessageAppearance
import tserver.game.MatchGeneration
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.game.OperationResult.Rejected
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.RoomActor
import tserver.game.UnitGameplayFailure
import tserver.game.UnitQuery
import tserver.game.UnitQueryResult

import tserver.api.application.RoomContext
import tserver.api.application.RoomSnapshot
import tserver.api.application.RoomUnit
import tserver.api.application.RoomUnitSnapshot
import tserver.runtime.GameSession
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.MessageLane
import tserver.runtime.message.MessageSender
import tserver.runtime.message.MessageSubmission
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.plugin.PluginCatalog
import java.time.Clock
import java.time.Duration
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.room.RoomRef

/** 每个房间都重新组装所有会话服务，旧插件、消息目标和命令队列不迁入新房。 */
class HostedGameRoom(
    val session: GameSession,
    private val serverDir: java.nio.file.Path?,
    private val applicationCatalog: PluginCatalog?,
    private val debugPolicy: tserver.runtime.command.DebugCommandPolicy = tserver.runtime.command.DebugCommandPolicy(),
    private val disabledPlugins: Set<String> = emptySet(),
    private val setReturnAnnouncementsManaged: (Boolean) -> Unit = {},
    private val onOpened: () -> Unit = {},
    private val configureCommands: (tserver.runtime.command.SessionCommands) -> Unit = {},
    private val requiredPlugins: Set<String> = emptySet(),
    private val nativeServices: tserver.runtime.io.PluginNativeServices? = null,
    unitSampleInterval: Duration = Duration.ofSeconds(5),
    private val unitSampleClock: Clock = Clock.systemUTC(),
    unitSampleNanoTime: () -> Long = System::nanoTime,
    private val autoReturnPolicy: RoomAutoReturnPolicy = RoomAutoReturnPolicy(),
    autoReturnNanoTime: () -> Long = System::nanoTime,
    private val roomRef: RoomRef? = null,
    private val policyRuntime: RoomPolicyRuntime? = null,
    private val connectionAdmission: tserver.runtime.room.ConnectionAdmissionRuntime? = null,
) : ApplicationHostedRoom {
    private var pluginsManagedExternally = false
    private var openedPublished = false
    private val cleanup = mutableListOf<AutoCloseable>()

    /** The enclosing composition owns plugin loading; this object only lends session services. */
    internal fun managePluginsExternally() {
        check(!::commands.isInitialized) { "Plugin ownership must be chosen before opening the session" }
        pluginsManagedExternally = true
    }

    internal val pluginSessionServices: tserver.runtime.plugin.RoomPluginSessionServices?
        get() = if (::commands.isInitialized && ::notifications.isInitialized)
            tserver.runtime.plugin.RoomPluginSessionServices(commands, notifications, notifications::setLegacyReturnClaimed,
                notifications::installPresentationRuntime) else null

    /** Publish readiness only after the outer plugin admission barrier succeeds. */
    internal fun publishOpened() {
        if (openedPublished) return
        openedPublished = true
        onOpened()
        println("[房间] 新房已开放；会话=${session.report().sessionId.value}")
        println("胜负观察：结果依据由会话策略决定；结束模式=${autoReturnPolicy.endMode}。")
    }
    private lateinit var messages: SessionMessages
    private lateinit var replies: MessageSender
    lateinit var commands: tserver.runtime.command.SessionCommands
        private set
    private lateinit var notifications: tserver.runtime.notification.SessionNotifications
    private var lastController: PlayerId? = null
    private var lastPhase = session.phase()
    private var lastControllerFailure: OperationResult? = null
    private val roster = RoomRosterWatch()
    private val outcomes = MatchOutcomeWatch()
    private val units = RoomUnitWatch(unitSampleInterval, unitSampleClock, unitSampleNanoTime)
    private val autoReturn = RoomAutoReturn(autoReturnPolicy, autoReturnNanoTime, policyRuntime)
    private val lifecycleCountdown = LifecycleCountdown()
    private var lastEndOperation: Pair<Long, tserver.runtime.SessionEndState>? = null
    private var ioDraining = false
    private var destroyRequested = false
    private var adoptingRoomTransition = false
    private var roomTransitionRequested: PendingRoomTransition? = null
    private var roomTransitionOperationId: Long? = null

    /**
     * 供应用层读取的不可变房间快照，只在房间循环里随已采样的 MatchSnapshot 更新；
     * 网络线程只读这个缓存，不触发额外采样。
     *
     * 构造时先放一个兜底快照（只读生命周期报告，不采样名册）。否则开房在加载引擎前
     * 失败且清理未确认时，应用快照会因没有房间而掩盖残留实例。
     */
    @Volatile
    private var cachedSnapshot: RoomSnapshot? = initialRoomSnapshot()
    private var lastRoomSampleAt: Long? = null
    private var roomSampleFailed = false

    override fun roomSnapshot(): RoomSnapshot? = cachedSnapshot?.let {
        val quality = when {
            roomSampleFailed -> tserver.room.RoomSampleQuality.FAILED
            lastRoomSampleAt == null -> tserver.room.RoomSampleQuality.NEVER_SAMPLED
            System.nanoTime() - lastRoomSampleAt!! >= Duration.ofSeconds(5).toNanos() -> tserver.room.RoomSampleQuality.STALE
            else -> tserver.room.RoomSampleQuality.FRESH
        }
        RoomSnapshot(it.context, it.state, it.players, it.unitSnapshot, it.unitSampleFailure, quality)
    }

    /** 返厅会推进对局代次：编排线程立即刷新缓存，同一批次的后续操作才能看到新上下文。 */
    override fun returnToLobby(delaySeconds: Int): OperationResult =
        try {
            session.returnToLobby(delaySeconds)
        } finally {
            refreshRoomSnapshot()
        }

    override fun lifecycleOperation(): tserver.runtime.SessionEndOperation? = session.lifecycleStatus()

    /** 结束确认同样可能推进代次；网络线程仍只读发布后的缓存。 */
    override fun pollLifecycle(): tserver.runtime.SessionEndOperation? =
        try {
            session.pollLifecycle()
        } finally {
            refreshRoomSnapshot()
        }

    override fun open(): OperationResult {
        val loaded = session.load()
        println("引擎加载：${loaded.toChinese()}；当前阶段：${session.phase().toChinese()}")
        if (loaded is Rejected) return loaded
        val opened = session.openLobby()
        println("战役室：${opened.toChinese()}；当前阶段：${session.phase().toChinese()}")
        if (opened is Rejected) return opened
        messages = SessionMessages(SessionMessageTransport(session)).also { cleanup += it }
        notifications = tserver.runtime.notification.SessionNotifications(session, messages).also { cleanup += it }
        notifications.installPresentationRuntime(tserver.runtime.notification.RoomPresentationRuntime())
        // The host owns semantic return output; the official adapter retains only its protocol suppression hook.
        setReturnAnnouncementsManaged(true)
        replies = messages.sender("core-replies", MessageGrants(direct = true), MessageLane.CORE).also { cleanup += it }
        commands = tserver.runtime.command.SessionCommands(
            session, messages, debugPolicy,
        ).also { cleanup += it }
        // 先注册宿主命令，再启用插件；插件冲突只使该插件启用失败。
        configureCommands(commands)
        session.installPublishedRoomView { notifications.policyViewSnapshot() }
        val plugins = serverDir?.takeUnless { pluginsManagedExternally }?.let {
            tserver.runtime.plugin.PluginHost(it.resolve("plugins"), commands, disabledPlugins,
                notifications = notifications, catalog = applicationCatalog,
                requiredPlugins = requiredPlugins,
                nativeServices = nativeServices,
                returnAnnouncementsChanged = notifications::setLegacyReturnClaimed,
                policyRuntime = policyRuntime,
                connectionAdmission = connectionAdmission)
                .also { cleanup += it }
        }
        plugins?.start()
        refreshRoomSnapshot()
        if (!pluginsManagedExternally) publishOpened()
        return Accepted
    }

    override fun close(): OperationResult = closeRoom(polling = false)

    override fun pollClose(): OperationResult = closeRoom(polling = true)

    private fun closeRoom(polling: Boolean): OperationResult {
        ioDraining = false
        setReturnAnnouncementsManaged(false)
        // 关闭前保留一份最近快照，清理失败时管理面仍能看到当时的玩家与阶段。
        refreshRoomSnapshot()
        // 单个组件失败也继续回收其他组件；失败引用保留给显式重试。
        cleanup.toList().asReversed().forEach { resource ->
            try { resource.close(); cleanup.remove(resource) }
            catch (error: Exception) {
                if (error is tserver.runtime.io.PluginWorkDrainingException) ioDraining = true
                else System.err.println("房间服务清理失败：${error.javaClass.simpleName}：${error.message}")
            }
        }
        val operation = session.lifecycleStatus()
        val adopting = adoptingRoomTransition || (!destroyRequested &&
            operation?.request?.target == tserver.runtime.SessionEndTarget.CLOSE)
        adoptingRoomTransition = false
        if (adopting) destroyRequested = true
        val retry = !polling && !adopting && (operation?.request?.target != tserver.runtime.SessionEndTarget.CLOSE ||
            operation?.state == tserver.runtime.SessionEndState.FAILED)
        val result = if (!destroyRequested || retry) {
            destroyRequested = true
            session.destroy()
        } else {
            val status = session.pollLifecycle()
            if (status?.state == tserver.runtime.SessionEndState.FAILED) Rejected(tserver.game.RejectReason.RELEASE_FAILED)
            else Accepted
        }
        return if (cleanup.isEmpty()) result else Rejected(tserver.game.RejectReason.RELEASE_FAILED)
    }
    override fun isClosePending(): Boolean = ioDraining || session.lifecycleStatus()?.let { operation ->
        operation.state == tserver.runtime.SessionEndState.PENDING ||
            (operation.request.target == tserver.runtime.SessionEndTarget.CLOSE && operation.uncertain &&
                operation.submissionState == tserver.runtime.SessionEndSubmissionState.ACCEPTED &&
                operation.failure == tserver.runtime.SessionEndFailure.EXECUTION_FAILED &&
                operation.transitions.none { it.evidence == tserver.runtime.SessionEndEvidence.CONTEXT_CHANGED ||
                    it.evidence == tserver.runtime.SessionEndEvidence.SUPERSEDED })
    } == true

    /** 构造时的兜底快照：只读生命周期报告，不采样名册，也不加载引擎。 */
    private fun initialRoomSnapshot(): RoomSnapshot {
        val report = try { session.report() } catch (error: Exception) { null }
        return pendingRoomSnapshot(
            sessionId = report?.sessionId?.value.orEmpty(),
            generation = report?.generation?.value ?: 0L,
        )
    }

    /**
     * 只在房间循环内调用。会话/代次始终取生命周期报告，名册采样失败时保留上一次玩家，
     * 不向应用层抛错，也不让旧 generation 继续对外发布。
     */
    private fun refreshRoomSnapshot() {
        val report = try { session.report() } catch (error: Exception) { roomSampleFailed = true; return }
        val context = RoomContext(report.sessionId.value, report.generation.value)
        val snapshot = try { session.snapshot() } catch (error: Exception) {
            roomSampleFailed = true
            // 采样失败时仍同步会话/代次，但只有同一代次才保留旧名册。
            cachedSnapshot = fallbackRoomSnapshot(context, report.phase, cachedSnapshot)
            return
        }
        roomSampleFailed = snapshot.sessionId != report.sessionId || snapshot.generation != report.generation
        if (!roomSampleFailed) lastRoomSampleAt = System.nanoTime()
        cachedSnapshot = snapshot.toRoomSnapshot(
            context,
            report.phase,
            units.snapshotFor(context),
            units.failureFor(context),
        )
    }

    override fun isCloseConfirmed(): Boolean = cleanup.isEmpty() &&
        session.lifecycleStatus()?.let { it.request.target == tserver.runtime.SessionEndTarget.CLOSE &&
            it.state == tserver.runtime.SessionEndState.COMPLETED } == true

    private val phaseTimings = mutableMapOf<String, tserver.runtime.CallbackTiming>()
    private var stepping = false
    private val ownerThread = Thread.currentThread()
    private fun <T> stage(name: String, action: () -> T): T = phaseTimings.getOrPut(name) {
        tserver.runtime.CallbackTiming(java.util.logging.Logger.getLogger(HostedGameRoom::class.java.name))
    }.measure("room phase: $name", action)

    fun step() {
        check(Thread.currentThread() === ownerThread && !stepping) { "Room step must be non-reentrant on its owner thread" }
        stepping = true
        try { stepBoundary() } finally {
            if (!session.automationCoordinator.idle) session.automationCoordinator.abort()
            stepping = false
        }
    }

    private fun stepBoundary() {
        // 到点后交给 RoomHost 开始关闭；此前保持房间循环和消息服务可用。
        if (roomTransitionRequested != null && session.lifecycleStatus()?.let {
                val report = session.report()
                it.id == roomTransitionOperationId && it.state == tserver.runtime.SessionEndState.PENDING &&
                    it.request.sessionId == report.sessionId && it.request.generation == report.generation &&
                    session.lifecycleRemainingDelaySeconds() == 0
            } == true) return
        val currentOperation = session.lifecycleStatus()
        val currentReport = session.report()
        val waitingForTransition = roomTransitionRequested != null && currentOperation?.let {
            it.id == roomTransitionOperationId && it.request.sessionId == currentReport.sessionId &&
                it.request.generation == currentReport.generation && it.state == tserver.runtime.SessionEndState.PENDING
        } == true
        // Reconcile and freeze one input cut before any room business callback.
        notifications.beginPresentationBoundary()
        val inputs = stage("capture") { session.captureRoomInput(pollEndLifecycle = !waitingForTransition) }
        val commandBoundary = commands.dispatcher.captureBoundary()
        val automationBoundary = commands.captureAutomationBoundary()
        val snapshot = try { session.snapshot() } catch (error: Exception) {
            autoReturn.observationUnavailable()
            throw error
        }
        val matchEvents = session.pollMatchEvents(snapshot)
        matchEvents.forEach(::printMatchEvent)
        // Publish intent scope before room-view and event callbacks; decisions run after those facts.
        autoReturn.observeScope(session)
        session.automationCoordinator.begin(snapshot)
        stage("facts") { notifications.observe(snapshot, matchEvents) }
        stage("automation-observe") { commands.observePlugins(snapshot, notifications.observedMessageScope(), automationBoundary) }
        stage("automation-lobby-execute") { session.automationCoordinator.executeLobby() }
        outcomes.observe(snapshot)
        roster.observe(snapshot)
        if (snapshot.controller != lastController) {
            println("房间控制者：${snapshot.controller?.value ?: "无"}")
            lastController = snapshot.controller
        }
        // Controller/start/UI processing reads plugin state updated by this boundary’s fact callbacks.
        val inputPhase = session.phase()
        val processed = stage("native-requests") { session.processCapturedRoomRequests(inputs) }
        // Parse/authorize captured text against the refreshed controller; callback submissions stay outside this cut.
        inputs.text.forEach { commands.submitPlayer(it, commandBoundary) }
        stage("commands") { commands.dispatcher.drain(commandBoundary) }
        stage("automation-lifecycle-execute") { session.automationCoordinator.executeLifecycle() }
        val failure = processed.controllerUpdate?.takeIf { it is Rejected }
        if (failure != null && failure != lastControllerFailure) println("房间控制权更新：${failure.toChinese()}")
        lastControllerFailure = failure
        processed.startRequests.forEach { outcome ->
            println("玩家 ${outcome.request.actor.value} 请求开局：${outcome.result.toChinese()}；${tserver.runtime.operationDiagnostic(outcome.result)}；phase=$inputPhase generation=${snapshot.generation.value}")
            reportRejection(session, replies, outcome.request.actor, "开局请求", outcome.result)
        }
        processed.lobbyActions.forEach { outcome ->
            println("房间操作 ${outcome.request.action}：${outcome.result.toChinese()}；${tserver.runtime.operationDiagnostic(outcome.result)}")
            val actor = (outcome.request.actor as? RoomActor.Player)?.id
            if (actor != null) reportRejection(session, replies, actor, "房间操作", outcome.result)
        }
        processed.kicks.forEach { outcome ->
            println("踢出玩家 ${outcome.request.target.value}：${outcome.result.toChinese()}")
            val actor = (outcome.request.actor as? RoomActor.Player)?.id
            if (actor != null) reportRejection(session, replies, actor, "踢出玩家", outcome.result)
        }
        // 先交付终局消息，再执行默认结束策略；插件有机会完成结算、暂缓或自行请求返厅。
        messages.drain()
        // Commands/UI may mutate the roster or scope; automatic decisions must use fresh facts.
        val decisionSnapshot = session.snapshot()
        stage("automatic-end") { autoReturn.observe(session, decisionSnapshot) }
        autoReturn.consumeRoomTransition()?.let { transition ->
            roomTransitionRequested = transition
            roomTransitionOperationId = session.lifecycleStatus()?.id
        }
        val operation = session.lifecycleStatus()
        val reportForCountdown = session.report()
        val matching = operation?.takeIf {
            it.request.sessionId == reportForCountdown.sessionId &&
                it.request.generation == reportForCountdown.generation && reportForCountdown.phase == EnginePhase.IN_MATCH
        }
        val transition = roomTransitionRequested.takeIf { operation?.id == roomTransitionOperationId }
        val notice = lifecycleCountdown.observe(matching, session.lifecycleRemainingDelaySeconds(), transition)
        val messageScope = notifications.observedMessageScope()
        if (notice != null && messageScope != null && matching != null) {
            val action = when {
                matching.request.target == tserver.runtime.SessionEndTarget.RETURN_TO_LOBBY -> tserver.api.presentation.LifecyclePresentationAction.RETURN_TO_LOBBY
                transition == PendingRoomTransition.RESTART -> tserver.api.presentation.LifecyclePresentationAction.RESTART_ROOM
                else -> tserver.api.presentation.LifecyclePresentationAction.CLOSE_ROOM
            }
            notifications.queuePresentation(tserver.api.presentation.PresentationNotice.LifecycleCountdown(
                messageScope, matching.id, action, requireNotNull(session.lifecycleRemainingDelaySeconds())))
        }
        notifications.queueLifecyclePresentation()
        notifications.flushPresentations()
        messages.drain()
        val report = session.report()
        val phase = report.phase
        // 插件或零延迟返厅可能已推进代次，不能把旧名册和新阶段拼成一份缓存。
        val publishedSnapshot = if (report.sessionId != snapshot.sessionId || report.generation != snapshot.generation) {
            session.snapshot()
        } else snapshot
        val context = RoomContext(report.sessionId.value, report.generation.value)
        units.observe(session, context, phase)
        // 复用本轮已采样的快照，避免为应用层再采样一次玩家列表。
        roomSampleFailed = publishedSnapshot.sessionId != report.sessionId || publishedSnapshot.generation != report.generation
        if (!roomSampleFailed) lastRoomSampleAt = System.nanoTime()
        cachedSnapshot = publishedSnapshot.toRoomSnapshot(
            context,
            phase,
            units.snapshotFor(context),
            units.failureFor(context),
        )
        session.lifecycleStatus()?.let { operation ->
            val key = operation.id to operation.state
            if (key != lastEndOperation) {
                val status = when (operation.state) {
                    tserver.runtime.SessionEndState.PENDING -> "处理中"
                    tserver.runtime.SessionEndState.COMPLETED -> "已完成"
                    tserver.runtime.SessionEndState.FAILED -> "失败：${operation.failure}"
                }
                println("[生命周期] 操作=${operation.request.target} 编号=${operation.id}：$status")
                lastEndOperation = key
            }
        }
        if (phase != lastPhase) { println("服务器阶段：${phase.toChinese()}"); lastPhase = phase }
    }

    /** 外层房间循环在主线程取走一次关闭或重建请求。 */
    fun consumeRoomTransition(): PendingRoomTransition? {
        val transition = roomTransitionRequested ?: return null
        val operation = session.lifecycleStatus()
        val report = session.report()
        if (operation == null || operation.id != roomTransitionOperationId ||
            operation.request.sessionId != report.sessionId || operation.request.generation != report.generation ||
            operation.failure == tserver.runtime.SessionEndFailure.CONTEXT_CHANGED) {
            roomTransitionRequested = null
            roomTransitionOperationId = null
            return null
        }
        if (operation.state == tserver.runtime.SessionEndState.PENDING &&
            (session.lifecycleRemainingDelaySeconds() ?: 0) > 0) return null
        roomTransitionRequested = null
        roomTransitionOperationId = null
        destroyRequested = true
        adoptingRoomTransition = true
        return transition
    }

}

/**
 * 低频发布单位基础快照。HTTP 永远读取这里缓存的不可变值，不直接调用官方反射。
 * 采样与插件共享会话查询额度；失败保留上一份成功快照并附带稳定失败名。
 */
private class RoomUnitWatch(
    interval: Duration,
    private val clock: Clock,
    private val nanoTime: () -> Long,
) {
    private val intervalNanos = interval.toNanos().also { require(it > 0) }
    private var scope: RoomContext? = null
    private var lastAttemptNanos: Long? = null
    private var snapshot: RoomUnitSnapshot? = null
    private var failure: String? = null

    fun observe(session: GameSession, context: RoomContext, phase: EnginePhase) {
        if (scope != context) {
            scope = context
            lastAttemptNanos = null
            snapshot = null
            failure = null
        }
        if (phase != EnginePhase.IN_MATCH) {
            lastAttemptNanos = null
            snapshot = null
            failure = null
            return
        }
        val now = nanoTime()
        val previousAttempt = lastAttemptNanos
        if (previousAttempt != null && now - previousAttempt < intervalNanos) return
        lastAttemptNanos = now
        when (val result = session.readUnits(UnitQuery(
            includeDead = false,
            limit = MAX_PUBLISHED_UNITS,
        ))) {
            is UnitQueryResult.Available -> {
                val sampled = result.snapshot
                snapshot = RoomUnitSnapshot(
                    tick = sampled.tick,
                    sampledAt = clock.instant(),
                    units = sampled.units.map { unit ->
                        RoomUnit(
                            unitId = unit.ref.id,
                            typeKey = unit.typeKey,
                            ownerSlot = unit.ownerSlot,
                            team = unit.team,
                            hp = unit.hp,
                            maxHp = unit.maxHp,
                            x = unit.x,
                            y = unit.y,
                            dead = unit.dead,
                        )
                    },
                )
                failure = null
            }

            is UnitQueryResult.Rejected -> {
                failure = result.reason.name
                if (result.reason == UnitGameplayFailure.NOT_READY) snapshot = null
            }
        }
    }

    fun snapshotFor(context: RoomContext): RoomUnitSnapshot? =
        snapshot.takeIf { scope == context }

    fun failureFor(context: RoomContext): String? =
        failure.takeIf { scope == context }
}

private const val MAX_PUBLISHED_UNITS = 16_384

/** 对局结果原始观察日志；展示官方采样字段，不自行推断整局胜负。 */
private class MatchOutcomeWatch {
    private var generation: MatchGeneration? = null
    private var previous: Map<tserver.game.MatchParticipantId, Pair<tserver.game.PlayerMatchState, Boolean>> = emptyMap()

    fun observe(snapshot: MatchSnapshot) {
        if (snapshot.generation != generation) {
            generation = snapshot.generation
            previous = emptyMap()
        }
        if (snapshot.participants.isEmpty()) return
        val current = snapshot.participants.asSequence()
            .filter { !it.spectator.orFalse() }
            .mapNotNull { player -> player.participantId?.let { id ->
                player.matchState?.let { id to (it.copy(sampledTick = null) to player.connected) }
            } }
            .toMap()
        current.forEach { (id, value) ->
            if (previous[id] != value) {
                val player = snapshot.participants.firstOrNull { it.participantId == id } ?: return@forEach
                val state = requireNotNull(player.matchState)
                println(
                    "[对局状态采样] 代次=${snapshot.generation.value} tick=${state.sampledTick ?: "-"} " +
                        "参赛者=${id.value} 连接身份=${player.id.value} 槽位=${player.slot} 队伍=${teamText(player.team)} " +
                        "在线=${if (value.second) "是" else "否"} " +
                        "投降(E)=${state.surrendered} 科技失败(F)=${state.defeatedByTech} " +
                        "单位全灭(G)=${state.wipedOut} 胜利广播标记(H)=${state.victory} " +
                        "手动共享控制(I)=${state.sharedControlManual} 自动共享控制(J)=${state.sharedControlAutomatic}",
                )
            }
        }
        previous = current
    }
}

private fun printMatchEvent(event: tserver.runtime.MatchEvent) {
    val prefix = "代次=${event.context.generation.value} tick=${event.context.tick}"
    when (event) {
        is tserver.runtime.MatchEvent.PlayerState -> {
            val action = when (event.kind) {
                tserver.runtime.PlayerMatchEventKind.SURRENDERED -> "已执行投降"
                tserver.runtime.PlayerMatchEventKind.TECH_DEFEATED -> "科技失败标记已设置"
                tserver.runtime.PlayerMatchEventKind.WIPED_OUT -> "单位全灭"
                tserver.runtime.PlayerMatchEventKind.VICTORY_ANNOUNCED -> "官方已播报胜利"
            }
            println("[对局事件] $prefix 玩家=${event.participant.name ?: event.participant.id.value} " +
                "参赛者=${event.participant.id.value}：$action")
        }
        is tserver.runtime.MatchEvent.Finished -> {
            val result = event.result
            val source = when (result.source) {
                tserver.runtime.MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT -> "官方胜利播报标记"
                tserver.runtime.MatchResultSource.INFERRED_STANDARD_ELIMINATION -> "标准淘汰规则推断"
            }
            fun names(players: List<tserver.runtime.MatchParticipant>) = players.joinToString { player ->
                "${player.name ?: player.id.value}（${teamText(player.team)}）"
            }
            val detail = if (result.draw) "无存活队伍，记录平局"
                else "胜方：${names(result.winners)}；败方：${names(result.losers)}"
            println("[对局结果] $prefix 来源=$source；$detail；结果已记录，交由房间结束策略处理。")
        }
    }
}

private fun Boolean?.orFalse(): Boolean = this == true

private fun OperationResult.toChinese(): String = when (this) {
    Accepted -> "成功"
    is Rejected -> "拒绝（${tserver.runtime.operationRejectionText(this)}）"
}

private fun tserver.game.EnginePhase.toChinese(): String = when (this) {
    tserver.game.EnginePhase.ABSENT -> "未加载"
    tserver.game.EnginePhase.READY -> "已就绪"
    tserver.game.EnginePhase.LOBBY -> "战役室已开放"
    tserver.game.EnginePhase.IN_MATCH -> "对局中"
    tserver.game.EnginePhase.DESTROYED -> "已销毁"
}

private fun tserver.game.RejectReason.toChinese(): String = when (this) {
    tserver.game.RejectReason.UNSUPPORTED -> "暂不支持"
    tserver.game.RejectReason.INVALID_STATE -> "操作条件不满足，服务端未提供细化原因"
    tserver.game.RejectReason.STALE_GENERATION -> "对局代次已过期"
    tserver.game.RejectReason.DESTROYED -> "服务器已关闭"
    tserver.game.RejectReason.INVALID_CONFIGURATION -> "运行配置无效"
    tserver.game.RejectReason.LOAD_FAILED -> "引擎加载失败"
    tserver.game.RejectReason.RELEASE_FAILED -> "资源释放失败"
    tserver.game.RejectReason.OPEN_FAILED -> "战役室开放失败"
    tserver.game.RejectReason.NOT_AUTHORIZED -> "没有房间控制权限"
    tserver.game.RejectReason.INVALID_ARGUMENT -> "操作参数无效"
}

/** 名册心跳；ping 每次采样都会变，因此它不参与「是否变化」的判定。 */
private const val ROSTER_HEARTBEAT_NANOS = 5_000_000_000L

/**
 * 战役室名册的命令行视图。只在成员进出、字段变化或心跳到期时输出，
 * 不随每个 100ms 采样刷屏。命令行输出是当前唯一的运维界面。
 */
private class RoomRosterWatch {
    private var generation: MatchGeneration? = null
    private var previous: Map<PlayerId, String> = emptyMap()
    private var lastPrintAt = 0L

    fun observe(snapshot: MatchSnapshot) {
        if (snapshot.generation != generation) {
            generation = snapshot.generation
            println("名册代次：${snapshot.generation.value}")
        }
        val current = snapshot.players.associateBy { it.id }
        val stable = current.mapValues { (_, player) -> stableKey(player) }
        val joined = current.keys - previous.keys
        val left = previous.keys - current.keys
        val changed = stable.any { (id, key) -> previous[id] != key }
        if (joined.isNotEmpty() || left.isNotEmpty() || changed) {
            joined.forEach { id ->
                val player = current.getValue(id)
                println("玩家加入：${describe(player)}")
            }
            left.forEach { println("玩家离开：${it.value}") }
            previous = stable
            printRoster(snapshot)
            lastPrintAt = System.nanoTime()
            return
        }
        val now = System.nanoTime()
        if (current.isNotEmpty() && now - lastPrintAt > ROSTER_HEARTBEAT_NANOS) {
            printRoster(snapshot)
            lastPrintAt = now
        }
    }

    private fun stableKey(player: PlayerView): String = listOf(
        player.name, player.slot, player.team, player.ai, player.spectator,
        player.connected, player.remoteHuman,
    ).joinToString("|")

    private fun printRoster(snapshot: MatchSnapshot) {
        val controller = snapshot.controller
        println(
            "[名册] ${snapshot.players.size} 人  代次=${snapshot.generation.value}  " +
                "tick=${snapshot.tick ?: "-"}  控制者=${controller?.value ?: "无"}",
        )
        snapshot.players.forEach { player ->
            val mark = if (player.id == controller) "*" else " "
            println("  $mark ${describe(player)}")
        }
    }

    private fun describe(player: PlayerView): String = buildString {
        append(player.id.value)
        append(" 槽位=").append(player.slot)
        append(" 名字=").append(player.name ?: "未采样")
        append(" 队伍=").append(teamText(player.team))
        append(" ping=").append(player.pingMillis?.takeIf { it >= 0 }?.let { "${it}ms" } ?: "-")
        append(if (player.ai == true) " AI" else " 真人")
        if (player.spectator == true) append(" 旁观")
        if (!player.connected) append(" 离线")
    }
}

/**
 * 被拒绝的操作回一句系统消息。此前玩家只看到"没反应"，无法区分"没收到"和"被拒绝"。
 * 当前通过会话消息服务定向发送；目标只从当前连接快照解析。
 */
private fun reportRejection(session: GameSession, replies: MessageSender, actor: PlayerId, what: String, result: OperationResult) {
    if (result !is Rejected) return
    val target = session.messageSnapshot()?.recipients?.firstOrNull { it.player == actor } ?: return
    submitCoreMessage(replies, broadcast = false,
        target = target,
        text = "你的$what 被拒绝：${tserver.runtime.operationRejectionText(result)}",
        appearance = MessageAppearance.ServerLabel(ChatColor.YELLOW))
}

private fun submitCoreMessage(
    sender: MessageSender,
    broadcast: Boolean,
    text: String,
    appearance: MessageAppearance,
    target: tserver.game.MessageConnectionRef? = null,
) {
    val submission = if (broadcast) sender.broadcast(text, appearance)
        else target?.let { sender.send(it, text, appearance) } ?: return
    when (submission) {
        is MessageSubmission.Rejected -> System.err.println("消息入队失败：${submission.reason}")
        is MessageSubmission.Accepted -> submission.completion.whenComplete { report, error ->
            if (error != null) System.err.println("消息发送失败：${error.javaClass.simpleName}")
            else if (report.failure != null) System.err.println("消息发送失败：${report.failure}")
        }
    }
}

private fun teamText(team: LobbyTeam?): String = when (team) {
    null -> "未采样"
    LobbyTeam.Auto -> "自动"
    is LobbyTeam.Fixed -> "固定(${team.index})"
}
