package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.room.*

class StartAdmissionGuardTest {
    private val room = RoomRef(ServerRef(ClusterId("c"), ServerId("s")), RoomInstanceId("r"))
    private fun connection(id: String) = ConnectionRef(room, ConnectionId(id))
    private fun ledger() = RoomAdmissionLedger(room, CompatibilityKey("p", "c"), RedirectEndpoint("localhost", 5123),
        16, accepting = true, mode = AdmissionMode.OPEN)

    @Test fun uncertainNativeStartKeepsTheBarrierButExplicitNoEffectFailureRejectsNormally() {
        val protected = ledger()
        val original = OperationResult.Rejected(RejectReason.LOAD_FAILED, OperationRejectionDetail(
            OperationFailureCode.START_EXECUTION_UNCERTAIN, "start-lifecycle"))
        assertSame(original, StartAdmissionGuard(protected).start { original })
        assertTrue(protected.startInProgress())
        protected.publish(true, 0)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), protected.claimDirect(connection("late")))
        val fresh = ledger()
        val next = MatchStartAttempt(1, MatchGeneration(1), MatchStartState.FAILED, "map",
            OperationFailureCode.START_LOAD_FAILED, "invalid map").rebuildRejection()
        assertSame(next, StartAdmissionGuard(fresh).start { next })
        assertFalse(fresh.startInProgress(), "this new invocation never entered the engine")
    }

    @Test fun pendingHandshakeRejectsWithoutLeavingHiddenBarrier() {
        val ledger = ledger()
        ledger.claimDirect(connection("one"))
        var called = false
        val result = StartAdmissionGuard(ledger).start { called = true; OperationResult.Accepted } as OperationResult.Rejected
        assertFalse(called)
        assertEquals(OperationFailureCode.HANDSHAKES_PENDING, result.detail?.code)
        assertEquals("1", result.detail?.context?.get("pending"))
        assertFalse(ledger.startInProgress())
        // The previous, still fresh publication can accept the next handshake without a manual retry.
        assertEquals(RoomResult.Value(Unit), ledger.claimDirect(connection("two")))
    }

    @Test fun pendingHandshakeDoesNotCancelUnclaimedReservation() {
        val target = roomRef("target")
        val ledger = RoomAdmissionLedger(target, testCompatibility, testEndpoint, 4, accepting = true)
        val claimed = ledger.reserve(reservation("claimed")).result().value()
        val waiting = ledger.reserve(reservation("waiting")).result().value()
        ledger.claim(claimed.token, ConnectionRef(target, ConnectionId("claimed"))).value()
        val result = StartAdmissionGuard(ledger).start { OperationResult.Accepted } as OperationResult.Rejected
        assertEquals(OperationFailureCode.HANDSHAKES_PENDING, result.detail?.code)
        assertFalse(ledger.startInProgress())
        val later = ledger.claim(waiting.token, ConnectionRef(target, ConnectionId("waiting")))
        assertTrue(later is RoomResult.Value)
    }

    @Test fun acceptedStartKeepsBarrierAndDuplicateAttemptCannotReleaseIt() {
        val ledger = ledger(); val guard = StartAdmissionGuard(ledger)
        assertEquals(OperationResult.Accepted, guard.start { OperationResult.Accepted })
        var called = false
        val duplicate = guard.start { called = true; OperationResult.Accepted } as OperationResult.Rejected
        assertFalse(called)
        assertEquals(OperationFailureCode.ALREADY_STARTING, duplicate.detail?.code)
        ledger.publish(true, 0)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.claimDirect(connection("late")))
    }

    @Test fun knownRejectionCanBeRepublishedButUnknownSubmissionRemainsProtected() {
        val ledger = ledger(); val guard = StartAdmissionGuard(ledger)
        val rejection = OperationResult.Rejected(RejectReason.INVALID_STATE,
            OperationRejectionDetail(OperationFailureCode.MAP_NOT_SELECTED, "engine", mapOf(EXECUTION_NOT_STARTED to "true")))
        assertEquals(rejection, guard.start { rejection })
        assertFalse(ledger.startInProgress())
        ledger.publish(true, 0)
        assertEquals(RoomResult.Value(Unit), ledger.claimDirect(connection("next")))
        ledger.left(connection("next"))
        assertThrows(IllegalStateException::class.java) { guard.start { error("submission outcome unknown") } }
        assertTrue(ledger.startInProgress())
        ledger.publish(true, 0)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.claimDirect(connection("late")))
    }

    @Test fun uncertainRejectionCannotReopenAdmissionOrBeRetriedAsUnsubmitted() {
        val ledger = ledger()
        val result = StartAdmissionGuard(ledger).start { OperationResult.Rejected(RejectReason.INVALID_STATE) }
        assertTrue(result.toRoomRequestResult() is RoomRequestResult.Unknown)
        assertTrue(ledger.startInProgress())
        ledger.publish(true, 0)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.claimDirect(connection("late")))
    }

    @Test fun confirmedReleaseCreatesFreshSessionAndInvalidatesOldTokens() {
        val target = roomRef("target")
        val ledger = RoomAdmissionLedger(target, testCompatibility, testEndpoint, 16,
            accepting = true, mode = AdmissionMode.OPEN)
        val old = ledger.reserve(reservation("old")).result().value()
        val unknown = StartAdmissionGuard(ledger).start {
            OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        assertTrue(unknown.toRoomRequestResult() is RoomRequestResult.Unknown)
        assertTrue(ledger.startInProgress())

        ledger.resetAfterConfirmedRoomRelease()
        assertEquals(RoomCapacity(16, 0, 0), ledger.capacitySnapshot())
        assertEquals(ReservationState.CANCELLED, ledger.snapshots().single { it.transfer == old.transfer }.state)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_FOUND),
            ledger.claim(old.token, ConnectionRef(target, ConnectionId("old"))))
        val fresh = ConnectionRef(target, ConnectionId("fresh"))
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.claimDirect(fresh))

        ledger.publish(true, 0, java.time.Duration.ofSeconds(5))
        assertEquals(RoomResult.Value(Unit), ledger.claimDirect(fresh))
        assertEquals(RoomResult.Value(Unit), ledger.admit(fresh))
        ledger.left(fresh)
        assertEquals(OperationResult.Accepted, StartAdmissionGuard(ledger).start { OperationResult.Accepted })
    }

    @Test fun rejectedAttemptDoesNotTurnAClosedPublicationIntoAnOpenOne() {
        val ledger = ledger(); ledger.claimDirect(connection("one")); ledger.publish(false, 0)
        StartAdmissionGuard(ledger).start { OperationResult.Accepted }
        assertFalse(ledger.startInProgress())
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.claimDirect(connection("late")))
    }
}
