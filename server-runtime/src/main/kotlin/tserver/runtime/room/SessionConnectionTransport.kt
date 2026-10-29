package tserver.runtime.room

import tserver.game.*
import tserver.room.*
import tserver.runtime.GameSession
import java.util.UUID

/** 将既有消息连接映射成独立房间连接身份；不以槽位、昵称或可跨房伪造的 PlayerId 寻址。 */
class SessionConnectionTransport(private val room: RoomRef, private val session: GameSession) : ConnectionTransport {
    private val thread = RoomThread()
    private val ids = mutableMapOf<MessageConnectionRef, ConnectionId>()
    override val capabilities: Set<RoomCapability> get() = setOf(RoomCapability.DIRECT_MESSAGE) +
        if (session.supportsConnectionRedirect()) setOf(RoomCapability.REDIRECT) else emptySet()

    override fun snapshot(): List<ConnectionState>? {
        thread.check()
        val snapshot = refresh() ?: return null
        val phase = when (snapshot.phase) {
            EnginePhase.LOBBY -> GamePhase.LOBBY
            EnginePhase.IN_MATCH -> GamePhase.IN_MATCH
            else -> return null
        }
        return snapshot.recipients.map { ConnectionState(ConnectionRef(room, ids.getValue(it)), RoomRole.GAME, phase) }
    }

    override fun connection(ref: ConnectionRef): ConnectionState? =
        if (ref.room != room) null else snapshot()?.firstOrNull { it.ref == ref }

    fun connectionForPlayer(player: PlayerId): ConnectionRef? {
        thread.check()
        if (refresh() == null) return null
        return ids.entries.singleOrNull { it.key.player == player }?.let { ConnectionRef(room, it.value) }
    }

    override fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission {
        thread.check()
        val target = resolve(ref) ?: return RedirectSubmission.Rejected(RoomFailure.STALE_CONNECTION)
        return session.redirectConnection(ConnectionRedirectRequest(target, endpoint))
    }

    override fun message(ref: ConnectionRef, text: String): RoomResult<Unit> {
        thread.check()
        val target = resolve(ref) ?: return RoomResult.Rejected(RoomFailure.STALE_CONNECTION)
        return when (val result = session.sendMessage(target, ChatFrame(text))) {
            ChatSendResult.Submitted -> RoomResult.Value(Unit)
            is ChatSendResult.Rejected -> RoomResult.Rejected(when (result.reason) {
                ChatSendFailure.NOT_READY -> RoomFailure.NOT_READY
                ChatSendFailure.STALE_TARGET -> RoomFailure.STALE_CONNECTION
                ChatSendFailure.INVALID_CONTENT -> RoomFailure.INVALID_ARGUMENT
                ChatSendFailure.UNSUPPORTED -> RoomFailure.UNSUPPORTED
                ChatSendFailure.ENGINE_FAILURE -> RoomFailure.FAILED
            })
        }
    }

    private fun resolve(ref: ConnectionRef): MessageConnectionRef? {
        if (ref.room != room || refresh() == null) return null
        return ids.entries.firstOrNull { it.value == ref.id }?.key
    }

    private fun refresh(): MessageRoomSnapshot? {
        val snapshot = session.messageSnapshot()
        if (snapshot == null) { ids.clear(); return null }
        ids.keys.retainAll(snapshot.recipients.toSet())
        snapshot.recipients.forEach { ids.getOrPut(it) { ConnectionId(UUID.randomUUID().toString()) } }
        return snapshot
    }
}
