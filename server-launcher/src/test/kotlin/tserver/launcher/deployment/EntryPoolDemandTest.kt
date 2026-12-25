package tserver.launcher.deployment

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tserver.api.room.RoomEntryRouteState
import tserver.api.room.RoomEntryRoutingCapability
import tserver.room.*

class EntryPoolDemandTest {
    @Test
    fun `only waiting live connections contribute their selected pool`() {
        val room = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("entry"))
        val player = ConnectionRef(room, ConnectionId("player"))
        val idle = ConnectionRef(room, ConnectionId("idle"))
        val first = PoolId("first")
        val second = PoolId("second")
        val live = setOf(player, idle)
        var attempt: RoomEntryRouteState = RoomEntryRouteState.Rejected(RoomFailure.FULL)
        var state: RoomEntryRouteState = RoomEntryRouteState.Idle
        val demand = EntryPoolDemand(object : RoomEntryRoutingCapability {
            override fun route(connection: ConnectionRef, pool: PoolId) = attempt
            override fun state(connection: ConnectionRef) = state
            override fun forget(connection: ConnectionRef) = Unit
        })

        assertEquals(emptySet<PoolId>(), demand.waitingPools(live))
        demand.routePool(player, first.value)
        demand.state(player) // A pool can be full before the router creates a transfer.
        assertEquals(setOf(first), demand.waitingPools(live))
        demand.route(player, second)
        assertEquals(setOf(second), demand.waitingPools(live))
        attempt = RoomEntryRouteState.InFlight
        demand.route(player, second)
        assertEquals(emptySet<PoolId>(), demand.waitingPools(live))
        state = RoomEntryRouteState.Rejected(RoomFailure.NOT_READY)
        demand.state(player)
        assertEquals(setOf(second), demand.waitingPools(live))
        state = RoomEntryRouteState.Unknown
        demand.state(player)
        assertEquals(emptySet<PoolId>(), demand.waitingPools(live))
        attempt = RoomEntryRouteState.Rejected(RoomFailure.FULL)
        demand.route(player, first)
        assertEquals(emptySet<PoolId>(), demand.waitingPools(setOf(idle)))
        assertEquals(emptySet<PoolId>(), demand.waitingPools(live))
    }
}
