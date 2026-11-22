package tserver.plugins.entryflow

import tserver.api.io.IoResult
import tserver.api.room.*
import tserver.room.*
import java.time.Duration

internal class EntryFlowComponent(
    private val nanoTime: () -> Long = System::nanoTime,
) : RoomComponent {
    private var config: EntryFlowConfig? = null
    private var configurationRead: IoResult? = null

    fun configurationLoaded(result: IoResult) {
        configurationRead = result
    }

    private lateinit var routing: RoomEntryRoutingCapability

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
        routing = context.require(StandardRoomCapabilityContracts.ENTRY_ROUTING)
        connections = context.require(StandardRoomCapabilityContracts.CONNECTION)
        questions = context.require(StandardRoomCapabilityContracts.QUESTION)
    }

    override fun step() {
        val config = config ?: run {
            val result = configurationRead ?: return
            check(result is IoResult.Completed) { "Entry flow configuration read failed: ${result.javaClass.simpleName}" }
            EntryFlowConfig.parse(result.value).also {
                this.config = it
                configurationRead = null
            }
        }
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
            if (state == RoomEntryRouteState.Redirected) { session.done = true; continue }
            val transferring = state == RoomEntryRouteState.InFlight || state == RoomEntryRouteState.Unknown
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
            if (now - session.started >= MAX_WAIT_NANOS) {
                connections.disconnect(ref, RoomDisconnectReason.EXPIRED)
                session.done = true
                continue
            }
            val pool = session.pool
            if (pool == null) {
                ask(ref, session, "输入目标房间池名称；输入 cancel 退出。")
                continue
            }
            val canRoute = state == RoomEntryRouteState.Idle || state is RoomEntryRouteState.Rejected
            val due = !session.attempted || answered || now - session.nextAttempt >= 0
            val permitted = !session.waiting || config.strategy == EntryWaitStrategy.AUTO_REDIRECT || answered
            val updated = if (canRoute && due && permitted) {
                session.attempted = true
                session.nextAttempt = now + RETRY_INTERVAL_NANOS
                routing.route(ref, pool)
            } else state
            if (updated == RoomEntryRouteState.Redirected) { session.done = true; continue }
            session.waiting = session.waiting && updated !is RoomEntryRouteState.Rejected ||
                updated is RoomEntryRouteState.Rejected && updated.failure in WAITABLE
            if (session.waiting && session.ticket == null && updated != RoomEntryRouteState.InFlight && updated != RoomEntryRouteState.Unknown) {
                val failure = (updated as? RoomEntryRouteState.Rejected)?.failure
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
        when (val result = questions.ask(ref, RoomQuestionPrompt(text))) {
            is RoomQuestionSubmission.Asked -> session.ticket = result.ticket
            is RoomQuestionSubmission.Rejected -> if (result.reason == RoomQuestionFailure.STALE_CONNECTION || result.reason == RoomQuestionFailure.IDS_EXHAUSTED) session.done = true
        }
    }

    override fun close(context: RoomCleanupContext) {
        if (sessions.isEmpty()) return
        val cleanupQuestions = context.require(StandardRoomCapabilityContracts.QUESTION)
        val cleanupRouting = context.require(StandardRoomCapabilityContracts.ENTRY_ROUTING)
        sessions.forEach { (ref, session) ->
            session.ticket?.let(cleanupQuestions::withdraw)
            cleanupRouting.forget(ref)
        }
        sessions.clear()
    }

    companion object {
        private val RETRY_INTERVAL_NANOS = Duration.ofSeconds(3).toNanos()
        private val MAX_WAIT_NANOS = Duration.ofMinutes(30).toNanos()
        val DEFINITION = RoomComponentDefinition(
            RoomComponentId("tserver-entry-flow.flow"), emptySet(),
            setOf(StandardRoomCapabilityContracts.CONNECTION, StandardRoomCapabilityContracts.QUESTION,
                StandardRoomCapabilityContracts.ENTRY_ROUTING),
            admissionCritical = true,
        )
        private val WAITABLE = setOf(null, RoomFailure.NOT_READY, RoomFailure.NOT_FOUND, RoomFailure.FULL,
            RoomFailure.UNAVAILABLE, RoomFailure.INCOMPATIBLE, RoomFailure.STALE_ROOM, RoomFailure.EXPIRED)
    }
}
