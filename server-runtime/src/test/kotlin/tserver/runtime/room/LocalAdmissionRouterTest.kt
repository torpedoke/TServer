package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.time.Duration

class LocalAdmissionRouterTest {
    @Test fun `closing old lease cannot remove a later registration of same client`() {
        val router = LocalAdmissionRouter()
        val target = roomRef("target")
        val ledger = RoomAdmissionLedger(target, testCompatibility, testEndpoint, 1, accepting = true)
        val old = router.register(target, ledger).value()
        old.close()
        val current = router.register(target, ledger).value()
        old.close()
        assertTrue(router.reserve(reservation("transfer", target)).result() is RoomResult.Value)
        current.close()
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), router.lookup(target, TransferId("transfer")).result())
    }
    @Test fun `directory selection routes reservation to selected room and target confirms admission`() {
        val directory = LocalRoomDirectory()
        directory.register(descriptor(roomRef("first"), "first", occupied = 1), Duration.ofMinutes(1))
        directory.register(descriptor(roomRef("second"), "second", occupied = 2), Duration.ofMinutes(1))
        val router = LocalAdmissionRouter()
        val first = RoomAdmissionLedger(roomRef("first"), testCompatibility, testEndpoint, 4, accepting = true)
        val second = RoomAdmissionLedger(roomRef("second"), testCompatibility, testEndpoint, 4, accepting = true)
        router.register(roomRef("first"), first)
        val lease = router.register(roomRef("second"), second).value()
        val transport = TestTransport()
        val coordinator = TransferCoordinator(DirectoryTargetSelector(directory), router, { transport },
            LobbyTransferPolicy { true }, lookupInterval = Duration.ZERO)
        val request = TransferRequest(TransferId("transfer"), connection("entry"),
            RouteRequest(JoinTarget.Pool(PoolRef(testServer.cluster, PoolId("public"))), testCompatibility), testBudget)
        assertEquals(TransferState.RESERVING, coordinator.submit(request).value().state)
        coordinator.step()
        assertEquals(TransferState.AWAITING_ADMISSION, coordinator.find(request.id)?.state)
        assertEquals(roomRef("second"), coordinator.find(request.id)?.target)
        assertEquals(0, first.capacitySnapshot().pending)
        assertEquals(1, second.capacitySnapshot().pending)
        val token = HandoffToken(requireNotNull(transport.redirectedEndpoint?.query))
        val target = connection("second")
        second.claim(token, target)
        second.admit(target)
        coordinator.step()
        assertEquals(TransferState.ADMITTED, coordinator.find(request.id)?.state)
        lease.close()
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), router.lookup(roomRef("second"), request.id).result())
    }
}
