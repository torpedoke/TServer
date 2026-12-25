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
        var delayUnknown = false
        var rejectUnknown = false
        var unknownSaves = 0
        private var unknownResult: RoomResult<Unit>? = null
        var pending: TransferCheckpoint? = null
        override fun load() = saved.values.toList()
        override fun save(checkpoint: TransferCheckpoint): RoomCall<Unit> {
            if (fail) return RoomCall.completed(RoomResult.Rejected(RoomFailure.UNAVAILABLE))
            if (checkpoint.snapshot.state == TransferState.UNKNOWN) {
                unknownSaves++
                if (rejectUnknown) return RoomCall.completed(RoomResult.Rejected(RoomFailure.UNAVAILABLE))
                if (delayUnknown) {
                    pending = checkpoint
                    return RoomCall { unknownResult }
                }
            }
            if (delayRedirect && checkpoint.snapshot.state == TransferState.REDIRECTING) {
                pending = checkpoint
                return RoomCall { null }
            }
            saved[checkpoint.request.id] = checkpoint
            return RoomCall.completed(RoomResult.Value(Unit))
        }
        fun completeUnknown(result: RoomResult<Unit>) {
            val checkpoint = requireNotNull(pending)
            check(checkpoint.snapshot.state == TransferState.UNKNOWN)
            check(unknownResult == null)
            if (result is RoomResult.Value) saved[checkpoint.request.id] = checkpoint
            unknownResult = result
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

    private inner class TimeoutFixture {
        var now = 0L
        val journal = Journal()
        val transport = TestTransport()
        private val grant = ReservationGrant(ReservationId("timeout-reservation"), request.id,
            roomRef("target"), testEndpoint, HandoffToken("timeout-token"))
        var reserveCalls = 0
        var lookupCalls = 0
        var lookupPolls = 0
        var cancelCalls = 0
        var lookupResult: RoomResult<ReservationSnapshot>? = null
        private val admissions = object : AdmissionClient {
            override fun reserve(request: ReservationRequest): RoomCall<ReservationGrant> {
                reserveCalls++
                return RoomCall.completed(RoomResult.Value(grant))
            }
            override fun lookup(target: RoomRef, transfer: TransferId): RoomCall<ReservationSnapshot> {
                lookupCalls++
                return RoomCall { lookupPolls++; lookupResult }
            }
            override fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit> {
                cancelCalls++
                return RoomCall.completed(RoomResult.Value(Unit))
            }
        }
        val coordinator = TransferCoordinator(selector, admissions, { transport }, LobbyTransferPolicy { true },
            lookupInterval = Duration.ZERO, nanoTime = { now }, journal = journal, epochMillis = { 0L })

        fun start(pendingLookup: Boolean = false) {
            coordinator.submit(request).value()
            coordinator.step()
            assertEquals(TransferState.AWAITING_ADMISSION, snapshot().state)
            if (pendingLookup) {
                coordinator.step()
                assertEquals(1, lookupCalls)
                assertEquals(1, lookupPolls)
            }
            assertNoReplay()
        }
        fun expireWithAdmissionReady() {
            now = request.budget.duration.toNanos()
            lookupResult = RoomResult.Value(ReservationSnapshot(grant.id, request.id, grant.target,
                ReservationState.ADMITTED, connection("target")))
        }
        fun snapshot() = requireNotNull(coordinator.find(request.id))
        fun assertNoReplay() {
            assertEquals(1, reserveCalls)
            assertEquals(1, transport.redirectCount)
            assertEquals(0, cancelCalls)
        }
    }

    @Test fun timeoutWaitsForPendingCheckpointBeforeStartingLookup() {
        val f = TimeoutFixture()
        f.start()
        f.journal.delayUnknown = true
        f.expireWithAdmissionReady()
        repeat(2) {
            assertDoesNotThrow { f.coordinator.step() }
            assertEquals(0, f.lookupCalls)
            assertEquals(0, f.lookupPolls)
            assertEquals(TransferState.AWAITING_ADMISSION, f.snapshot().state, "Only durable state is published")
            f.assertNoReplay()
        }
        assertEquals(1, f.journal.unknownSaves)
        f.journal.completeUnknown(RoomResult.Value(Unit))
        repeat(3) { f.coordinator.step() }
        assertEquals(TransferState.ADMITTED, f.snapshot().state)
        assertNull(f.snapshot().failure)
        assertEquals(1, f.lookupCalls)
        assertEquals(1, f.lookupPolls)
        assertEquals(1, f.journal.unknownSaves)
        f.assertNoReplay()
    }

    @Test fun `abandon waits for a pending checkpoint and reports a failed write as unknown`() {
        val journal = Journal().apply { delayUnknown = true }
        val transport = TestTransport().apply { redirectResult = RedirectSubmission.Unknown }
        val external = request.copy(route = RouteRequest(JoinTarget.External(testEndpoint), testCompatibility))
        val externalSelector = TargetSelector { RoomCall.completed(RoomResult.Value(SelectedTarget.External(testEndpoint))) }
        val ledger = RoomAdmissionLedger(roomRef("target"), testCompatibility, testEndpoint, 2, accepting = true)
        val coordinator = TransferCoordinator(externalSelector, ledger, { transport }, LobbyTransferPolicy { true }, journal = journal)
        coordinator.submit(external)
        transport.state = null
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), coordinator.abandon(external.id))
        journal.completeUnknown(RoomResult.Value(Unit))
        coordinator.step()
        transport.rosterAvailable = false
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), coordinator.abandon(external.id))
        transport.rosterAvailable = true
        journal.fail = true
        assertEquals(RoomResult.Unknown, coordinator.abandon(external.id))
        assertEquals(TransferState.UNKNOWN, journal.saved.getValue(external.id).snapshot.state)
    }

    @Test fun timeoutResumesOriginalLookupAfterCheckpointCommits() {
        val f = TimeoutFixture()
        f.start(pendingLookup = true)
        f.journal.delayUnknown = true
        f.expireWithAdmissionReady()
        repeat(2) {
            assertDoesNotThrow { f.coordinator.step() }
            assertEquals(1, f.lookupCalls)
            assertEquals(1, f.lookupPolls, "An existing lookup must not be polled while the checkpoint is pending")
        }
        f.journal.completeUnknown(RoomResult.Value(Unit))
        repeat(3) { f.coordinator.step() }
        assertEquals(TransferState.ADMITTED, f.snapshot().state)
        assertEquals(1, f.lookupCalls, "Resume the original lookup instead of sending another request")
        assertEquals(2, f.lookupPolls)
        assertEquals(1, f.journal.unknownSaves)
        assertEquals(RoomResult.Value(f.snapshot()), f.coordinator.submit(request))
        f.assertNoReplay()
    }

    @Test fun timeoutJournalFailureStopsLookupAndKeepsUnknown() {
        for (pendingLookup in listOf(false, true)) {
            val f = TimeoutFixture()
            f.start(pendingLookup)
            val pollsBeforeTimeout = f.lookupPolls
            val callsBeforeTimeout = f.lookupCalls
            f.journal.rejectUnknown = true
            f.expireWithAdmissionReady()
            repeat(3) {
                assertDoesNotThrow { f.coordinator.step() }
                assertEquals(TransferState.UNKNOWN, f.snapshot().state)
                assertEquals(RoomFailure.UNAVAILABLE, f.snapshot().failure)
                assertEquals(callsBeforeTimeout, f.lookupCalls)
                assertEquals(pollsBeforeTimeout, f.lookupPolls)
                f.assertNoReplay()
            }
            assertEquals(1, f.journal.unknownSaves)
        }
    }

    @Test fun failedPendingTimeoutCheckpointDoesNotConsumeReadyLookup() {
        val f = TimeoutFixture()
        f.start(pendingLookup = true)
        f.journal.delayUnknown = true
        f.expireWithAdmissionReady()
        assertDoesNotThrow { f.coordinator.step() }
        f.journal.completeUnknown(RoomResult.Rejected(RoomFailure.UNAVAILABLE))
        repeat(3) {
            assertDoesNotThrow { f.coordinator.step() }
            assertEquals(TransferState.UNKNOWN, f.snapshot().state)
            assertEquals(RoomFailure.UNAVAILABLE, f.snapshot().failure)
            assertEquals(1, f.lookupCalls)
            assertEquals(1, f.lookupPolls)
            f.assertNoReplay()
        }
        assertEquals(1, f.journal.unknownSaves)
    }

    @Test fun immediateTimeoutCheckpointStillReconcilesAdmission() {
        for (pendingLookup in listOf(false, true)) {
            val f = TimeoutFixture()
            f.start(pendingLookup)
            f.expireWithAdmissionReady()
            f.coordinator.step()
            assertEquals(TransferState.ADMITTED, f.snapshot().state)
            assertNull(f.snapshot().failure)
            assertEquals(TransferState.ADMITTED, f.journal.saved.getValue(request.id).snapshot.state)
            assertEquals(1, f.lookupCalls)
            assertEquals(if (pendingLookup) 2 else 1, f.lookupPolls)
            assertEquals(1, f.journal.unknownSaves)
            repeat(3) { f.coordinator.step() }
            f.assertNoReplay()
        }
    }

}
