package tserver.runtime.room

import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.room.*

class StartAdmissionGuardTest {
    private val room = RoomRef(ServerRef(ClusterId("c"), ServerId("s")), RoomInstanceId("r"))
    private fun connection(id: String) = ConnectionRef(room, ConnectionId(id))
    private fun ledger(nanoTime: () -> Long = System::nanoTime) = RoomAdmissionLedger(room, testCompatibility, testEndpoint,
        16, accepting = true, mode = AdmissionMode.OPEN, nanoTime = nanoTime)

    private fun blocked(ledger: RoomAdmissionLedger): OperationRejectionDetail {
        val result = StartAdmissionGuard(ledger).start { error("Blocked start must not execute") } as OperationResult.Rejected
        assertEquals(RejectReason.INVALID_STATE, result.reason)
        return requireNotNull(result.detail).also {
            assertEquals("admission", it.layer)
            assertEquals("true", it.context[EXECUTION_NOT_STARTED])
        }
    }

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
        assertEquals("handshake", result.detail?.context?.get("blocker"))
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

    @Test fun mixedBlockersKeepSeparateSeatCountsAndPreserveUnrelatedHandoffs() {
        val ledger = ledger { 0L }
        val scope = "private-manifest-scope"
        val reservedToken = "a".repeat(64)
        val registeringToken = "b".repeat(64)
        val closingToken = "c".repeat(64)
        val registering = connection("private-registering-connection")
        val closing = connection("private-closing-connection")
        val direct = connection("direct")
        ledger.publish(true, 2)
        ledger.publishSyncScope(scope)
        ledger.reserveSync(scope, reservedToken).value()
        ledger.reserveSync(scope, registeringToken).value()
        ledger.claimSync(registeringToken, registering).value()
        ledger.reserveSync(scope, closingToken).value()
        ledger.claimSync(closingToken, closing).value()
        ledger.revokeRegistration(closing)
        ledger.claimDirect(direct).value()
        val waiting = ledger.reserve(reservation("waiting", room)).result().value()
        val claimed = ledger.reserve(reservation("claimed", room)).result().value()
        ledger.claim(claimed.token, connection("handoff")).value()

        val first = blocked(ledger)
        assertEquals(OperationFailureCode.MOD_SYNC_PENDING, first.code)
        assertEquals(mapOf(
            EXECUTION_NOT_STARTED to "true", "failure" to "NOT_READY", "blocker" to "sync_reserved",
            "pending" to "6", "occupied" to "2", "limit" to "16", "syncReserved" to "1",
            "syncRegistering" to "1", "connectionClosing" to "1", "handshakes" to "2",
            "handoffReserved" to "1", "syncClosing" to "1",
        ), first.context)
        ledger.releaseSync(scope, reservedToken).value()
        assertEquals("sync_registering", blocked(ledger).context["blocker"])
        ledger.admit(registering).value()
        val closingResult = blocked(ledger)
        assertEquals("connection_closing", closingResult.context["blocker"])
        assertEquals(OperationFailureCode.MOD_SYNC_PENDING, closingResult.code)
        ledger.left(closing)
        assertEquals("handshake", blocked(ledger).context["blocker"])
        assertEquals(ReservationState.RESERVED, ledger.lookup(room, waiting.transfer).result().value().state)
        assertFalse(ledger.startInProgress())
        assertEquals("6", first.context["pending"], "Existing diagnostics must remain a snapshot")
    }

    @Test fun startRejectionUsesOneExpiryCutEvenWhenClockCrossesDeadlineOnNextRead() {
        val deadline = Duration.ofMillis(RoomAdmissionLedger.SYNC_TTL_MILLIS).toNanos()
        var now = 0L
        var advanceClock = false
        val ledger = ledger { if (advanceClock) now++ else now }
        ledger.publishSyncScope("scope")
        ledger.reserveSync("scope", "a".repeat(64)).value()
        now = deadline - 1
        advanceClock = true

        val beforeExpiry = blocked(ledger)
        assertEquals(OperationFailureCode.MOD_SYNC_PENDING, beforeExpiry.code)
        assertEquals("sync_reserved", beforeExpiry.context["blocker"])
        assertEquals("1", beforeExpiry.context["pending"])
        assertEquals(deadline, now)
        assertEquals(OperationResult.Accepted, StartAdmissionGuard(ledger).start { OperationResult.Accepted })
        assertEquals(0, ledger.capacitySnapshot().pending)
    }

    @Test fun claimedSyncAtDeadlineBecomesClosingAndStillOwnsItsSeat() {
        var now = 0L
        val ledger = ledger { now }
        val token = "a".repeat(64)
        val connection = connection("sync-owner")
        ledger.publishSyncScope("scope")
        ledger.reserveSync("scope", token).value()
        ledger.claimSync(token, connection).value()
        now = Duration.ofMillis(RoomAdmissionLedger.SYNC_TTL_MILLIS).toNanos() - 1
        assertEquals("sync_registering", blocked(ledger).context["blocker"])
        now++
        val expired = blocked(ledger)
        assertEquals("connection_closing", expired.context["blocker"])
        assertEquals("1", expired.context["pending"])
        assertEquals("0", expired.context["syncRegistering"])
        assertEquals("1", expired.context["connectionClosing"])
        assertEquals(RoomResult.Rejected(RoomFailure.EXPIRED), ledger.claimSync(token, connection))
        ledger.left(connection)
        assertEquals(OperationResult.Accepted, StartAdmissionGuard(ledger).start { OperationResult.Accepted })
    }

    @Test fun revocationAndScopeChangeDoNotRewriteElapsedLeasesAsCancelled() {
        for (changeScope in listOf(false, true)) {
            var now = 0L
            val ledger = ledger { now }
            val token = "a".repeat(64)
            val connection = connection("sync-owner")
            ledger.publishSyncScope("scope")
            ledger.reserveSync("scope", token).value()
            ledger.claimSync(token, connection).value()
            now = Duration.ofMillis(RoomAdmissionLedger.SYNC_TTL_MILLIS).toNanos()

            if (changeScope) {
                ledger.publishSyncScope("next")
                ledger.publishSyncScope("scope")
            } else {
                ledger.revokeRegistration(connection)
            }

            assertEquals(RoomResult.Rejected(RoomFailure.EXPIRED), ledger.renewSync("scope", token))
            assertEquals("connection_closing", blocked(ledger).context["blocker"])
            assertEquals(1, ledger.capacitySnapshot().pending)
            ledger.left(connection)
            assertEquals(0, ledger.capacitySnapshot().pending)
        }
    }

    @Test fun maintenanceIsNotAHandshakeAndClosedLedgerReportsStaleRoom() {
        val ledger = ledger { 0L }
        ledger.publish(true, 0, Duration.ofSeconds(5))
        assertTrue(ledger.pauseForMaintenance())
        val maintenance = blocked(ledger)
        assertEquals(OperationFailureCode.HANDSHAKES_PENDING, maintenance.code)
        assertEquals("maintenance", maintenance.context["blocker"])
        assertEquals("0", maintenance.context["pending"])
        ledger.endMaintenance()
        assertEquals(OperationResult.Accepted, StartAdmissionGuard(ledger).start { OperationResult.Accepted })
        ledger.close()
        val closed = blocked(ledger)
        assertEquals(OperationFailureCode.FACTS_UNAVAILABLE, closed.code)
        assertEquals("STALE_ROOM", closed.context["failure"])
        assertNull(closed.context["blocker"])
    }

    @Test fun directClaimAndStartCannotBothEnter() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(30) {
                val ledger = ledger()
                val ready = CountDownLatch(1)
                val claim = pool.submit<RoomResult<Unit>> { ready.await(); ledger.claimDirect(connection("direct")) }
                val start = pool.submit<OperationResult> {
                    ready.await()
                    StartAdmissionGuard(ledger).start { OperationResult.Accepted }
                }
                ready.countDown()
                val claimResult = claim.get(5, SECONDS)
                when (val startResult = start.get(5, SECONDS)) {
                    OperationResult.Accepted -> assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), claimResult)
                    is OperationResult.Rejected -> {
                        assertEquals(RoomResult.Value(Unit), claimResult)
                        assertEquals("handshake", startResult.detail?.context?.get("blocker"))
                        assertEquals("1", startResult.detail?.context?.get("pending"))
                    }
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun lateRejectionCannotReleaseOrInvalidateANewerStart() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            for (knownRejection in listOf(true, false)) {
                val ledger = ledger()
                val guard = StartAdmissionGuard(ledger)
                val entered = CountDownLatch(1)
                val finish = CountDownLatch(1)
                val oldResult = OperationResult.Rejected(RejectReason.INVALID_STATE,
                    if (knownRejection) OperationRejectionDetail(OperationFailureCode.MAP_NOT_SELECTED, "test",
                        mapOf(EXECUTION_NOT_STARTED to "true")) else null)
                val old = pool.submit<OperationResult> {
                    guard.start {
                        entered.countDown()
                        check(finish.await(5, SECONDS))
                        oldResult
                    }
                }
                try {
                    assertTrue(entered.await(5, SECONDS))
                    ledger.resetAfterConfirmedRoomRelease()
                    ledger.publish(true, 0)
                    assertEquals(OperationResult.Accepted, guard.start { OperationResult.Accepted })
                } finally {
                    finish.countDown()
                }
                assertSame(oldResult, old.get(5, SECONDS))
                assertTrue(ledger.startInProgress())
                assertEquals(RoomResult.Value(Unit), ledger.claimResume(connection("resume")))
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
