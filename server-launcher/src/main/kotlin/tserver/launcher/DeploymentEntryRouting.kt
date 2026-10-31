package tserver.launcher

import tserver.room.*
import tserver.runtime.room.TransferCoordinator
import tserver.runtime.room.entry.EntryRouteState
import tserver.runtime.room.entry.EntryRouting
import java.time.Duration
import java.util.UUID

internal class DeploymentEntryRouting(
    private val transfers: TransferCoordinator,
    private val room: RoomRef,
    private val cluster: ClusterId,
    private val compatibility: CompatibilityKey,
    private val available: (PoolId) -> Boolean,
) : EntryRouting {
    private val entries = mutableMapOf<ConnectionRef, TransferId>()

    override fun route(connection: ConnectionRef, pool: PoolId): EntryRouteState {
        require(connection.room == room)
        val previous = state(connection)
        if (previous != EntryRouteState.Idle && previous !is EntryRouteState.Rejected) return previous
        entries[connection]?.let { id ->
            if (transfers.forget(id) !is RoomResult.Value) return EntryRouteState.InFlight
            entries.remove(connection)
        }
        // Waiting for a directory candidate must not create durable failed transfers every few seconds.
        if (!available(pool)) return EntryRouteState.Rejected(RoomFailure.NOT_READY)
        val id = TransferId(UUID.randomUUID().toString())
        val result = transfers.submit(TransferRequest(id, connection,
            RouteRequest(JoinTarget.Pool(PoolRef(cluster, pool)), compatibility), RequestBudget(Duration.ofSeconds(30))))
        return when (result) {
            is RoomResult.Value -> { entries[connection] = id; state(connection) }
            is RoomResult.Rejected -> EntryRouteState.Rejected(result.reason)
            RoomResult.Unknown -> { entries[connection] = id; EntryRouteState.Unknown }
        }
    }

    override fun state(connection: ConnectionRef): EntryRouteState {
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
        val id = entries.remove(connection) ?: return
        transfers.forget(id)
    }
}
