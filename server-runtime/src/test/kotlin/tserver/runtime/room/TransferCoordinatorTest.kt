package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.time.Duration

class TransferCoordinatorTest {
    private class Fixture {
        var now = 0L
        val transport = TestTransport()
        var authorized = true
        var delayedSelection = false
        var selectionCompletion: RoomResult<SelectedTarget>? = null
        val ledger = RoomAdmissionLedger(roomRef("target"), testCompatibility, testEndpoint, 2,
            accepting = true, nanoTime = { now })
        var reserveCompletion: RoomResult<ReservationGrant>? = null
        var delayedReserve = false
        var reserveCalls = 0
        var cancelCalls = 0
        val client = object : AdmissionClient {
            override fun reserve(request: ReservationRequest): RoomCall<ReservationGrant> {
                reserveCalls++
                val result = ledger.reserve(request).result()
                return if (delayedReserve) RoomCall { reserveCompletion } else RoomCall.completed(result)
            }
            override fun lookup(target: RoomRef, transfer: TransferId) = ledger.lookup(target, transfer)
            override fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit> {
                cancelCalls++
                return ledger.cancel(target, transfer)
            }
        }
        val coordinator = TransferCoordinator(TargetSelector { request ->
            if (delayedSelection) RoomCall { selectionCompletion } else RoomCall.completed(RoomResult.Value(when (val target = request.target) {
                is JoinTarget.External -> SelectedTarget.External(target.endpoint)
                else -> SelectedTarget.Managed(roomRef("target"))
            }))
        }, client, { transport }, LobbyTransferPolicy { authorized }, lookupInterval = Duration.ZERO, nanoTime = { now })
        fun request(id: String = "transfer", external: Boolean = false) = TransferRequest(TransferId(id), connection("entry"),
            RouteRequest(if (external) JoinTarget.External(testEndpoint) else JoinTarget.Room(roomRef("target")),
                testCompatibility), testBudget)
        fun grant() = ledger.reserve(reservation("transfer").copy(source = connection("entry"))).result().value()
        fun state() = requireNotNull(coordinator.find(TransferId("transfer"))).state
    }

    @Test fun `only target registered fact completes managed transfer and source disconnect does not cancel it`() {
        val f = Fixture()
        val request = f.request()
        assertEquals(TransferState.RESERVING, f.coordinator.submit(request).value().state)
        f.coordinator.step()
        assertEquals(TransferState.AWAITING_ADMISSION, f.state())
        assertEquals(1, f.transport.redirectCount)
        assertEquals(TransferState.AWAITING_ADMISSION, f.coordinator.submit(request).value().state)
        assertEquals(1, f.reserveCalls)
        f.transport.state = null
        f.coordinator.step()
        assertEquals(0, f.cancelCalls)
        val target = connection("target")
        f.ledger.claim(f.grant().token, target)
        f.coordinator.step()
        assertEquals(TransferState.AWAITING_ADMISSION, f.state())
        f.ledger.admit(target)
        f.coordinator.step()
        assertEquals(TransferState.ADMITTED, f.state())
        assertEquals(1, f.transport.redirectCount)
    }

    @Test fun `unknown send is never resent and can later reconcile admission`() {
        val f = Fixture()
        f.transport.redirectResult = RedirectSubmission.Unknown
        f.coordinator.submit(f.request())
        f.coordinator.step()
        assertEquals(TransferState.UNKNOWN, f.state())
        repeat(3) { f.coordinator.step() }
        assertEquals(1, f.transport.redirectCount)
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.coordinator.submit(f.request("second")))
        val target = connection("target")
        f.ledger.claim(f.grant().token, target)
        f.ledger.admit(target)
        f.coordinator.step()
        assertEquals(TransferState.ADMITTED, f.state())
    }

    @Test fun `released source keeps an unresolved transfer until durable target admission`() {
        val f = Fixture()
        val request = f.request()
        f.transport.redirectResult = RedirectSubmission.Unknown
        f.coordinator.submit(request)
        f.coordinator.step()
        f.transport.state = null
        f.coordinator.releaseWhenSettled(request.id)
        f.coordinator.step()
        assertEquals(TransferState.UNKNOWN, f.state())

        val target = connection("target")
        f.ledger.claim(f.grant().token, target)
        f.ledger.admit(target)
        f.coordinator.step()
        assertNull(f.coordinator.find(request.id))
        assertEquals(ReservationState.ADMITTED, f.ledger.lookup(roomRef("target"), request.id).result().value().state)
        assertEquals(1, f.transport.redirectCount)
        assertEquals(0, f.cancelCalls)
    }

    @Test fun `released external redirect keeps its source lock until connection leaves`() {
        val f = Fixture()
        val request = f.request(external = true)
        f.coordinator.submit(request)
        f.coordinator.releaseWhenSettled(request.id)
        f.coordinator.step()
        assertEquals(TransferState.REDIRECT_SUBMITTED, f.state())
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.coordinator.submit(f.request("second", true)))
        f.transport.state = null
        f.transport.rosterAvailable = false
        f.coordinator.step()
        assertEquals(TransferState.REDIRECT_SUBMITTED, f.state())
        f.transport.rosterAvailable = true
        f.coordinator.step()
        assertNull(f.coordinator.find(request.id))
    }

    @Test fun `late reservation after source timeout is cancelled without ever redirecting`() {
        val f = Fixture()
        f.delayedReserve = true
        f.coordinator.submit(f.request())
        val grant = f.grant()
        f.now = testBudget.duration.toNanos()
        f.coordinator.step()
        assertEquals(TransferState.UNKNOWN, f.state())
        f.reserveCompletion = RoomResult.Value(grant)
        f.coordinator.step()
        assertEquals(TransferState.REJECTED, f.state())
        assertEquals(1, f.cancelCalls)
        assertEquals(0, f.transport.redirectCount)
    }

    @Test fun `source liveness and policy are rechecked after asynchronous reservation`() {
        val f = Fixture()
        f.delayedReserve = true
        f.coordinator.submit(f.request())
        f.reserveCompletion = RoomResult.Value(f.grant())
        f.authorized = false
        f.coordinator.step()
        assertEquals(RoomFailure.NOT_AUTHORIZED, f.coordinator.find(TransferId("transfer"))?.failure)
        assertEquals(1, f.cancelCalls)
        assertEquals(0, f.transport.redirectCount)
    }

    @Test fun `in match and unauthorized requests cannot reserve capacity`() {
        val f = Fixture()
        f.authorized = false
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED), f.coordinator.submit(f.request()))
        f.authorized = true
        f.transport.state = ConnectionState(connection("entry"), RoomRole.GAME, GamePhase.IN_MATCH)
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.coordinator.submit(f.request()))
        assertEquals(0, f.reserveCalls)
    }

    @Test fun `external target reports only submission and cannot be redirected twice while source remains connected`() {
        val f = Fixture()
        assertEquals(TransferState.REDIRECT_SUBMITTED, f.coordinator.submit(f.request(external = true)).value().state)
        assertEquals(0, f.reserveCalls)
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.coordinator.submit(f.request("second", true)))
        assertEquals(1, f.transport.redirectCount)
    }

    @Test fun `same transfer id with changed intent is rejected`() {
        val f = Fixture()
        f.coordinator.submit(f.request())
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), f.coordinator.submit(f.request(external = true)))
    }

    @Test fun `asynchronous cluster selection consumes original budget instead of renewing it`() {
        val f = Fixture()
        f.delayedSelection = true
        assertEquals(TransferState.SELECTING, f.coordinator.submit(f.request()).value().state)
        f.now = Duration.ofSeconds(4).toNanos()
        f.selectionCompletion = RoomResult.Value(SelectedTarget.Managed(roomRef("target")))
        f.coordinator.step()
        assertEquals(TransferState.RESERVING, f.state())
        assertEquals(1, f.reserveCalls)
        f.now = testBudget.duration.toNanos()
        assertEquals(ReservationState.EXPIRED, f.ledger.lookup(roomRef("target"), TransferId("transfer")).result().value().state)
        f.coordinator.step()
        assertEquals(0, f.transport.redirectCount)
    }

    @Test fun `selection timeout does not reserve or redirect a late result`() {
        val f = Fixture()
        f.delayedSelection = true
        f.coordinator.submit(f.request())
        f.now = testBudget.duration.toNanos()
        f.selectionCompletion = RoomResult.Value(SelectedTarget.Managed(roomRef("target")))
        f.coordinator.step()
        assertEquals(TransferState.REJECTED, f.state())
        assertEquals(0, f.reserveCalls)
        assertEquals(0, f.transport.redirectCount)
    }

    @Test fun `unknown external transfer can be abandoned only after source is gone and never becomes admitted`() {
        val f = Fixture()
        f.transport.redirectResult = RedirectSubmission.Unknown
        f.coordinator.submit(f.request(external = true))
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), f.coordinator.abandon(TransferId("transfer")))
        f.transport.state = null
        assertEquals(RoomResult.Value(Unit), f.coordinator.abandon(TransferId("transfer")))
        assertEquals(TransferState.ABANDONED, f.state())
        assertEquals(RoomResult.Value(Unit), f.coordinator.forget(TransferId("transfer")))
    }

    @Test fun `remote status for a different target cannot complete transfer`() {
        val f = Fixture()
        val badClient = object : AdmissionClient by f.client {
            override fun lookup(target: RoomRef, transfer: TransferId) = RoomCall.completed(RoomResult.Value(
                ReservationSnapshot(ReservationId("bad"), transfer, roomRef("other"), ReservationState.ADMITTED,
                    connection("other")),
            ))
        }
        val coordinator = TransferCoordinator(TargetSelector { RoomCall.completed(RoomResult.Value(SelectedTarget.Managed(roomRef("target")))) },
            badClient, { f.transport }, LobbyTransferPolicy { true }, lookupInterval = Duration.ZERO)
        coordinator.submit(f.request())
        coordinator.step()
        coordinator.step()
        assertEquals(TransferState.UNKNOWN, coordinator.find(TransferId("transfer"))?.state)
    }
}
