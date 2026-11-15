package tserver.runtime.notification

import tserver.runtime.toApiAuthenticatedAccount

import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.PluginEvents
import tserver.api.PluginMessages
import tserver.api.Registration
import tserver.api.ResultParticipant
import tserver.api.RoomEvent
import tserver.api.RoomEventListener
import tserver.api.RoomMember
import tserver.api.RoomEventOrigin
import tserver.api.RoomPhase
import tserver.api.match.MatchHistoryFailure
import tserver.api.match.MatchHistoryResult
import tserver.api.match.MatchHistorySession
import tserver.game.ConnectionEvent
import tserver.game.EnginePhase
import tserver.game.LobbyTeam
import tserver.game.MatchGeneration
import tserver.game.MatchSnapshot
import tserver.game.MessageConnectionRef
import tserver.game.PlayerView
import tserver.runtime.GameSession
import tserver.runtime.MatchEvent
import tserver.runtime.MatchParticipant
import tserver.runtime.MatchResultSource
import tserver.runtime.SessionEndOperation
import tserver.runtime.SessionEndState
import tserver.runtime.SessionEndTarget
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.MessageSender
import tserver.runtime.message.PluginMessageBridge
import tserver.runtime.message.SessionMessages
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.Collections
import java.util.LinkedHashMap
import java.util.LinkedHashSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 每会话一个实例的只读事实发布器。由 launcher 在 `pollMatchEvents` 之后、会话线程上调用
 * [observe]；它只把已确认的事实转换成不可变 [RoomEvent]，不生成文案、不触发返厅、不推断胜负。
 *
 * 收件人事实取自已认证的消息接收快照：AI、离线参赛缓存和稳定连接都不会被当成新加入。
 * 消息快照只决定“哪些连接可以发信”；读取失败时仍从引擎快照发布目录和只依赖会话/代次的
 * 结束事实，不把“读不到消息收件人”当成“房间不可用”或“所有连接已离开”。
 * 订阅注册、订阅撤销与回调都在宿主构造线程执行；事件本身是多轮去重的，不提供历史回放。
 */
class SessionNotifications(
    private val session: GameSession,
    private val messages: SessionMessages,
    private val maxSubscriptions: Int = DEFAULT_MAX_SUBSCRIPTIONS,
) : AutoCloseable {
    private class Subscription(val owner: String, val listener: RoomEventListener, val active: () -> Boolean) {
        @Volatile var closed = false
    }

    private data class Connected(val ref: MessageConnectionRef, val member: RoomMember)

    private val logger = Logger.getLogger(SessionNotifications::class.java.name)
    private val callbackTiming = tserver.runtime.CallbackTiming(logger)
    private val ownerThread = Thread.currentThread()
    private val lock = Any()
    private val subscriptions = LinkedHashSet<Subscription>()
    private val services = LinkedHashSet<PluginServices>()
    private val roomView = SessionRoomView()
    private val matchHistory = SessionMatchHistory()
    private val closed = AtomicBoolean(false)
    private var presentation: RoomPresentationDispatcher? = null

    internal fun installPresentationRuntime(runtime: RoomPresentationRuntime) {
        check(Thread.currentThread() === ownerThread)
        val current = presentation
        if (current == null) presentation = RoomPresentationDispatcher(session, messages, runtime) else current.runtime = runtime
    }
    internal fun setLegacyReturnClaimed(claimed: Boolean) { presentation?.legacyReturnClaimed = claimed }
    internal fun beginPresentationBoundary() { presentation?.runtime?.beginBoundary() }
    internal fun queuePresentation(notice: tserver.api.presentation.PresentationNotice) { presentation?.enqueue(notice) }
    internal fun flushPresentations(): Int = presentation?.drain() ?: 0

    /** Publish execution results after commit without redelivering business facts or policies. */
    internal fun queueLifecyclePresentation() {
        val operation = session.lifecycleStatus() ?: return
        if (operation.request.target != SessionEndTarget.RETURN_TO_LOBBY) return
        val scope = initialScope() ?: return
        if (scope.sessionId != operation.request.sessionId.value) return
        val state = when (operation.state) {
            SessionEndState.PENDING -> {
                if (scope.phase != RoomPhase.IN_MATCH || scope.generation != operation.request.generation.value) return
                tserver.api.presentation.ReturnPresentationState.STARTED
            }
            SessionEndState.COMPLETED -> {
                if (scope.phase != RoomPhase.LOBBY || scope.generation <= operation.request.generation.value) return
                tserver.api.presentation.ReturnPresentationState.COMPLETED
            }
            SessionEndState.FAILED -> tserver.api.presentation.ReturnPresentationState.FAILED
        }
        val failure = if (state != tserver.api.presentation.ReturnPresentationState.FAILED) null else when (operation.failure) {
            tserver.runtime.SessionEndFailure.REJECTED -> tserver.api.RoomReturnFailure.REJECTED
            tserver.runtime.SessionEndFailure.TIMED_OUT -> tserver.api.RoomReturnFailure.TIMED_OUT
            tserver.runtime.SessionEndFailure.CONTEXT_CHANGED -> tserver.api.RoomReturnFailure.CONTEXT_CHANGED
            tserver.runtime.SessionEndFailure.EXECUTION_FAILED -> tserver.api.RoomReturnFailure.EXECUTION_FAILED
            null -> tserver.api.RoomReturnFailure.UNKNOWN
        }
        queuePresentation(tserver.api.presentation.PresentationNotice.ReturnToLobby(scope, operation.id, state,
            operation.request.returnDelaySeconds, failure))
    }

    /** 最近一次 observe 的宿主上下文；插件消息只能声明与之相同的阶段作用域。 */
    @Volatile
    private var currentScope: MessageScope? = null

    private var observedSessionId: String? = null
    private var observedInstanceId: String? = null
    private var observedGeneration: MatchGeneration? = null
    private val online = LinkedHashMap<String, Connected>()
    private val missedSamples = HashMap<String, Int>()
    private val pendingRegistrations = LinkedHashMap<String, ConnectionEvent>()
    private val callbackClosed = LinkedHashSet<String>()
    private var matchNumber = 0L
    private var startedGeneration: MatchGeneration? = null
    private val finishedGenerations = LinkedHashSet<Long>()
    private val wipedParticipants = mutableSetOf<String>()
    private val returnStarted = LinkedHashSet<Long>()
    private val returnedToLobby = LinkedHashSet<Long>()
    private val returnFailed = LinkedHashSet<Long>()

    init {
        // 宿主在会话线程构造本服务；若当前已处于战役室或对局，先把这次上下文绑定为
        // 插件消息的初始作用域，避免插件在 onEnable 中发送时被误判为未就绪。
        currentScope = initialScope()
        currentScope?.let { scope ->
            // initialScope 已证实该 session 的真实消息 instance，首轮接收采样故障也不丢掉它。
            observedSessionId = scope.sessionId
            observedInstanceId = scope.instanceId
            observedGeneration = MatchGeneration(scope.generation)
            matchHistory.observeScope(scope)
        }
    }

    private fun initialScope(): MessageScope? = try {
        val room = session.messageSnapshot()
        val report = session.report()
        if (room == null || room.sessionId != report.sessionId ||
            room.generation != report.generation || room.phase != report.phase) null
        else when (room.phase) {
            EnginePhase.LOBBY -> MessageScope(room.sessionId.value, room.instanceId,
                room.generation.value, RoomPhase.LOBBY)
            EnginePhase.IN_MATCH -> MessageScope(room.sessionId.value, room.instanceId,
                room.generation.value, RoomPhase.IN_MATCH)
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    /** 同轮通知已确认的消息实例；仅给宿主编排复用，不额外读取连接，也不对插件借出目标。 */
    internal fun observedMessageScope(): MessageScope? {
        check(Thread.currentThread() === ownerThread)
        return currentScope.takeUnless { closed.get() }
    }

    /**
     * 发布本轮新增事实。[matchEvents] 消费当前会话与代次的全灭采样和 [MatchEvent.Finished]，
     * 相同事实不会在后续轮次或后续对局重播。[lifecycle] 默认取当前结束操作状态。
     */
    fun observe(
        snapshot: MatchSnapshot,
        matchEvents: List<MatchEvent>,
        lifecycle: SessionEndOperation? = session.lifecycleStatus(),
    ) {
        check(Thread.currentThread() === ownerThread) { "房间事件必须在宿主线程观察" }
        if (closed.get()) return
        // Freeze subscription membership before room-view/event callbacks can register more listeners.
        val eventRecipients = synchronized(lock) { subscriptions.toList() }
        val declared = Collections.unmodifiableList(ArrayList(matchEvents))
        val report = try { session.report() } catch (error: Exception) {
            // 阶段报告读不到并不证明房间已消失：保留目录，但不能继续授予旧阶段消息作用域。
            currentScope = null
            matchHistory.unavailable()
            logger.log(Level.WARNING, "读取会话阶段失败，跳过本轮通知", error); return
        }
        matchHistory.observeSession(report.sessionId.value)
        if (report.sessionId.value != snapshot.sessionId.value ||
            report.generation != snapshot.generation
        ) {
            // 引擎采样与阶段报告不是同一上下文，旧目录和旧阶段作用域都不能继续对外发布。
            currentScope = null
            roomView.clear()
            matchHistory.unavailable()
            return
        }
        // 房间阶段以阶段报告为准；消息快照只补充实例与收件人，不能决定阶段是否存在。
        val phase = when (report.phase) {
            EnginePhase.LOBBY -> RoomPhase.LOBBY
            EnginePhase.IN_MATCH -> RoomPhase.IN_MATCH
            else -> null
        }
        if (phase == null) {
            currentScope = null
            roomView.clear()
            matchHistory.invalidate()
            observedSessionId = null
            observedInstanceId = null
            observedGeneration = null
            return
        }

        if (observedSessionId != snapshot.sessionId.value) {
            observedSessionId = snapshot.sessionId.value
            observedInstanceId = null
            matchNumber = 0L
            startedGeneration = null
            finishedGenerations.clear()
            wipedParticipants.clear()
            returnStarted.clear()
            returnedToLobby.clear()
            returnFailed.clear()
            online.clear()
            pendingRegistrations.clear()
            missedSamples.clear()
            callbackClosed.clear()
            roomView.clear()
        }

        // 消息快照读取失败或与引擎快照不一致时，只跳过连接事实，不跳过引擎名册与结束事实。
        val room = try { session.messageSnapshot() } catch (error: Exception) {
            logger.log(Level.WARNING, "读取消息接收快照失败，本轮不发布连接事实", error)
            null
        }
        val trustedRoom = room?.takeIf {
            it.sessionId == snapshot.sessionId && it.generation == snapshot.generation &&
                it.phase == report.phase
        }
        // 消息层暂不可用时沿用最后一个已确认实例，仅用于发布不带 target 的只读目录。
        val instanceId = trustedRoom?.instanceId ?: observedInstanceId
        if (instanceId == null) {
            // 从未确认过消息实例：没有可发布的阶段作用域；保留已有目录，不伪造连接。
            currentScope = null
            matchHistory.unavailable()
            return
        }
        val scope = MessageScope(snapshot.sessionId.value, instanceId, snapshot.generation.value, phase)
        matchHistory.observeScope(scope)
        currentScope = trustedRoom?.let { scope }
        val recipients = trustedRoom?.recipients ?: emptyList()
        // 适配器实例变化说明消息连接引用整体换代，旧连接不再在线。
        if (observedInstanceId != scope.instanceId) {
            observedInstanceId = scope.instanceId
            online.clear()
            pendingRegistrations.clear()
            missedSamples.clear()
            callbackClosed.clear()
        }
        if (observedGeneration != snapshot.generation) {
            observedGeneration = snapshot.generation
            wipedParticipants.clear()
            // 旧代次未完成资料补全的注册不得在新阶段重放；在线连接身份仍跨代次保留。
            pendingRegistrations.clear()
        }

        val pending = ArrayList<RoomEvent>()
        // 只有可信消息快照才能更新在线连接与遗漏计数；否则“读不到”会被误当成“都离开”。
        if (trustedRoom != null) observeConnections(snapshot, recipients, scope, pending)
        session.observePolicyScope(scope)
        roomView.observe(snapshot, scope, recipients)
        if (trustedRoom != null && scope.phase == RoomPhase.IN_MATCH && startedGeneration != snapshot.generation) {
            startedGeneration = snapshot.generation
            matchNumber += 1
            val members = matchMembers(snapshot, recipients)
            if (members.isEmpty()) {
                // 插件靠这份名册扣款和部署；空名册会让整局静默不记账，必须明确告警。
                logger.warning(
                    "MatchStarted 名册为空：players=${snapshot.players.size} recipients=${recipients.size} " +
                        "generation=${snapshot.generation}；插件将收不到开局成员",
                )
            }
            pending += RoomEvent.MatchStarted(scope, matchNumber, members)
        }
        declared.forEach { event ->
            when (event) {
                is MatchEvent.Finished -> observeFinished(event, snapshot, scope, pending)
                is MatchEvent.PlayerState -> {
                    if (scope.phase == RoomPhase.IN_MATCH &&
                        event.context.sessionId.value == scope.sessionId &&
                        event.context.generation == snapshot.generation && event.context.tick >= 0 &&
                        event.kind == tserver.runtime.PlayerMatchEventKind.WIPED_OUT &&
                        wipedParticipants.add(event.participant.id.value)
                    ) {
                        pending += RoomEvent.PlayerWipedOut(scope, immutableParticipants(listOf(event.participant)).single(), event.context.tick)
                    }
                }
            }
        }
        lifecycle?.let { observeLifecycle(it, snapshot, scope, pending) }
        pending.forEach { presentation?.enqueue(it) }
        if (pending.isNotEmpty()) dispatch(pending, eventRecipients)
    }

    private fun observeConnections(
        snapshot: MatchSnapshot,
        recipients: List<MessageConnectionRef>,
        scope: MessageScope,
        pending: MutableList<RoomEvent>,
    ) {
        val real = recipients
            .filter { it.sessionId.value == scope.sessionId && it.instanceId == scope.instanceId }
            .distinct()
            .associateBy(::connectionKey)
        // 新加入只认接收快照与在线真人名册的交集；观战真人同样是被认证的在线连接。
        val resolved = real.mapNotNull { (key, ref) ->
            val player = snapshot.players.firstOrNull {
                it.id == ref.player && it.generation == snapshot.generation && it.connected && it.remoteHuman
            } ?: return@mapNotNull null
            key to Connected(ref, member(ref, player, snapshot))
        }.toMap()
        // 同一连接可能改名、换位、换队或接任房主；离开事件保留最后一次可确认的资料，
        // 不能一直沿用入场时的成员信息，也不能因此重新发布加入事件。
        resolved.forEach { (key, connected) ->
            if (key in online) online[key] = connected
        }
        val connectionEvents = session.drainConnectionEvents()
        // 保持同一批官方事实的顺序；成员资料只从本轮快照补全。
        connectionEvents.forEach { fact ->
            if (fact.sessionId != snapshot.sessionId || fact.instanceId != scope.instanceId ||
                fact.generationAtCallback != snapshot.generation
            ) return@forEach
            val key = "${fact.sessionId.value}\u0000${fact.instanceId}\u0000${fact.player.value}"
            when (fact.kind) {
                ConnectionEvent.Kind.REGISTERED -> {
                    if (key !in online && key !in callbackClosed) {
                        resolved[key]?.let { current ->
                            online[key] = current
                            pending += RoomEvent.PlayerJoined(scope, current.member, RoomEventOrigin.OFFICIAL_CALLBACK,
                                reconnected = fact.previousName != null)
                        } ?: run { pendingRegistrations[key] = fact }
                    }
                    missedSamples.remove(key)
                }
                ConnectionEvent.Kind.CLOSED -> {
                    callbackClosed += key
                    while (callbackClosed.size > MAX_REMEMBERED * 16) callbackClosed.remove(callbackClosed.first())
                    pendingRegistrations.remove(key)
                    online.remove(key)?.let { previous ->
                        pending += RoomEvent.PlayerLeft(scope, previous.member, RoomEventOrigin.OFFICIAL_CALLBACK)
                    }
                    missedSamples.remove(key)
                }
            }
        }
        resolved.filterKeys { it !in online && it !in callbackClosed }.forEach { (key, connected) ->
            online[key] = connected
            val registered = pendingRegistrations.remove(key)
                ?.takeIf { it.generationAtCallback == snapshot.generation }
            pending += RoomEvent.PlayerJoined(scope, connected.member,
                if (registered == null) RoomEventOrigin.SNAPSHOT_DIFF else RoomEventOrigin.OFFICIAL_CALLBACK,
                reconnected = registered?.previousName != null)
        }
        online.keys.forEach { key ->
            if (key in real.keys) missedSamples.remove(key)
            else missedSamples[key] = (missedSamples[key] ?: 0) + 1
        }
        // 只有连续成功采样缺失才对账；单次 p/player 抖动不产生离开，采样异常不走这里。
        missedSamples.filterValues { it >= RECONCILE_AFTER_SAMPLES }.keys.forEach { key ->
            online.remove(key)?.let { previous ->
                pending += RoomEvent.PlayerLeft(scope, previous.member, RoomEventOrigin.RECONCILED_SNAPSHOT)
            }
            missedSamples.remove(key)
        }
    }

    /** 只转发当前会话、当前代次的整局结果；同一代次最多一次，旧代次事件永久忽略。 */
    private fun observeFinished(
        event: MatchEvent.Finished,
        snapshot: MatchSnapshot,
        scope: MessageScope,
        pending: MutableList<RoomEvent>,
    ) {
        if (scope.phase != RoomPhase.IN_MATCH) return
        if (event.context.sessionId.value != scope.sessionId ||
            event.context.generation != snapshot.generation
        ) return
        if (!remember(finishedGenerations, snapshot.generation.value)) return
        val result = event.result
        val number = if (startedGeneration == snapshot.generation) matchNumber else matchNumber.coerceAtLeast(1L)
        val finished = RoomEvent.MatchFinished(
            scope = scope,
            number = number,
            source = when (result.source) {
                MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT -> tserver.api.RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT
                MatchResultSource.INFERRED_STANDARD_ELIMINATION -> tserver.api.RoomResultSource.INFERRED_STANDARD_ELIMINATION
            },
            winners = immutableParticipants(result.winners),
            losers = immutableParticipants(result.losers),
        )
        // 在唯一事实确认点记账；不依赖订阅数/查询，也不重放 RoomEvent。
        matchHistory.record(finished, result.context.tick, snapshot, roomView.snapshotForHost())
        pending += finished
    }

    private fun observeLifecycle(
        lifecycle: SessionEndOperation,
        snapshot: MatchSnapshot,
        scope: MessageScope,
        pending: MutableList<RoomEvent>,
    ) {
        // 关房不是返厅：CLOSE 的进行中/失败不能伪装成返厅倒计时或返厅失败。
        if (lifecycle.request.target != SessionEndTarget.RETURN_TO_LOBBY) return
        if (lifecycle.request.sessionId.value != scope.sessionId) return
        val id = lifecycle.id
        when (lifecycle.state) {
            // 只有仍停留在本次返厅请求的对局上下文才算倒计时，过期上下文不再发布。
            SessionEndState.PENDING -> if (scope.phase == RoomPhase.IN_MATCH &&
                scope.generation == lifecycle.request.generation.value &&
                remember(returnStarted, id)
            ) {
                pending += RoomEvent.ReturnStarted(scope, id, lifecycle.request.returnDelaySeconds)
            }
            // 只有确认已回到新代次 LOBBY 才算完成；即时完成时本轮不会补发倒计时事件。
            SessionEndState.COMPLETED -> if (scope.phase == RoomPhase.LOBBY &&
                snapshot.generation.value > lifecycle.request.generation.value &&
                remember(returnedToLobby, id)
            ) {
                pending += RoomEvent.ReturnedToLobby(scope, id)
            }
            SessionEndState.FAILED -> if (remember(returnFailed, id)) {
                val reason = when (lifecycle.failure) {
                    tserver.runtime.SessionEndFailure.REJECTED -> tserver.api.RoomReturnFailure.REJECTED
                    tserver.runtime.SessionEndFailure.TIMED_OUT -> tserver.api.RoomReturnFailure.TIMED_OUT
                    tserver.runtime.SessionEndFailure.CONTEXT_CHANGED -> tserver.api.RoomReturnFailure.CONTEXT_CHANGED
                    tserver.runtime.SessionEndFailure.EXECUTION_FAILED -> tserver.api.RoomReturnFailure.EXECUTION_FAILED
                    null -> tserver.api.RoomReturnFailure.UNKNOWN
                }
                pending += RoomEvent.ReturnFailed(scope, id, reason)
            }
        }
    }

    private fun member(target: MessageConnectionRef, player: PlayerView, snapshot: MatchSnapshot): RoomMember =
        RoomMember(
            target = MessageTarget(target.sessionId.value, target.instanceId, target.player.value),
            name = player.name.orEmpty(),
            slot = player.slot,
            team = (player.team as? LobbyTeam.Fixed)?.index,
            controller = snapshot.controller == player.id,
            participantId = player.participantId?.value,
            clientFingerprint = player.clientFingerprint,
            authenticatedAccount = player.authenticatedAccount.toApiAuthenticatedAccount(),
        )

    private fun matchMembers(
        snapshot: MatchSnapshot,
        recipients: List<MessageConnectionRef>,
    ): List<RoomMember> = snapshot.players.asSequence()
        .filter { it.connected && it.remoteHuman && it.generation == snapshot.generation }
        .mapNotNull { player ->
            // 单轮消息采样可能漏连接；只回退到此前真实确认、尚未关闭的同一连接。
            val ref = recipients.firstOrNull { it.player == player.id && it.sessionId == snapshot.sessionId &&
                it.instanceId == currentScope?.instanceId }
                ?: online.values.firstOrNull { it.ref.player == player.id }?.ref
            ref?.let { member(it, player, snapshot) }
        }
        .distinctBy { it.target }
        .toList()

    private fun connectionKey(ref: MessageConnectionRef): String =
        "${ref.sessionId.value}\u0000${ref.instanceId}\u0000${ref.player.value}"

    private fun immutableParticipants(participants: List<MatchParticipant>): List<ResultParticipant> =
        Collections.unmodifiableList(participants.map {
            ResultParticipant(
                participantId = it.id.value,
                name = it.name.orEmpty(),
                slot = it.slot,
                team = (it.team as? LobbyTeam.Fixed)?.index,
            )
        })

    /** 有界去重集合；返回 true 表示首次记录。 */
    private fun remember(seen: LinkedHashSet<Long>, value: Long): Boolean {
        if (!seen.add(value)) return false
        while (seen.size > MAX_REMEMBERED) seen.remove(seen.first())
        return true
    }

    /** 宿主线程串行回调；单个监听器异常不能阻止其他插件，事件值在分发前已不可变。 */
    private fun dispatch(events: List<RoomEvent>, recipients: List<Subscription> = synchronized(lock) { subscriptions.toList() }) {
        if (recipients.isEmpty()) return
        events.forEach { event ->
            recipients.forEach { subscription ->
                if (subscription.closed) return@forEach
                if (!isActive(subscription)) return@forEach
                try {
                    callbackTiming.measure("plugin ${subscription.owner} event ${event.javaClass.simpleName}") { subscription.listener.onEvent(event) }
                } catch (error: Throwable) {
                    rethrowFatalPluginError(error)
                    logger.log(Level.WARNING, "插件事件监听异常：${subscription.owner}", error)
                }
            }
        }
    }

    private fun isActive(subscription: Subscription): Boolean = try {
        subscription.active()
    } catch (_: Exception) {
        false
    }

    /** 由 [PluginServices] 转发；注册必须在宿主线程，容量有界，关闭后不再接收。 */
    private fun subscribe(owner: String, listener: RoomEventListener, active: () -> Boolean): Registration {
        check(Thread.currentThread() === ownerThread) { "事件订阅必须在宿主线程执行" }
        check(active()) { "插件已停用" }
        val subscription = Subscription(owner, listener, active)
        synchronized(lock) {
            check(!closed.get()) { "通知服务已关闭" }
            check(subscriptions.size < maxSubscriptions) { "事件订阅数已达上限" }
            subscriptions += subscription
        }
        return Registration {
            subscription.closed = true
            synchronized(lock) { subscriptions.remove(subscription) }
        }
    }

    private fun revokeOwner(owner: String) {
        synchronized(lock) {
            subscriptions.filter { it.owner == owner }.forEach { it.closed = true }
            subscriptions.removeAll { it.owner == owner }
        }
    }

    internal fun policyViewSnapshot(): tserver.api.room.RoomViewSnapshot? {
        check(Thread.currentThread() === ownerThread) { "room view access must run on the room thread" }
        return roomView.snapshotForHost()
    }

    /**
     * 的全部订阅并关闭 sender，排队中及尚未完成的分段随之失效。
     */
    internal fun pluginServices(owner: String, grants: MessageGrants, active: () -> Boolean): PluginServices {
        require(owner.isNotBlank()) { "插件 owner 不能为空" }
        check(!closed.get()) { "通知服务已关闭" }
        val sender = messages.sender(owner, grants)
        val created = PluginServices(owner, sender, grants, active)
        synchronized(lock) {
            if (closed.get()) {
                sender.close()
                error("通知服务已关闭")
            }
            services += created
        }
        return created
    }

    internal inner class PluginServices internal constructor(
        private val owner: String,
        private val sender: MessageSender,
        grants: MessageGrants,
        private val active: () -> Boolean,
    ) : AutoCloseable {
        private val serviceClosed = AtomicBoolean(false)

        val messages: PluginMessages = PluginMessageBridge(sender, grants, ::currentScope, active)

        private fun leaseActive(): Boolean = !serviceClosed.get() && !closed.get() &&
            try { active() } catch (_: Exception) { false }

        val events: PluginEvents = object : PluginEvents {
            override fun subscribe(listener: RoomEventListener): Registration =
                this@SessionNotifications.subscribe(owner, listener, ::leaseActive)

            override fun matchHistory(afterSequence: Long, limit: Int, expectedSession: MatchHistorySession?): MatchHistoryResult {
                if (Thread.currentThread() !== ownerThread) return MatchHistoryResult.Rejected(MatchHistoryFailure.WRONG_THREAD)
                if (!leaseActive()) return MatchHistoryResult.Rejected(MatchHistoryFailure.OWNER_CLOSED)
                return this@SessionNotifications.matchHistory.query(afterSequence, limit, expectedSession)
            }
        }

        val roomView: tserver.api.room.PluginRoomView = this@SessionNotifications.roomView.lease(active)

        override fun close() {
            if (!serviceClosed.compareAndSet(false, true)) return
            (roomView as AutoCloseable).close()
            revokeOwner(owner)
            synchronized(lock) { services.remove(this) }
            sender.close()
        }
    }

    /** 关闭后不再注册或分发；已提交网络的内容不会被撤回。 */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        matchHistory.close()
        val open = synchronized(lock) {
            subscriptions.forEach { it.closed = true }
            subscriptions.clear()
            services.toList().also { services.clear() }
        }
        open.forEach {
            try { it.close() } catch (error: Exception) {
                logger.log(Level.WARNING, "关闭插件通知能力失败", error)
            }
        }
        currentScope = null
        online.clear()
        pendingRegistrations.clear()
        missedSamples.clear()
        callbackClosed.clear()
        roomView.close()
        presentation?.close()
        presentation = null
    }

    private companion object {
        const val RECONCILE_AFTER_SAMPLES = 3
        const val DEFAULT_MAX_SUBSCRIPTIONS = 64
        const val MAX_REMEMBERED = 128
    }
}
