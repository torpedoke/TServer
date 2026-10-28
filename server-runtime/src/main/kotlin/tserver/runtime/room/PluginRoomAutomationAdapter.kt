package tserver.runtime.room

import tserver.api.*
import tserver.game.EnginePhase
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.runtime.GameSession
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.Collections
import java.util.logging.Level
import java.util.logging.Logger

/** 一份插件租约一个实例；只在会话线程借出观察和开局能力。 */
internal class PluginRoomAutomationAdapter(
    private val session: GameSession,
    private val active: () -> Boolean,
) : PluginRoomAutomation, AutoCloseable {
    private val ownerThread = Thread.currentThread()
    private var listener: RoomAutomationListener? = null
    private var current: AutomationSnapshot? = null
    private var submitted: MessageScope? = null
    private var closed = false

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
            }
            registrationClosed = true
        }
    }

    fun observe(snapshot: MatchSnapshot) {
        check(Thread.currentThread() === ownerThread)
        if (closed || !active()) return
        val callback = listener ?: return
        val fact = sample(snapshot) ?: return
        if (submitted != fact.scope) submitted = null
        current = fact
        try {
            callback.observe(fact)
        } catch (error: Throwable) {
            rethrowFatalPluginError(error)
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

    private fun sample(snapshot: MatchSnapshot): AutomationSnapshot? {
        val report = session.report()
        val room = session.messageSnapshot() ?: return null
        if (snapshot.sessionId != report.sessionId || snapshot.generation != report.generation ||
            room.sessionId != report.sessionId || room.generation != report.generation || room.phase != report.phase) return null
        val phase = when (report.phase) {
            EnginePhase.LOBBY -> RoomPhase.LOBBY
            EnginePhase.IN_MATCH -> RoomPhase.IN_MATCH
            else -> return null
        }
        val players = snapshot.players.filter { it.generation == report.generation }.map {
            AutomationPlayer(it.id.value, it.slot, it.connected, it.remoteHuman, it.ai, it.spectator)
        }.sortedBy { it.id }
        return AutomationSnapshot(MessageScope(report.sessionId.value, room.instanceId, report.generation.value, phase),
            Collections.unmodifiableList(players))
    }

    override fun close() {
        closed = true
        listener = null
        current = null
    }
}
