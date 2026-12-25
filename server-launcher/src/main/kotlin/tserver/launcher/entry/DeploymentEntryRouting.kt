package tserver.launcher.entry

import tserver.room.*
import tserver.runtime.room.TransferCoordinator
import tserver.api.room.RoomEntryRouteState
import tserver.api.room.RoomEntryRoutingCapability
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
    private val transport: () -> ConnectionTransport?,
) : RoomEntryRoutingCapability {
    private val entries = mutableMapOf<ConnectionRef, TransferId>()
    /** 已直接跳转的连接及其结果；Unknown 保留原样，绝不重发。 */
    private val directed = mutableMapOf<ConnectionRef, RoomEntryRouteState>()

    override fun route(connection: ConnectionRef, pool: PoolId): RoomEntryRouteState {
        if (connection.room != room) return RoomEntryRouteState.Rejected(RoomFailure.STALE_ROOM)
        val sender = transport() ?: return RoomEntryRouteState.Rejected(RoomFailure.UNAVAILABLE)
        if (sender.connection(connection) == null) return RoomEntryRouteState.Rejected(RoomFailure.STALE_CONNECTION)
        val previous = state(connection)
        if (previous != RoomEntryRouteState.Idle && previous !is RoomEntryRouteState.Rejected) return previous
        entries[connection]?.let { id ->
            if (transfers.forget(id) !is RoomResult.Value) return RoomEntryRouteState.InFlight
            entries.remove(connection)
        }
        // Waiting for a directory candidate must not create durable failed transfers every few seconds.
        when (val current = availability(pool)) {
            PoolAvailability.Missing -> return RoomEntryRouteState.Rejected(RoomFailure.NOT_FOUND)
            PoolAvailability.InMatch -> return RoomEntryRouteState.Rejected(RoomFailure.UNAVAILABLE)
            PoolAvailability.Full -> return RoomEntryRouteState.Rejected(RoomFailure.FULL)
            PoolAvailability.Busy -> return RoomEntryRouteState.Rejected(RoomFailure.NOT_READY)
            PoolAvailability.Ready -> Unit
            is PoolAvailability.Direct -> return direct(connection, current.endpoint, sender)
        }
        val id = TransferId(UUID.randomUUID().toString())
        entries[connection] = id
        val request = TransferRequest(id, connection, RouteRequest(JoinTarget.Pool(PoolRef(cluster, pool)), compatibility),
            RequestBudget(Duration.ofSeconds(30)))
        val result = try {
            transfers.submit(request)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            return RoomEntryRouteState.Unknown
        }
        return when (result) {
            is RoomResult.Value -> state(connection)
            is RoomResult.Rejected -> { entries.remove(connection); RoomEntryRouteState.Rejected(result.reason) }
            RoomResult.Unknown -> RoomEntryRouteState.Unknown
        }
    }

    /** 对局中的直入不预留容量：房间按自身 `joinInMatch` 策略已开放直连，引擎决定是否接纳。 */
    private fun direct(connection: ConnectionRef, endpoint: RedirectEndpoint, sender: ConnectionTransport): RoomEntryRouteState {
        directed[connection] = RoomEntryRouteState.Unknown
        val submission = try {
            sender.redirect(connection, endpoint)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            RedirectSubmission.Unknown
        }
        val state = when (submission) {
            RedirectSubmission.Submitted -> RoomEntryRouteState.Redirected
            is RedirectSubmission.Rejected -> {
                directed.remove(connection)
                return RoomEntryRouteState.Rejected(submission.reason)
            }
            RedirectSubmission.Unknown -> RoomEntryRouteState.Unknown
        }
        directed[connection] = state
        return state
    }

    override fun state(connection: ConnectionRef): RoomEntryRouteState {
        if (connection.room != room) return RoomEntryRouteState.Rejected(RoomFailure.STALE_ROOM)
        directed[connection]?.let { return it }
        val id = entries[connection] ?: return RoomEntryRouteState.Idle
        val snapshot = transfers.find(id) ?: return RoomEntryRouteState.Unknown
        return when (snapshot.state) {
            TransferState.SELECTING, TransferState.RESERVING, TransferState.REDIRECTING, TransferState.AWAITING_ADMISSION -> RoomEntryRouteState.InFlight
            TransferState.ADMITTED, TransferState.REDIRECT_SUBMITTED -> RoomEntryRouteState.Redirected
            TransferState.REJECTED -> RoomEntryRouteState.Rejected(snapshot.failure)
            TransferState.UNKNOWN, TransferState.ABANDONED -> RoomEntryRouteState.Unknown
        }
    }

    override fun forget(connection: ConnectionRef) {
        val sender = transport() ?: return
        if (sender.connection(connection) == null || state(connection) is RoomEntryRouteState.Rejected) release(connection)
    }

    /** Called by the host even if a flow never polls or forgets a departed connection. */
    fun prune(live: Set<ConnectionRef>) {
        for (ref in (directed.keys + entries.keys) - live) release(ref)
    }

    private fun release(connection: ConnectionRef) {
        directed.remove(connection)
        entries.remove(connection)?.let(transfers::releaseWhenSettled)
    }
}
