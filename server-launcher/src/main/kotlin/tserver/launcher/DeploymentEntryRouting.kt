package tserver.launcher

import tserver.room.*
import tserver.runtime.room.TransferCoordinator
import tserver.runtime.room.entry.EntryRouteState
import tserver.runtime.room.entry.EntryRouting
import java.time.Duration
import java.util.UUID

/** 目录中某池当前的可用性；用于把"没有这个房号""对局中""满员"与"暂不可进"分开提示。 */
internal sealed interface PoolAvailability {
    data object Missing : PoolAvailability
    data object InMatch : PoolAvailability
    data object Full : PoolAvailability
    data object Busy : PoolAvailability
    data object Ready : PoolAvailability
    /** 对局中的房间已开启 `joinInMatch`：不经预留直接跳转，是否接纳由目标与官方引擎裁决。 */
    data class Direct(val endpoint: RedirectEndpoint) : PoolAvailability
}

internal class DeploymentEntryRouting(
    private val transfers: TransferCoordinator,
    private val room: RoomRef,
    private val cluster: ClusterId,
    private val compatibility: CompatibilityKey,
    private val availability: (PoolId) -> PoolAvailability,
    private val transport: () -> ConnectionTransport? = { null },
) : EntryRouting {
    private val entries = mutableMapOf<ConnectionRef, TransferId>()
    /** 已直接跳转的连接及其结果；Unknown 保留原样，绝不重发。 */
    private val directed = mutableMapOf<ConnectionRef, EntryRouteState>()

    override fun route(connection: ConnectionRef, pool: PoolId): EntryRouteState {
        require(connection.room == room)
        directed[connection]?.let { return it }
        val previous = state(connection)
        if (previous != EntryRouteState.Idle && previous !is EntryRouteState.Rejected) return previous
        entries[connection]?.let { id ->
            if (transfers.forget(id) !is RoomResult.Value) return EntryRouteState.InFlight
            entries.remove(connection)
        }
        // Waiting for a directory candidate must not create durable failed transfers every few seconds.
        when (val current = availability(pool)) {
            PoolAvailability.Missing -> return EntryRouteState.Rejected(RoomFailure.NOT_FOUND)
            PoolAvailability.InMatch -> return EntryRouteState.Rejected(RoomFailure.UNAVAILABLE)
            PoolAvailability.Full -> return EntryRouteState.Rejected(RoomFailure.FULL)
            PoolAvailability.Busy -> return EntryRouteState.Rejected(RoomFailure.NOT_READY)
            PoolAvailability.Ready -> Unit
            is PoolAvailability.Direct -> return direct(connection, current.endpoint)
        }
        val id = TransferId(UUID.randomUUID().toString())
        val result = transfers.submit(TransferRequest(id, connection,
            RouteRequest(JoinTarget.Pool(PoolRef(cluster, pool)), compatibility), RequestBudget(Duration.ofSeconds(30))))
        return when (result) {
            is RoomResult.Value -> { entries[connection] = id; state(connection) }
            is RoomResult.Rejected -> EntryRouteState.Rejected(result.reason)
            RoomResult.Unknown -> { entries[connection] = id; EntryRouteState.Unknown }
        }
    }

    /** 对局中的直入不预留容量：房间按自身 `joinInMatch` 策略已开放直连，引擎决定是否接纳。 */
    private fun direct(connection: ConnectionRef, endpoint: RedirectEndpoint): EntryRouteState {
        val sender = transport() ?: return EntryRouteState.Rejected(RoomFailure.UNAVAILABLE)
        val state = when (val submission = sender.redirect(connection, endpoint)) {
            RedirectSubmission.Submitted -> EntryRouteState.Admitted
            is RedirectSubmission.Rejected -> return EntryRouteState.Rejected(submission.reason)
            RedirectSubmission.Unknown -> EntryRouteState.Unknown
        }
        directed[connection] = state
        return state
    }

    override fun state(connection: ConnectionRef): EntryRouteState {
        directed[connection]?.let { return it }
        val id = entries[connection] ?: return EntryRouteState.Idle
        val snapshot = transfers.find(id) ?: return EntryRouteState.Unknown
        return when (snapshot.state) {
            TransferState.SELECTING, TransferState.RESERVING, TransferState.REDIRECTING, TransferState.AWAITING_ADMISSION -> EntryRouteState.InFlight
            TransferState.ADMITTED, TransferState.REDIRECT_SUBMITTED -> EntryRouteState.Admitted
            TransferState.REJECTED -> EntryRouteState.Rejected(snapshot.failure)
            TransferState.UNKNOWN, TransferState.ABANDONED -> EntryRouteState.Unknown
        }
    }

    override fun forget(connection: ConnectionRef) {
        directed.remove(connection)
        val id = entries.remove(connection) ?: return
        transfers.forget(id)
    }
}
