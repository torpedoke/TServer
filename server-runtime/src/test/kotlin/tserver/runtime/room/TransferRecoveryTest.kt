package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.room.*
import java.time.Duration

class TransferRecoveryTest {
    private class Journal : TransferJournal {
        val saved = linkedMapOf<TransferId,TransferCheckpoint>()
        var delayRedirect = false
        var fail = false
        var pending: TransferCheckpoint? = null
        override fun load() = saved.values.toList()
        override fun save(checkpoint: TransferCheckpoint): RoomCall<Unit> {
            if (fail) return RoomCall.completed(RoomResult.Rejected(RoomFailure.UNAVAILABLE))
            if (delayRedirect && checkpoint.snapshot.state == TransferState.REDIRECTING) {
                pending = checkpoint
                return RoomCall { null }
            }
            saved[checkpoint.request.id] = checkpoint
            return RoomCall.completed(RoomResult.Value(Unit))
        }
    }
    private val request = TransferRequest(TransferId("recover"),connection("entry"),
        RouteRequest(JoinTarget.Room(roomRef("target")),testCompatibility),testBudget)
    private val selector = TargetSelector { RoomCall.completed(RoomResult.Value(SelectedTarget.Managed(roomRef("target")))) }
    @Test fun `redirect cannot occur before intent commit and crash recovery never resends it`() {
        val journal = Journal().apply { delayRedirect = true }
        val transport = TestTransport()
        val ledger = RoomAdmissionLedger(roomRef("target"),testCompatibility,testEndpoint,2,accepting=true)
        val first = TransferCoordinator(selector,ledger,{ transport },LobbyTransferPolicy { true },journal=journal,lookupInterval=Duration.ZERO)
        first.submit(request); first.step()
        assertEquals(0,transport.redirectCount)
        // Simulate the database committing the intent immediately before process death, without running its continuation.
        val committed = requireNotNull(journal.pending)
        journal.saved[request.id] = committed; journal.delayRedirect = false
        val recovered = TransferCoordinator(selector,ledger,{ transport },LobbyTransferPolicy { true },journal=journal,lookupInterval=Duration.ZERO)
        repeat(4) { recovered.step() }
        assertEquals(0,transport.redirectCount)
        assertEquals(TransferState.UNKNOWN,recovered.find(request.id)?.state)
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT),recovered.submit(request.copy(source=connection("other"))))
    }
    @Test fun `restart reconciles actual admission with no source connection or new reservation`() {
        val journal = Journal()
        val transport = TestTransport()
        val ledger = RoomAdmissionLedger(roomRef("target"),testCompatibility,testEndpoint,2,accepting=true)
        var reserves = 0
        var grant: ReservationGrant? = null
        val client = object : AdmissionClient by ledger {
            override fun reserve(request: ReservationRequest): RoomCall<ReservationGrant> {
                reserves++
                return ledger.reserve(request).also { grant = (it.poll() as RoomResult.Value).value }
            }
        }
        val first = TransferCoordinator(selector,client,{ transport },LobbyTransferPolicy { true },journal=journal,lookupInterval=Duration.ZERO)
        first.submit(request); first.step()
        assertEquals(1,transport.redirectCount)
        val targetConnection = connection("target")
        ledger.claim(requireNotNull(grant).token,targetConnection); ledger.admit(targetConnection)
        val recovered = TransferCoordinator(selector,client,{ null },LobbyTransferPolicy { true },journal=journal,lookupInterval=Duration.ZERO)
        recovered.step()
        assertEquals(TransferState.ADMITTED,recovered.find(request.id)?.state)
        assertEquals(1,reserves); assertEquals(1,transport.redirectCount)
        val secondRestart = TransferCoordinator(selector,client,{ null },LobbyTransferPolicy { true },journal=journal)
        assertEquals(TransferState.ADMITTED,secondRestart.find(request.id)?.state)
    }
    @Test fun `journal failure prevents reservation and redirect`() {
        val journal = Journal().apply { fail=true }
        val transport = TestTransport()
        val ledger = RoomAdmissionLedger(roomRef("target"),testCompatibility,testEndpoint,2,accepting=true)
        val c = TransferCoordinator(selector,ledger,{ transport },LobbyTransferPolicy { true },journal=journal)
        c.submit(request); repeat(3) { c.step() }
        assertEquals(0,transport.redirectCount); assertEquals(0,ledger.capacitySnapshot().pending)
        assertEquals(TransferState.UNKNOWN,c.find(request.id)?.state)
    }
    @Test fun `recovery cancels a reservation when redirect intent was never committed`() {
        val journal = Journal()
        val transport = TestTransport()
        val ledger = RoomAdmissionLedger(roomRef("target"),testCompatibility,testEndpoint,2,accepting=true)
        val c = TransferCoordinator(selector,ledger,{ transport },LobbyTransferPolicy { true },journal=journal,lookupInterval=Duration.ZERO)
        c.submit(request) // reserve intent and reservation committed; response not yet consumed
        val recovered = TransferCoordinator(selector,ledger,{ null },LobbyTransferPolicy { true },journal=journal,lookupInterval=Duration.ZERO)
        repeat(3) { recovered.step() }
        assertEquals(TransferState.REJECTED,recovered.find(request.id)?.state)
        assertEquals(0,ledger.capacitySnapshot().pending); assertEquals(0,transport.redirectCount)
    }
}
