package tserver.runtime.room.entry

import tserver.api.room.*
import tserver.room.*
import java.time.Duration

enum class EntryWaitStrategy { AUTO_REDIRECT, ANSWER_THEN_RECHECK }

data class EntryFlowConfig(
    val defaultPool: PoolId?,
    val strategy: EntryWaitStrategy = EntryWaitStrategy.AUTO_REDIRECT,
    val retryInterval: Duration = Duration.ofSeconds(3),
    val maxWait: Duration = Duration.ofMinutes(30),
    val limits: RoomAnswerLimits = RoomAnswerLimits(),
) {
    init { require(!retryInterval.isNegative && !retryInterval.isZero && !maxWait.isNegative && !maxWait.isZero) }
}

class EntryFlowComponent(
    private val config: EntryFlowConfig,
    private val routing: EntryRouting,
    private val nanoTime: () -> Long = System::nanoTime,
) : RoomComponent {
    private class Session(val started: Long, var pool: PoolId?) {
        var ticket: RoomQuestionTicket? = null
        var waiting = false
        var nextAttempt = 0L
        var attempted = false
        var done = false
    }

    private lateinit var connections: RoomConnectionCapability
    private lateinit var questions: RoomQuestionCapability
    private val sessions = linkedMapOf<ConnectionRef, Session>()

    override fun start(context: RoomComponentContext) {
        connections = context.require(StandardRoomCapabilityContracts.CONNECTION)
        questions = context.require(StandardRoomCapabilityContracts.QUESTION)
    }

    override fun step() {
        val live = connections.connections() ?: return
        val current = live.toSet()
        sessions.keys.toList().filter { it !in current }.forEach { ref ->
            sessions.remove(ref)?.ticket?.let(questions::withdraw)
            routing.forget(ref)
        }
        val now = nanoTime()
        for (ref in live) {
            val session = sessions.getOrPut(ref) { Session(now, config.defaultPool) }
            if (session.done) continue
            val state = routing.state(ref)
            if (state == EntryRouteState.Admitted) { session.done = true; continue }
            val transferring = state == EntryRouteState.InFlight || state == EntryRouteState.Unknown
            var answered = false
            session.ticket?.let { ticket ->
                when (val result = questions.poll(ticket)) {
                    RoomQuestionState.Pending -> Unit
                    is RoomQuestionState.Closed -> session.ticket = null
                    is RoomQuestionState.Answered -> {
                        session.ticket = null
                        val text = result.text.trim()
                        if (text.equals("cancel", ignoreCase = true) && !transferring) {
                            connections.disconnect(ref, RoomDisconnectReason.CANCELLED)
                            session.done = true
                        } else if (session.pool == null) {
                            session.pool = try { PoolId(text) } catch (_: IllegalArgumentException) { null }
                        } else if (!transferring) {
                            // 等待期间允许换房号：合法且不同则切换并立刻重试，不能只当作刷新。
                            val candidate = try { PoolId(text) } catch (_: IllegalArgumentException) { null }
                            if (candidate != null && candidate != session.pool) {
                                session.pool = candidate
                                session.attempted = false
                                session.waiting = false
                                session.nextAttempt = 0L
                            }
                            answered = true
                        }
                    }
                }
            }
            if (session.done) continue
            if (transferring) continue
            if (now - session.started >= config.maxWait.toNanos()) {
                connections.disconnect(ref, RoomDisconnectReason.EXPIRED)
                session.done = true
                continue
            }
            val pool = session.pool
            if (pool == null) {
                ask(ref, session, "输入目标房间池名称；输入 cancel 退出。")
                continue
            }
            val canRoute = state == EntryRouteState.Idle || state is EntryRouteState.Rejected
            val due = !session.attempted || answered || now - session.nextAttempt >= 0
            val permitted = !session.waiting || config.strategy == EntryWaitStrategy.AUTO_REDIRECT || answered
            val updated = if (canRoute && due && permitted) {
                session.attempted = true
                session.nextAttempt = now + config.retryInterval.toNanos()
                routing.route(ref, pool)
            } else state
            if (updated == EntryRouteState.Admitted) { session.done = true; continue }
            session.waiting = session.waiting && updated !is EntryRouteState.Rejected ||
                updated is EntryRouteState.Rejected && updated.failure in WAITABLE
            if (session.waiting && session.ticket == null && updated != EntryRouteState.InFlight && updated != EntryRouteState.Unknown) {
                val failure = (updated as? EntryRouteState.Rejected)?.failure
                val poolName = session.pool?.value
                val retry = if (config.strategy == EntryWaitStrategy.AUTO_REDIRECT) "本局结束后会自动跳转。" else "本局结束后提交任意内容重试。"
                val text = when {
                    failure == RoomFailure.NOT_FOUND -> "没有 $poolName 号房间。输入其他房间号切换，输入 cancel 退出。"
                    failure == RoomFailure.UNAVAILABLE -> "$poolName 号房间正在对局中，${retry}输入其他房间号切换，输入 cancel 退出。"
                    failure == RoomFailure.FULL -> "$poolName 号房间已满。输入其他房间号切换，输入 cancel 退出。"
                    config.strategy == EntryWaitStrategy.AUTO_REDIRECT ->
                        "当前没有可加入的房间或服务暂不可用，正在自动等待。输入其他房间号切换，输入 cancel 退出。"
                    else -> "当前没有可加入的房间或服务暂不可用。提交任意内容检查是否有空位，输入其他房间号切换，输入 cancel 退出。"
                }
                ask(ref, session, text)
            }
        }
    }

    private fun ask(ref: ConnectionRef, session: Session, text: String) {
        if (session.ticket != null) return
        when (val result = questions.ask(ref, RoomQuestionPrompt(text, config.limits))) {
            is RoomQuestionSubmission.Asked -> session.ticket = result.ticket
            is RoomQuestionSubmission.Rejected -> if (result.reason == RoomQuestionFailure.STALE_CONNECTION || result.reason == RoomQuestionFailure.IDS_EXHAUSTED) session.done = true
        }
    }

    override fun close(context: RoomCleanupContext) {
        if (sessions.isEmpty()) return
        val cleanupQuestions = context.require(StandardRoomCapabilityContracts.QUESTION)
        sessions.forEach { (ref, session) ->
            session.ticket?.let(cleanupQuestions::withdraw)
            routing.forget(ref)
        }
        sessions.clear()
    }

    companion object {
        val DEFINITION = RoomComponentDefinition(
            StandardRoomComponents.ENTRY_FLOW, emptySet(),
            setOf(StandardRoomCapabilityContracts.CONNECTION, StandardRoomCapabilityContracts.QUESTION),
        )
        private val WAITABLE = setOf(null, RoomFailure.NOT_READY, RoomFailure.NOT_FOUND, RoomFailure.FULL,
            RoomFailure.UNAVAILABLE, RoomFailure.INCOMPATIBLE, RoomFailure.STALE_ROOM, RoomFailure.EXPIRED)
    }
}
