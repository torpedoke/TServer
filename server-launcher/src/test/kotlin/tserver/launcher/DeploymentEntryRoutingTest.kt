package tserver.launcher

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import tserver.runtime.room.*
import tserver.runtime.room.entry.EntryRouteState

class DeploymentEntryRoutingTest {
    private val server = ServerRef(ClusterId("test"), ServerId("server"))
    private val room = RoomRef(server, RoomInstanceId("entry"))
    private val source = ConnectionRef(room, ConnectionId("source"))
    private val compatibility = CompatibilityKey("official115", "base")
    private val pool = PoolId("default")

    @Test fun `waiting without candidates creates no transfer records`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.Busy })
        repeat(100) { assertEquals(EntryRouteState.Rejected(RoomFailure.NOT_READY), routing.route(source, pool)) }
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `unlisted pool is reported as not found without a transfer`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.Missing })
        assertEquals(EntryRouteState.Rejected(RoomFailure.NOT_FOUND), routing.route(source, pool))
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `mid-match and full pools map to distinct waitable reasons`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val inMatch = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.InMatch })
        assertEquals(EntryRouteState.Rejected(RoomFailure.UNAVAILABLE), inMatch.route(source, pool))
        val full = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.Full })
        assertEquals(EntryRouteState.Rejected(RoomFailure.FULL), full.route(source, pool))
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `joinable in-match pool redirects directly without a reservation`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val endpoint = RedirectEndpoint("192.168.1.2", 5124)
        var sent: RedirectEndpoint? = null
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility,
            availability = { PoolAvailability.Direct(endpoint) }, transport = { link { sent = it; RedirectSubmission.Submitted } })
        assertEquals(EntryRouteState.Admitted, routing.route(source, pool))
        assertEquals(endpoint, sent)
        assertTrue(coordinator.snapshots().isEmpty())
        assertEquals(EntryRouteState.Admitted, routing.state(source))
        assertEquals(EntryRouteState.Admitted, routing.route(source, pool))
        routing.forget(source)
        assertEquals(EntryRouteState.Idle, routing.state(source))
    }

    @Test fun `direct redirect without a transport stays unavailable`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility,
            availability = { PoolAvailability.Direct(RedirectEndpoint("192.168.1.2", 5124)) })
        assertEquals(EntryRouteState.Rejected(RoomFailure.UNAVAILABLE), routing.route(source, pool))
    }

    @Test fun `unknown direct redirect is never resent`() {
        val coordinator = coordinator(RedirectSubmission.Submitted)
        var sends = 0
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility,
            availability = { PoolAvailability.Direct(RedirectEndpoint("192.168.1.2", 5124)) },
            transport = { link { sends++; RedirectSubmission.Unknown } })
        assertEquals(EntryRouteState.Unknown, routing.route(source, pool))
        repeat(3) { assertEquals(EntryRouteState.Unknown, routing.route(source, pool)) }
        assertEquals(1, sends)
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `unknown redirect retains original transfer and is never resent`() {
        var sends = 0
        val coordinator = coordinator(RedirectSubmission.Unknown) { sends++ }
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility, availability = { PoolAvailability.Ready })
        routing.route(source, pool)
        repeat(5) { coordinator.step() }
        assertEquals(EntryRouteState.Unknown, routing.state(source))
        repeat(5) { routing.route(source, pool); coordinator.step() }
        assertEquals(1, sends)
        assertEquals(1, coordinator.snapshots().size)
        routing.forget(source)
        assertEquals(TransferState.UNKNOWN, coordinator.snapshots().single().state)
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
