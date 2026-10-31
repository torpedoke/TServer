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
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility) { false }
        repeat(100) { assertEquals(EntryRouteState.Rejected(RoomFailure.NOT_READY), routing.route(source, pool)) }
        assertTrue(coordinator.snapshots().isEmpty())
    }

    @Test fun `unknown redirect retains original transfer and is never resent`() {
        var sends = 0
        val coordinator = coordinator(RedirectSubmission.Unknown) { sends++ }
        val routing = DeploymentEntryRouting(coordinator, room, server.cluster, compatibility) { true }
        routing.route(source, pool)
        repeat(5) { coordinator.step() }
        assertEquals(EntryRouteState.Unknown, routing.state(source))
        repeat(5) { routing.route(source, pool); coordinator.step() }
        assertEquals(1, sends)
        assertEquals(1, coordinator.snapshots().size)
        routing.forget(source)
        assertEquals(TransferState.UNKNOWN, coordinator.snapshots().single().state)
    }

    private fun coordinator(result: RedirectSubmission, sent: () -> Unit = {}): TransferCoordinator {
        val transport = object : ConnectionTransport {
            override val capabilities = setOf(RoomCapability.REDIRECT)
            override fun connection(ref: ConnectionRef) = ConnectionState(source, RoomRole.ENTRY, null).takeIf { ref == source }
            override fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission { sent(); return result }
        }
        val admissions = object : AdmissionClient {
            override fun reserve(request: ReservationRequest) = RoomCall.unsupported<ReservationGrant>()
            override fun lookup(target: RoomRef, transfer: TransferId) = RoomCall.unsupported<ReservationSnapshot>()
            override fun cancel(target: RoomRef, transfer: TransferId) = RoomCall.unsupported<Unit>()
        }
        return TransferCoordinator(TargetSelector { RoomCall.completed(RoomResult.Value(SelectedTarget.External(RedirectEndpoint("localhost", 5123)))) },
            admissions, { transport }, LobbyTransferPolicy { true })
    }
}
