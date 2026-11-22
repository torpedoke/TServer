package tserver.launcher.entry

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.launcher.deployment.entryPoolAvailability
import tserver.room.*
import tserver.runtime.room.*
import tserver.api.room.RoomEntryRouteState

class DeploymentEntryRoutingTest {
    private val server = ServerRef(ClusterId("test"), ServerId("server"))
    private val room = RoomRef(server, RoomInstanceId("entry"))
    private val source = ConnectionRef(room, ConnectionId("source"))
    private val compatibility = CompatibilityKey("official115", "base")
    private val pool = PoolId("default")
    private val liveTransport = link { error("Unexpected direct redirect") }

    @Test fun `waiting without candidates creates no transfer records`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.Busy }, transport = { liveTransport })
        repeat(100) { assertEquals(RoomEntryRouteState.Rejected(RoomFailure.NOT_READY), routing.route(source, pool)) }
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `unlisted pool is reported as not found without a transfer`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.Missing }, transport = { liveTransport })
        assertEquals(RoomEntryRouteState.Rejected(RoomFailure.NOT_FOUND), routing.route(source, pool))
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `mid-match and full pools map to distinct waitable reasons`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val inMatch = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.InMatch }, transport = { liveTransport })
        assertEquals(RoomEntryRouteState.Rejected(RoomFailure.UNAVAILABLE), inMatch.route(source, pool))
        val full = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.Full }, transport = { liveTransport })
        assertEquals(RoomEntryRouteState.Rejected(RoomFailure.FULL), full.route(source, pool))
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `joinable in-match pool redirects directly without a reservation`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val endpoint = RedirectEndpoint("192.168.1.2", 5124)
        val draining = inMatchGame(RoomLifecycle.DRAINING, RedirectEndpoint("192.168.1.3", 5124))
        val ready = inMatchGame(RoomLifecycle.READY, endpoint)
        var sent: RedirectEndpoint? = null
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility,
            availability = { entryPoolAvailability(listOf(draining, ready), server.cluster, it, compatibility) },
            transport = { link { sent = it; RedirectSubmission.Submitted } })
        assertEquals(RoomEntryRouteState.Redirected, routing.route(source, pool))
        assertEquals(endpoint, sent)
        assertTrue(coordinator.snapshots().isEmpty())
        assertEquals(RoomEntryRouteState.Redirected, routing.state(source))
        assertEquals(RoomEntryRouteState.Redirected, routing.route(source, pool))
        routing.forget(source)
        assertEquals(RoomEntryRouteState.Redirected, routing.state(source))
        routing.prune(emptySet())
        assertEquals(RoomEntryRouteState.Idle, routing.state(source))
    }

    @Test fun `entry records are excluded and a draining in-match game cannot receive direct redirects`() {
        val endpoint = RedirectEndpoint("localhost", 5124)
        val entry = RoomDescriptor(room, EntryRoomSpec(RoomSpecId("entry"), compatibility, EntryMode.REDIRECT),
            RoomLifecycle.READY, null, AdmissionMode.OPEN, RoomCapacity(4, 0, 0), endpoint, emptySet(), setOf(pool))
        val draining = inMatchGame(RoomLifecycle.DRAINING, endpoint)
        assertEquals(PoolAvailability.Missing, entryPoolAvailability(listOf(entry), server.cluster, pool, compatibility))
        assertEquals(PoolAvailability.InMatch, entryPoolAvailability(listOf(entry, draining), server.cluster, pool, compatibility))
    }

    private fun inMatchGame(lifecycle: RoomLifecycle, endpoint: RedirectEndpoint) = RoomDescriptor(
        RoomRef(server, RoomInstanceId("game-${lifecycle.name}")), GameRoomSpec(RoomSpecId("game"), compatibility),
        lifecycle, GamePhase.IN_MATCH, AdmissionMode.OPEN, RoomCapacity(4, 0, 0), endpoint, emptySet(), setOf(pool))

    @Test fun `direct redirect without a transport stays unavailable`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility,
            availability = { PoolAvailability.Direct(RedirectEndpoint("192.168.1.2", 5124)) }, transport = { null })
        assertEquals(RoomEntryRouteState.Rejected(RoomFailure.UNAVAILABLE), routing.route(source, pool))
    }

    @Test fun `unknown direct redirect is never resent`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        var sends = 0
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility,
            availability = { PoolAvailability.Direct(RedirectEndpoint("192.168.1.2", 5124)) },
            transport = { link { sends++; RedirectSubmission.Unknown } })
        assertEquals(RoomEntryRouteState.Unknown, routing.route(source, pool))
        routing.forget(source)
        repeat(3) { assertEquals(RoomEntryRouteState.Unknown, routing.route(source, pool)) }
        assertEquals(1, sends)
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `unknown redirect retains original transfer and is never resent`() {
        var sends = 0
        val coordinator = coordinator(RedirectSubmission.Unknown) { sends++ }
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.Ready }, transport = { liveTransport })
        routing.route(source, pool)
        repeat(5) { coordinator.step() }
        assertEquals(RoomEntryRouteState.Unknown, routing.state(source))
        repeat(5) { routing.route(source, pool); coordinator.step() }
        assertEquals(1, sends)
        assertEquals(1, coordinator.snapshots().size)
        routing.forget(source)
        assertEquals(TransferState.UNKNOWN, coordinator.snapshots().single().state)
    }

    @Test fun foreignAndDisconnectedConnectionsAreRejectedBeforeSelection() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility,
            availability = { error("Unexpected pool lookup") }, transport = { liveTransport })
        val foreign = source.copy(room = room.copy(instance = RoomInstanceId("other")))
        assertEquals(RoomEntryRouteState.Rejected(RoomFailure.STALE_ROOM), routing.route(foreign, pool))
        assertEquals(RoomEntryRouteState.Rejected(RoomFailure.STALE_CONNECTION), routing.route(source.copy(id = ConnectionId("old")), pool))
        assertTrue(coordinator.snapshots().isEmpty())
    }

    private fun link(submit: (RedirectEndpoint) -> RedirectSubmission): ConnectionTransport = object : ConnectionTransport {
        override val capabilities = setOf(RoomCapability.REDIRECT)
        override fun connection(ref: ConnectionRef) = ConnectionState(source, RoomRole.ENTRY, null).takeIf { ref == source }
        override fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission = submit(endpoint)
    }

    private fun coordinator(result: RedirectSubmission, sent: () -> Unit = {}): TransferCoordinator {
        val sender = link { sent(); result }
        val admissions = object : AdmissionClient {
            override fun reserve(request: ReservationRequest) = RoomCall.unsupported<ReservationGrant>()
            override fun lookup(target: RoomRef, transfer: TransferId) = RoomCall.unsupported<ReservationSnapshot>()
            override fun cancel(target: RoomRef, transfer: TransferId) = RoomCall.unsupported<Unit>()
        }
        return TransferCoordinator(TargetSelector { RoomCall.completed(RoomResult.Value(SelectedTarget.External(RedirectEndpoint("localhost", 5123)))) },
            admissions, { sender }, LobbyTransferPolicy { true })
    }
}
