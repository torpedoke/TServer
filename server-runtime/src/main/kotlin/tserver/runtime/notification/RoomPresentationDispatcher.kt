package tserver.runtime.notification

import tserver.api.*
import tserver.api.presentation.*
import tserver.game.MessageAppearance
import tserver.runtime.GameSession
import tserver.runtime.message.*

/** Only semantic notices enter this bounded queue. Chat, replies and UI requests never do. */
internal class RoomPresentationDispatcher(
    private val session: GameSession, messages: SessionMessages,
    var runtime: RoomPresentationRuntime,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private class Pending(val notice: PresentationNotice, val enqueuedAt: Long) {
        var output: PresentationOutput? = null
        var source: RoomPresentationRuntime? = null
        var publication: Any? = null
        var providerOutput = false
    }
    private val owner = Thread.currentThread()
    private val welcomeSender = messages.sender("core-presentation-welcome", MessageGrants(direct = true), MessageLane.CORE)
    private val lifecycleSender = messages.sender("core-presentation-lifecycle", MessageGrants(broadcast = true), MessageLane.CORE)
    private val pending = ArrayDeque<Pending>()
    private val finishedReturns = LinkedHashSet<Pair<Long, ReturnPresentationState>>()
    var legacyReturnClaimed = false
    var overflowCount: Long = 0
        private set
    private var draining = false
    private var inFlight = 0
    private var inFlightWelcomes = 0

    fun enqueue(event: RoomEvent) {
        val notice = when (event) {
            is RoomEvent.PlayerJoined -> PresentationNotice.Welcome(event.scope, event.player, event.reconnected)
            is RoomEvent.ReturnStarted -> PresentationNotice.ReturnToLobby(event.scope, event.operationId, ReturnPresentationState.STARTED, event.delaySeconds)
            is RoomEvent.ReturnedToLobby -> PresentationNotice.ReturnToLobby(event.scope, event.operationId, ReturnPresentationState.COMPLETED)
            is RoomEvent.ReturnFailed -> PresentationNotice.ReturnToLobby(event.scope, event.operationId, ReturnPresentationState.FAILED, failure = event.reason)
            else -> null
        }
        if (notice != null) enqueue(notice)
    }

    private fun returnKey(notice: PresentationNotice) = (notice as? PresentationNotice.ReturnToLobby)?.let { it.operationId to it.state }

    fun enqueue(notice: PresentationNotice) {
        check(Thread.currentThread() === owner)
        // The pre-slot host had no welcome output. Omission keeps legacy event renderers unchanged.
        if (notice.slot == PresentationSlot.WELCOME && runtime.selection.welcome == null) return
        val key = returnKey(notice)
        if (key != null && (key in finishedReturns || pending.any { returnKey(it.notice) == key })) return
        // Countdown supersedes older unsent countdowns for this operation, never lifecycle outcomes.
        if (notice is PresentationNotice.LifecycleCountdown) pending.removeAll { queued ->
            val previous = queued.notice as? PresentationNotice.LifecycleCountdown
            previous?.operationId == notice.operationId && previous.scope == notice.scope
        }
        if (pending.size + inFlight >= 128 || (notice.slot == PresentationSlot.WELCOME && pending.count { it.notice.slot == PresentationSlot.WELCOME } + inFlightWelcomes >= 96)) {
            overflowCount++; runtime.recordHostOutcome(notice.slot, PresentationFallback.QUEUE_FULL); return
        }
        pending.addLast(Pending(notice, nanoTime()))
    }

    /** Retry only unaccepted messages; provider output is cached for its exact publication. */
    fun drain(maxNotices: Int = 64): Int {
        check(Thread.currentThread() === owner && !draining)
        require(maxNotices > 0)
        val batch = pending.sortedBy { if (it.notice.slot == PresentationSlot.WELCOME) 1 else 0 }.take(maxNotices)
        batch.forEach { pending.remove(it) }
        draining = true
        inFlight = batch.size
        inFlightWelcomes = batch.count { it.notice.slot == PresentationSlot.WELCOME }
        try {
            batch.forEach { queued ->
                val consumed = send(queued)
                inFlight--
                if (queued.notice.slot == PresentationSlot.WELCOME) inFlightWelcomes--
                if (consumed) {
                    returnKey(queued.notice)?.let { key ->
                        finishedReturns.add(key)
                        while (finishedReturns.size > 128) finishedReturns.remove(finishedReturns.first())
                    }
                } else pending.addLast(queued)
            }
        } finally { draining = false; inFlight = 0; inFlightWelcomes = 0 }
        return batch.size
    }

    /** true means consumed (accepted or permanently invalid); false retains a bounded retry. */
    private fun send(queued: Pending): Boolean {
        val notice = queued.notice
        if (nanoTime() - queued.enqueuedAt >= 30_000_000_000L) {
            runtime.recordHostOutcome(notice.slot, PresentationFallback.SEND_REJECTED); return true
        }
        if (notice.slot == PresentationSlot.RETURN_TO_LOBBY && legacyReturnClaimed && runtime.selection.returnToLobby == null) return true
        if (notice.slot == PresentationSlot.WELCOME && runtime.selection.welcome == null) return true
        val room = try { session.messageSnapshot() } catch (_: Exception) { null } ?: return false
        val scope = MessageScope(room.sessionId.value, room.instanceId, room.generation.value,
            when (room.phase) { tserver.game.EnginePhase.LOBBY -> RoomPhase.LOBBY; tserver.game.EnginePhase.IN_MATCH -> RoomPhase.IN_MATCH; else -> return true })
        if (scope != notice.scope) {
            runtime.recordHostOutcome(notice.slot, PresentationFallback.STALE_SCOPE); return true
        }
        val target = (notice as? PresentationNotice.Welcome)?.player?.target
        val connection = target?.let { value -> room.recipients.firstOrNull {
            it.sessionId.value == value.sessionId && it.instanceId == value.instanceId && it.player.value == value.playerId
        } ?: return true }
        val currentPublication = runtime.publication(notice.slot)
        if (queued.output == null || queued.source !== runtime || queued.publication !== currentPublication) {
            val fallback = default(notice)
            queued.output = runtime.present(notice, fallback)
            queued.providerOutput = queued.output !== fallback
            queued.source = runtime
            queued.publication = runtime.publication(notice.slot)
        }
        val audience = connection?.let { MessageAudience.Direct(it) } ?: MessageAudience.Broadcast
        val sender = if (connection == null) lifecycleSender else welcomeSender
        fun submit(output: PresentationOutput): MessageSubmission {
            val appearance = if (output.color == MessageColor.DEFAULT) MessageAppearance.ServerLabel()
                else MessageAppearance.ServerLabel(tserver.game.ChatColor.valueOf(output.color.name))
            return sender.submit(MessageRequest(output.text, audience, appearance, MessageLifetime.Stage(scope)))
        }
        var result = submit(requireNotNull(queued.output))
        if (result is MessageSubmission.Rejected && result.reason == MessageFailure.INVALID_CONTENT) {
            if (queued.providerOutput) runtime.rejectOutput(notice.slot, queued.publication)
            // Host defaults can contain client supplied names; never blame a declining provider.
            queued.output = if (notice is PresentationNotice.Welcome)
                PresentationOutput(if (notice.scope.phase == RoomPhase.LOBBY) "欢迎加入战役室。" else "欢迎接入正在进行的对局。")
                else default(notice)
            queued.providerOutput = false
            queued.publication = runtime.publication(notice.slot)
            result = submit(requireNotNull(queued.output))
        }
        if (result is MessageSubmission.Accepted) return true
        val failure = (result as MessageSubmission.Rejected).reason
        runtime.recordHostOutcome(notice.slot, PresentationFallback.SEND_REJECTED)
        return failure != MessageFailure.QUEUE_FULL && failure != MessageFailure.RATE_LIMITED
    }

    private fun default(notice: PresentationNotice): PresentationOutput = PresentationOutput(when (notice) {
        is PresentationNotice.Welcome -> if (notice.scope.phase == RoomPhase.LOBBY) "欢迎 ${notice.player.name} 加入战役室。" else "欢迎接入正在进行的对局。"
        is PresentationNotice.LifecycleCountdown -> {
            val action = when (notice.action) {
                LifecyclePresentationAction.RETURN_TO_LOBBY -> "返回战役室"
                LifecyclePresentationAction.CLOSE_ROOM -> "关闭房间"
                LifecyclePresentationAction.RESTART_ROOM -> "关闭并重新开放房间，请稍后重新连接"
            }
            "${notice.remainingSeconds} 秒后将$action。"
        }
        is PresentationNotice.ReturnToLobby -> when (notice.state) {
            ReturnPresentationState.STARTED -> "${notice.delaySeconds ?: 0} 秒后返回战役室。"
            ReturnPresentationState.COMPLETED -> "已返回战役室。"
            ReturnPresentationState.FAILED -> "返回战役室未完成，请查看服务端状态。"
        }
    })

    override fun close() { pending.clear(); finishedReturns.clear(); welcomeSender.close(); lifecycleSender.close() }
}
