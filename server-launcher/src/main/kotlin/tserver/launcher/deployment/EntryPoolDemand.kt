package tserver.launcher.deployment

import tserver.api.room.RoomEntryRouteState
import tserver.api.room.RoomEntryRoutingCapability
import tserver.room.ConnectionRef
import tserver.room.PoolId
import tserver.room.RoomFailure

/** Tracks demand from the selected entry flow, on the deployment owner thread. */
internal class EntryPoolDemand(private val routing: RoomEntryRoutingCapability) : RoomEntryRoutingCapability {
    private data class Attempt(val pool: PoolId, val waiting: Boolean)
    private val attempts = mutableMapOf<ConnectionRef, Attempt>()

    override fun route(connection: ConnectionRef, pool: PoolId): RoomEntryRouteState =
        routing.route(connection, pool).also { update(connection, pool, it) }

    override fun state(connection: ConnectionRef): RoomEntryRouteState =
        routing.state(connection).also { state ->
            if (state != RoomEntryRouteState.Idle) attempts[connection]?.let { update(connection, it.pool, state) }
        }

    override fun forget(connection: ConnectionRef) {
        attempts.remove(connection)
        routing.forget(connection)
    }

    fun waitingPools(live: Set<ConnectionRef>): Set<PoolId> {
        attempts.keys.retainAll(live)
        return attempts.values.filter { it.waiting }.mapTo(hashSetOf()) { it.pool }
    }

    private fun update(connection: ConnectionRef, pool: PoolId, state: RoomEntryRouteState) {
        when {
            state == RoomEntryRouteState.InFlight -> attempts[connection] = Attempt(pool, waiting = false)
            state is RoomEntryRouteState.Rejected && state.failure in capacityWaits ->
                attempts[connection] = Attempt(pool, waiting = true)
            else -> attempts.remove(connection)
        }
    }

    private companion object {
        val capacityWaits = setOf(RoomFailure.NOT_READY, RoomFailure.NOT_FOUND, RoomFailure.FULL,
            RoomFailure.UNAVAILABLE, RoomFailure.STALE_ROOM, RoomFailure.EXPIRED)
    }
}
