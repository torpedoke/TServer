package tserver.runtime.room

import tserver.api.*
import tserver.game.EnginePhase
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.runtime.GameSession
import tserver.runtime.application.RoomLifecycleModeRegistry
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.Collections
import java.util.logging.Level
import java.util.logging.Logger

/** 一份插件租约一个实例；只在会话线程借出观察和开局能力。 */
internal class PluginRoomAutomationAdapter(
    private val owner: String,
    private val session: GameSession,
    private val lifecycleModes: RoomLifecycleModeRegistry,
    private val active: () -> Boolean,
) : PluginRoomAutomation, AutoCloseable {
    constructor(session: GameSession, active: () -> Boolean) :
        this("test-plugin", session, RoomLifecycleModeRegistry(), active)

    private val ownerThread = Thread.currentThread()
    private var listener: RoomAutomationListener? = null
    private var current: AutomationSnapshot? = null
    private var submitted: MessageScope? = null
    private var deferredReturnScope: MessageScope? = null
    private var closed = false
    // 仅保存已经在当前对局确认过的实例标识；不缓存名册或消息收件人。
    private var confirmedMatchScope: MessageScope? = null
    private var messageFailureReported = false
    private val lifecycleModeRegistrations = mutableListOf<Registration>()
    private val logger = Logger.getLogger(javaClass.name)

    override fun subscribe(listener: RoomAutomationListener): Registration {
        check(Thread.currentThread() === ownerThread && active() && !closed) { "房间自动化租约无效" }
        check(this.listener == null) { "每个插件最多一个房间观察者" }
        this.listener = listener
        var registrationClosed = false
        return Registration {
            check(Thread.currentThread() === ownerThread) { "必须在宿主线程撤销观察" }
            if (!registrationClosed && this.listener === listener) {
                this.listener = null
                current = null
                deferredReturnScope = null
            }
            registrationClosed = true
        }
    }

    fun observe(snapshot: MatchSnapshot, confirmedScope: MessageScope? = null) {
        check(Thread.currentThread() === ownerThread)
        if (closed || !active()) return
        val callback = listener ?: return
        val fact = try {
            sample(snapshot, confirmedScope)
        } catch (error: Exception) {
            // 生命周期报告不可读时不借出操作能力，也不影响其他插件的房间回调。
            logger.log(Level.WARNING, "房间自动化采样失败", error)
            null
        } ?: return
        if (submitted != fact.scope) submitted = null
        current = fact
        val previousDeferral = deferredReturnScope?.takeIf { it == fact.scope }
        deferredReturnScope = null
        try {
            callback.observe(fact)
        } catch (error: Throwable) {
            rethrowFatalPluginError(error)
            if (deferredReturnScope == null) deferredReturnScope = previousDeferral
            Logger.getLogger(javaClass.name).log(Level.WARNING, "房间自动化观察失败", error)
        } finally {
            current = null
        }
    }

    override fun requestStart(snapshot: AutomationSnapshot): RoomStartResult {
        if (Thread.currentThread() !== ownerThread || closed || !active() || current !== snapshot) {
            return RoomStartResult.STALE
        }
        if (snapshot.scope.phase != RoomPhase.LOBBY) return RoomStartResult.WRONG_PHASE
        if (submitted == snapshot.scope) return RoomStartResult.STALE
        // 观察期间其他插件/官方请求可能修改名册；执行前重新采样，不能用旧人数开局。
        val fresh = sample(session.snapshot()) ?: return RoomStartResult.STALE
        if (fresh != snapshot) return RoomStartResult.STALE
        return when (val result = session.startMatch()) {
            OperationResult.Accepted -> {
                submitted = snapshot.scope
                RoomStartResult.ACCEPTED
            }
            is OperationResult.Rejected -> when (result.reason) {
                RejectReason.STALE_GENERATION, RejectReason.DESTROYED -> RoomStartResult.STALE
                RejectReason.INVALID_STATE -> RoomStartResult.WRONG_PHASE
                RejectReason.UNSUPPORTED -> RoomStartResult.UNAVAILABLE
                else -> RoomStartResult.FAILED
            }
        }
    }

    override fun registerLifecycleMode(mode: RoomLifecycleModeDefinition): Registration {
        check(Thread.currentThread() === ownerThread && active() && !closed) { "房间自动化租约无效" }
        val registration = lifecycleModes.register(owner, active, mode)
        lateinit var tracked: Registration
        tracked = Registration {
            synchronized(lifecycleModeRegistrations) {
                registration.close()
                lifecycleModeRegistrations.remove(tracked)
            }
        }
        synchronized(lifecycleModeRegistrations) { lifecycleModeRegistrations += tracked }
        return tracked
    }

    override fun deferAutomaticReturn(snapshot: AutomationSnapshot): Boolean {
        if (Thread.currentThread() !== ownerThread || closed || !active() || current !== snapshot ||
            snapshot.scope.phase != RoomPhase.IN_MATCH) return false
        val report = session.report()
        if (report.phase != EnginePhase.IN_MATCH || report.sessionId.value != snapshot.scope.sessionId ||
            report.generation.value != snapshot.scope.generation) return false
        deferredReturnScope = snapshot.scope
        return true
    }

    internal fun isAutomaticReturnDeferred(snapshot: MatchSnapshot): Boolean =
        !closed && active() && listener != null && deferredReturnScope?.let {
            it.sessionId == snapshot.sessionId.value && it.generation == snapshot.generation.value
        } == true

    override fun requestReturnToLobby(snapshot: AutomationSnapshot, delaySeconds: Int): RoomReturnResult {
        if (Thread.currentThread() !== ownerThread || closed || !active() || current !== snapshot) {
            return RoomReturnResult.STALE
        }
        if (snapshot.scope.phase != RoomPhase.IN_MATCH) return RoomReturnResult.WRONG_PHASE
        // 同一请求的重复提交由 SessionLifecycle 幂等吸收；这里不再另存一份去重状态，
        // 否则失败后同一代次将永久无法重试。
        return when (val result = session.requestReturnToLobby(
            tserver.game.RoomActor.Server,
            tserver.game.MatchGeneration(snapshot.scope.generation),
            delaySeconds,
        )) {
            OperationResult.Accepted -> RoomReturnResult.ACCEPTED
            is OperationResult.Rejected -> when (result.reason) {
                // 与 RoomActions 的映射保持一致：INVALID_STATE 也可能表示已有结束操作在忙。
                RejectReason.STALE_GENERATION -> RoomReturnResult.STALE
                RejectReason.INVALID_STATE, RejectReason.DESTROYED -> RoomReturnResult.WRONG_PHASE
                RejectReason.UNSUPPORTED -> RoomReturnResult.UNAVAILABLE
                RejectReason.INVALID_ARGUMENT -> RoomReturnResult.INVALID_ARGUMENT
                RejectReason.NOT_AUTHORIZED -> RoomReturnResult.NOT_ALLOWED
                else -> RoomReturnResult.FAILED
            }
        }
    }

    override fun requestControllerTransfer(snapshot: AutomationSnapshot, playerId: String): RoomHostTransferResult {
        if (Thread.currentThread() !== ownerThread || closed || !active() || current !== snapshot) {
            return RoomHostTransferResult.STALE
        }
        if (snapshot.scope.phase != RoomPhase.LOBBY) return RoomHostTransferResult.WRONG_PHASE
        // transferControllerTo 重新采样并校验阶段、代次与目标在线状态，不使用旧快照。
        return when (val result = session.transferControllerTo(tserver.game.PlayerId(playerId))) {
            OperationResult.Accepted -> RoomHostTransferResult.ACCEPTED
            is OperationResult.Rejected -> when (result.reason) {
                RejectReason.STALE_GENERATION, RejectReason.DESTROYED -> RoomHostTransferResult.STALE
                RejectReason.INVALID_STATE -> RoomHostTransferResult.WRONG_PHASE
                RejectReason.NOT_AUTHORIZED -> RoomHostTransferResult.NOT_ALLOWED
                RejectReason.UNSUPPORTED -> RoomHostTransferResult.UNSUPPORTED
                else -> RoomHostTransferResult.FAILED
            }
        }
    }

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
        return AutomationSnapshot(scope, Collections.unmodifiableList(players), snapshot.controller?.value)
    }

    override fun close() {
        closed = true
        val registrations = synchronized(lifecycleModeRegistrations) { lifecycleModeRegistrations.toList().asReversed() }
        registrations.forEach {
            try {
                it.close()
            } catch (error: Throwable) {
                rethrowFatalPluginError(error)
                logger.log(Level.WARNING, "生命周期模式注册清理失败", error)
            }
        }
        synchronized(lifecycleModeRegistrations) { lifecycleModeRegistrations.clear() }
        listener = null
        current = null
        deferredReturnScope = null
        confirmedMatchScope = null
    }
}
