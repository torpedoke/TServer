package tserver.headless.official115

import tserver.game.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.logging.Logger

/** One instance owns the four bounded request lanes, shared receipt ledger and rejection notices.
 * Authenticated identity/scope creation, connections and lifecycle remain the adapter's responsibility.
 * Receipt operations lock only the existing ledger; notifications never run under that lock.
 */
internal class Official115RoomInputInbox {
    private val log = Logger.getLogger(Official115Adapter::class.java.name)
    private val ledger = RoomRequestReceiptLedger()
    private val startRequests = TrackedRoomRequestQueue<ControllerStartRequest>(32, RoomRequestKind.START,
        ledger, { it.generation }, { RoomActor.Player(it.actor) })
    private val lobbyRequests = TrackedRoomRequestQueue<LobbyRequest>(32, RoomRequestKind.LOBBY,
        ledger, { it.generation }, { it.actor })
    private val kickRequests = TrackedRoomRequestQueue<PlayerKickRequest>(32, RoomRequestKind.KICK,
        ledger, { it.generation }, { it.actor })
    private val textCommands = TrackedRoomRequestQueue<tserver.game.PlayerTextCommand>(64, RoomRequestKind.TEXT,
        ledger, { it.generation }, { RoomActor.Player(it.player) }, perActorCapacity = 8)
    // Callback rejection notices are bounded and delivered on the orchestration thread, never
    // by waiting for the game thread while an official network/identity lock is held.
    private data class RequestRejectionNotice(val target: MessageConnectionRef, val code: String? = null, val explanation: String? = null)
    private val requestRejectionNotices = ArrayBlockingQueue<RequestRejectionNotice>(64)
    private val droppedRequestRejectionNotices = java.util.concurrent.atomic.AtomicLong()

    fun offer(request: ControllerStartRequest, target: MessageConnectionRef): RoomRequestOfferResult = offer(startRequests, request, target)
    fun offer(request: LobbyRequest, target: MessageConnectionRef): RoomRequestOfferResult = offer(lobbyRequests, request, target)
    fun offer(request: PlayerKickRequest, target: MessageConnectionRef): RoomRequestOfferResult = offer(kickRequests, request, target)
    fun offer(request: PlayerTextCommand, target: MessageConnectionRef): RoomRequestOfferResult = offer(textCommands, request, target)

    private fun <T : Any> offer(queue: TrackedRoomRequestQueue<T>, request: T, target: MessageConnectionRef): RoomRequestOfferResult {
        val offered = queue.offer(request, target)
        if (!offered.accepted) reject(target)
        return offered
    }

    fun drainStarts(): List<ControllerStartRequest> = startRequests.drain()
    fun drainLobby(): List<LobbyRequest> = lobbyRequests.drain()
    fun drainKicks(): List<PlayerKickRequest> = kickRequests.drain()
    fun drainText(): List<PlayerTextCommand> = textCommands.drain()
    fun complete(request: ControllerStartRequest, result: RoomRequestResult): RoomRequestReceipt? = startRequests.complete(request, result)
    fun complete(request: LobbyRequest, result: RoomRequestResult): RoomRequestReceipt? = lobbyRequests.complete(request, result)
    fun complete(request: PlayerKickRequest, result: RoomRequestResult): RoomRequestReceipt? = kickRequests.complete(request, result)
    fun complete(request: PlayerTextCommand, result: RoomRequestResult): RoomRequestReceipt? = textCommands.complete(request, result)
    fun receipt(id: RoomRequestId): RoomRequestReceipt? = ledger.query(id)
    fun receipts(): List<RoomRequestReceipt> = ledger.history()
    fun stats(): RoomRequestReceiptStats = ledger.stats().copy(rejectionNoticeGaps = droppedRequestRejectionNotices.get())

    fun reject(target: MessageConnectionRef, code: String? = null, explanation: String? = null) {
        if (!requestRejectionNotices.offer(RequestRejectionNotice(target, code, explanation))) {
            val dropped = droppedRequestRejectionNotices.updateAndGet { if (it == Long.MAX_VALUE) it else it + 1 }
            if (dropped == 1L) log.warning("Room request rejection notice queue full; receipts/counters remain queryable")
        }
    }

    fun dispatchNotifications(send: (MessageConnectionRef, ChatFrame) -> ChatSendResult) {
        repeat(16) {
            val notice = requestRejectionNotices.poll() ?: return
            try {
                val text = notice.explanation ?: notice.code?.let { "Request rejected: $it" }
                    ?: "Request rejected: room request capacity is unavailable. Please retry later."
                val sent = send(notice.target, ChatFrame(text))
                if (sent is ChatSendResult.Rejected) {
                    droppedRequestRejectionNotices.updateAndGet { if (it == Long.MAX_VALUE) it else it + 1 }
                }
            } catch (error: Exception) {
                if (error is InterruptedException) Thread.currentThread().interrupt()
                droppedRequestRejectionNotices.updateAndGet { if (it == Long.MAX_VALUE) it else it + 1 }
                log.warning("Room request rejection notice failed: ${error.javaClass.name}")
            }
        }
    }

    fun invalidateScope(currentGeneration: MatchGeneration? = null) {
        synchronized(ledger) {
            startRequests.invalidateScope(currentGeneration)
            lobbyRequests.invalidateScope(currentGeneration)
            kickRequests.invalidateScope(currentGeneration)
            textCommands.invalidateScope(currentGeneration)
        }
    }

    fun close() {
        synchronized(ledger) {
            startRequests.close()
            lobbyRequests.close()
            kickRequests.close()
            textCommands.close()
        }
    }

    fun invalidateConnection(target: MessageConnectionRef) {
        synchronized(ledger) {
            startRequests.invalidateConnection(target)
            lobbyRequests.invalidateConnection(target)
            kickRequests.invalidateConnection(target)
            textCommands.invalidateConnection(target)
        }
    }

}
