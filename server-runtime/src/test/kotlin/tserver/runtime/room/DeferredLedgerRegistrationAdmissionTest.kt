package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.*
import tserver.room.*
import java.time.Duration

class DeferredLedgerRegistrationAdmissionTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    private var now = 0L
    private fun ledger() = RoomAdmissionLedger(room, CompatibilityKey("p", "c"), RedirectEndpoint("localhost", 5123), 1,
        accepting = true, mode = AdmissionMode.OPEN, nanoTime = { now })
    private fun runtime() = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId("p", "check"))),
        supported = true, nanoTime = { now }).also {
        it.attach(MessageScope("s", "i", 1, RoomPhase.LOBBY), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
    }
    private fun attempt(id: String = "a", query: String? = null) = RegistrationAttempt(ConnectionId(id), query, id, "client-fingerprint", "127.0.0.1")
    @Test fun maintenanceRequiresNoTicketsOrGrantsAndSurvivesPublication() {
        val ledger = ledger()
        ledger.publish(true, 0, Duration.ofSeconds(5))
        ledger.publishSyncScope("pack")
        val gate = LedgerRegistrationAdmission(ledger, nanoTime = { now })
        val epoch = requireNotNull(gate.quietEpoch())
        val ticket = gate.enqueue(attempt())
        assertNull(gate.quietEpoch())
        ticket.cancel()
        assertFalse(gate.pauseIfQuiet(epoch))
        val token = "a".repeat(64)
        assertTrue(ledger.reserveSync("pack", token) is RoomResult.Value)
        assertNull(gate.quietEpoch())
        ledger.releaseSync("pack", token)
        assertTrue(gate.pauseIfQuiet(requireNotNull(gate.quietEpoch())))
        ledger.publish(true, 0, Duration.ofSeconds(5))
        assertTrue(gate.enqueue(attempt("new")).poll() is DeferredRegistrationDecision.Deny)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.tryBeginStart())
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.reserveSync("pack", "b".repeat(64)))
        gate.resumeAdmission()
        assertTrue(ledger.reserveSync("pack", "b".repeat(64)) is RoomResult.Value)
    }

    @Test fun replacementPausesNewAdmissionWhileKeepingCurrentPlayers() {
        val ledger = ledger()
        ledger.publish(true, 0, Duration.ofSeconds(5))
        val gate = LedgerRegistrationAdmission(ledger, nanoTime = { now })
        val ticket = gate.enqueue(attempt())
        assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
        assertNull(gate.beforeRegister(ConnectionId("a"), null))
        assertTrue(gate.registered(ConnectionId("a")))
        assertEquals(1, ledger.capacitySnapshot().occupied)

        assertTrue(gate.pauseForReplacement())
        assertTrue(gate.enqueue(attempt("new")).poll() is DeferredRegistrationDecision.Deny)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), ledger.tryBeginStart())
        assertEquals(1, ledger.capacitySnapshot().occupied)

        gate.resumeAdmission()
        assertTrue(gate.enqueue(attempt("after")).poll() is DeferredRegistrationDecision.Allow)
    }

    @Test fun replacementWaitsForAnInFlightRegistration() {
        val ledger = ledger()
        ledger.publish(true, 0, Duration.ofSeconds(5))
        val gate = LedgerRegistrationAdmission(ledger, nanoTime = { now })
        val ticket = gate.enqueue(attempt())
        assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
        assertNull(gate.beforeRegister(ConnectionId("a"), null))

        assertFalse(gate.pauseForReplacement())
        assertTrue(ticket.validateAllow())

        ticket.cancel()
        gate.closed(ConnectionId("a"))
        assertTrue(gate.pauseForReplacement())
        assertFalse(gate.registeredSlot(ConnectionId("a"), 0))
    }

    @Test fun stagedEvidenceDoesNotClaimOrAdmitEarly() {
        val l = ledger(); val r = runtime(); val stages = mutableListOf<ConnectionAdmissionStage>()
        r.forOwner("p") { true }.register("check") { f, c -> stages += f.stage; assertNull(f.identity.verifiedSubject); c.complete(ConnectionAdmissionDecision.Allow) }
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
        assertEquals(DeferredRegistrationDecision.Pending, ticket.poll())
        assertEquals(0, l.capacitySnapshot().pending)
        r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Pending, ticket.poll())
        assertEquals(0, l.capacitySnapshot().pending)
        r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
        assertEquals(listOf(ConnectionAdmissionStage.DIRECT, ConnectionAdmissionStage.FINAL_REGISTER), stages)
        assertNull(gate.beforeRegister(ConnectionId("a"), null))
        assertEquals(1, l.capacitySnapshot().pending); assertEquals(0, l.capacitySnapshot().occupied)
        assertTrue(gate.registered(ConnectionId("a")))
        ticket.cancel(); r.revokeOwner("p"); r.step()
        assertEquals(1, l.capacitySnapshot().occupied)
        assertTrue(gate.registered(ConnectionId("a")))
        assertEquals(1, l.capacitySnapshot().occupied)
        gate.closed(ConnectionId("a")); assertEquals(0, l.capacitySnapshot().occupied)
    }
    @Test fun outcomeIsAdmittedOnlyAfterLedgerRegistration() {
        val l = ledger(); val r = runtime(); val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("p") { true }.register("check", { _, done ->
            done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
        r.step(); r.step(); ticket.poll(); r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
        assertNull(gate.beforeRegister(ConnectionId("a"), null))
        assertTrue(outcomes.isEmpty(), "ledger claim is not ADMITTED")
        assertTrue(gate.registered(ConnectionId("a")))
        r.step()
        val outcome = outcomes.single()
        assertEquals(ConnectionAdmissionOutcomeState.ADMITTED, outcome.state)
        assertEquals(ConnectionRef(room, ConnectionId("a")), outcome.connection)
        assertEquals(ConnectionAdmissionState.ADMITTED, r.status("final:" + outcome.attemptId.value.removePrefix("admission:"))!!.state)
    }

    @Test fun failedFinalSubmissionPublishesFinalStageDenialToFirstStageObserver() {
        val l = ledger()
        val r = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId("p", "check"))),
            supported = true, maxPending = 1, maxHistory = 1, nanoTime = { now }).also {
            it.attach(MessageScope("s", "i", 1, RoomPhase.LOBBY), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
        }
        val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("p") { true }.register("check", { _, done -> done.complete(ConnectionAdmissionDecision.Allow) },
            ConnectionAdmissionOutcomeListener { outcomes += it })
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
        r.step(); r.step()
        assertTrue(ticket.poll() is DeferredRegistrationDecision.Deny)
        r.step()
        assertEquals(ConnectionAdmissionOutcomeState.DENIED, outcomes.single().state)
        assertEquals(ConnectionAdmissionReason.QUEUE_FULL, outcomes.single().reason)
        assertEquals(ConnectionAdmissionStage.FINAL_REGISTER, outcomes.single().stage)
    }

    @Test fun ledgerClaimRejectionPublishesDeniedOutcome() {
        val l = ledger(); val r = runtime(); val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("p") { true }.register("check", { _, done ->
            done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
        r.step(); r.step(); ticket.poll(); r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
        l.publish(true, 1)
        assertNotNull(gate.beforeRegister(ConnectionId("a"), null))
        r.step()
        assertEquals(ConnectionAdmissionOutcomeState.DENIED, outcomes.single().state)
        assertEquals(ConnectionAdmissionReason.CAPACITY, outcomes.single().reason)
    }

    @Test fun finalStageDenialAndDisconnectNeverClaimCapacity() {
        for (disconnect in listOf(false, true)) {
            val l = ledger(); val r = runtime()
            r.forOwner("p") { true }.register("check") { f, c -> c.complete(
                if (f.stage == ConnectionAdmissionStage.FINAL_REGISTER) ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY)
                else ConnectionAdmissionDecision.Allow) }
            val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
            r.step(); r.step(); ticket.poll()
            if (disconnect) gate.closed(ConnectionId("a"))
            r.step(); r.step()
            assertTrue(ticket.poll() is DeferredRegistrationDecision.Deny)
            assertFalse(ticket.validateAllow()); assertNotNull(gate.beforeRegister(ConnectionId("a"), null))
            assertEquals(0, l.capacitySnapshot().pending)
        }
    }
    @Test fun oldTokenAndChangedAttemptFailClosed() {
        val l = ledger(); val r = runtime()
        r.forOwner("p") { true }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val old = gate.enqueue(attempt(query = "unknown-token"))
        r.step(); r.step(); old.poll(); r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Allow, old.poll())
        assertNotNull(gate.beforeRegister(ConnectionId("a"), "unknown-token"))
        assertFalse(gate.registered(ConnectionId("a")))
        val original = gate.enqueue(attempt("b")); val conflict = gate.enqueue(attempt("b").copy(claimedName = "changed"))
        assertTrue(conflict.poll() is DeferredRegistrationDecision.Deny)
        assertFalse(original.validateAllow())
        assertEquals(0, l.capacitySnapshot().occupied)
    }
    @Test fun finalCapacityScopeAndDeadlineAreRechecked() {
        for (mode in 0..2) {
            val l = ledger(); val r = runtime()
            r.forOwner("p") { true }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
            val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now }); val ticket = gate.enqueue(attempt())
            r.step(); r.step(); ticket.poll(); r.step(); r.step()
            assertTrue(ticket.validateAllow())
            when (mode) {
                0 -> l.publish(true, 1)
                1 -> r.attach(MessageScope("s", "i", 2, RoomPhase.LOBBY), GamePhase.LOBBY, RoomSampleQuality.FRESH, 2)
                else -> now = Duration.ofSeconds(5).toNanos()
            }
            assertNotNull(gate.beforeRegister(ConnectionId("a"), null))
            assertFalse(gate.registered(ConnectionId("a")))
        }
    }

    @Test fun syncLeaseUsesBothDeferredPolicyStagesWithoutDoubleCountingItsSeat() {
        val l = ledger().apply { publishSyncScope("scope") }
        val token = "a".repeat(64)
        val query = RoomAdmissionLedger.SYNC_QUERY_PREFIX + token
        l.reserveSync("scope", token).value()
        val r = runtime()
        val stages = mutableListOf<ConnectionAdmissionStage>()
        r.forOwner("p") { true }.register("check") { facts, completion ->
            stages += facts.stage
            assertNull(facts.identity.verifiedSubject)
            completion.complete(ConnectionAdmissionDecision.Allow)
        }
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now })
        val ticket = gate.enqueue(attempt(query = query))
        assertNotNull(gate.beforeRegister(ConnectionId("a"), query))
        assertEquals(RoomCapacity(1, 0, 1), l.capacitySnapshot())
        r.step(); r.step(); ticket.poll(); r.step(); r.step()
        assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
        assertEquals(listOf(ConnectionAdmissionStage.CLAIM, ConnectionAdmissionStage.FINAL_REGISTER), stages)
        assertNotNull(gate.beforeRegister(ConnectionId("a"), RoomAdmissionLedger.SYNC_QUERY_PREFIX + "b".repeat(64)))
        assertNull(gate.beforeRegister(ConnectionId("a"), query))
        assertEquals(RoomCapacity(1, 0, 1), l.capacitySnapshot())
        assertTrue(gate.registered(ConnectionId("a")))
        assertEquals(RoomCapacity(1, 1, 0), l.capacitySnapshot())
        ticket.cancel()
        l.releaseSync("scope", token)
        assertEquals(RoomCapacity(1, 1, 0), l.capacitySnapshot())
        gate.closed(ConnectionId("a"))
        assertEquals(RoomCapacity(1, 0, 0), l.capacitySnapshot())
    }

    @Test fun syncFinalPolicyDenialCannotRedeemAnExistingReservation() {
        val l = ledger().apply { publishSyncScope("scope") }
        val token = "a".repeat(64)
        val query = RoomAdmissionLedger.SYNC_QUERY_PREFIX + token
        l.reserveSync("scope", token).value()
        val r = runtime()
        r.forOwner("p") { true }.register("check") { facts, completion -> completion.complete(
            if (facts.stage == ConnectionAdmissionStage.FINAL_REGISTER) ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY)
            else ConnectionAdmissionDecision.Allow) }
        val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now })
        val ticket = gate.enqueue(attempt(query = query))
        r.step(); r.step(); ticket.poll(); r.step(); r.step()
        assertTrue(ticket.poll() is DeferredRegistrationDecision.Deny)
        assertNotNull(gate.beforeRegister(ConnectionId("a"), query))
        assertFalse(gate.registered(ConnectionId("a")))
        assertEquals(ReservationState.RESERVED, l.renewSync("scope", token).value().state)
        assertEquals(RoomCapacity(1, 0, 1), l.capacitySnapshot())
        l.releaseSync("scope", token)
        assertEquals(RoomCapacity(1, 0, 0), l.capacitySnapshot())
    }

    @Test fun enteredSyncCancellationExpiryAndPolicyRevocationWaitForRealClose() {
        for (case in 0..4) {
            now = 0L
            val l = ledger().apply { publishSyncScope("scope") }
            val token = "a".repeat(64)
            val query = RoomAdmissionLedger.SYNC_QUERY_PREFIX + token
            l.reserveSync("scope", token).value()
            val r = runtime()
            r.forOwner("p") { true }.register("check") { _, completion -> completion.complete(ConnectionAdmissionDecision.Allow) }
            val gate = LedgerRegistrationAdmission(l, r, nanoTime = { now })
            val ticket = gate.enqueue(attempt(query = query))
            r.step(); r.step(); ticket.poll(); r.step(); r.step()
            assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
            assertNull(gate.beforeRegister(ConnectionId("a"), query))
            when (case) {
                0 -> ticket.cancel()
                1 -> now = Duration.ofSeconds(5).toNanos()
                2 -> r.revokeOwner("p")
                3 -> l.releaseSync("scope", token)
                else -> now = Duration.ofSeconds(90).toNanos()
            }
            assertFalse(gate.registered(ConnectionId("a")))
            assertFalse(ticket.validateAllow())
            assertEquals(RoomCapacity(1, 0, 1), l.capacitySnapshot(), "case=$case")
            assertEquals(1, l.syncPendingCount())
            assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.tryBeginStart())
            assertFalse(l.startInProgress())
            assertTrue(l.claimDirect(ConnectionRef(room, ConnectionId("a"))) is RoomResult.Rejected)
            assertEquals(RoomResult.Rejected(RoomFailure.FULL), l.reserveSync("scope", "b".repeat(64)))
            assertFalse(gate.addExistingSlot { fail("Seat must wait for native close") })
            gate.closed(ConnectionId("a"))
            gate.closed(ConnectionId("a"))
            assertEquals(RoomCapacity(1, 0, 0), l.capacitySnapshot())
            assertTrue(l.reserveSync("scope", "b".repeat(64)) is RoomResult.Value)
        }
    }

    @Test fun enteredOrdinaryAndHandoffCancellationAlsoWaitForRetirement() {
        for (handoff in listOf(false, true)) {
            now = 0L
            val l = ledger()
            val query = if (handoff) l.reserve(ReservationRequest(TransferId("transfer"), connection("entry"), room,
                CompatibilityKey("p", "c"), testBudget)).result().value().token.value else null
            val gate = LedgerRegistrationAdmission(l, nanoTime = { now })
            val ticket = gate.enqueue(attempt(query = query))
            assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
            assertNull(gate.beforeRegister(ConnectionId("a"), query))
            ticket.cancel()
            assertFalse(gate.registered(ConnectionId("a")))
            assertEquals(RoomCapacity(1, 0, 1), l.capacitySnapshot())
            assertEquals(0, l.syncPendingCount())
            now = Duration.ofMinutes(11).toNanos()
            l.maintain()
            assertEquals(RoomCapacity(1, 0, 1), l.capacitySnapshot())
            assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.tryBeginStart())
            assertFalse(l.startInProgress())
            assertTrue(l.claimDirect(ConnectionRef(room, ConnectionId("a"))) is RoomResult.Rejected)
            gate.closed(ConnectionId("a"))
            assertEquals(RoomCapacity(1, 0, 0), l.capacitySnapshot())
        }
    }

    @Test fun expiredOrdinaryAndHandoffClaimsRemainOwnedWhenTicketCancellationArrivesLate() {
        for (handoff in listOf(false, true)) {
            now = 0L
            val l = ledger()
            val query = if (handoff) l.reserve(ReservationRequest(TransferId("transfer"), connection("entry"), room,
                CompatibilityKey("p", "c"), testBudget)).result().value().token.value else null
            val gate = LedgerRegistrationAdmission(l, nanoTime = { now })
            val ticket = gate.enqueue(attempt(query = query))
            assertEquals(DeferredRegistrationDecision.Allow, ticket.poll())
            assertNull(gate.beforeRegister(ConnectionId("a"), query))
            now = if (handoff) testBudget.duration.toNanos() else Duration.ofSeconds(30).toNanos()
            // Expiry is observed before the delayed cancellation/registration callbacks arrive.
            l.capacitySnapshot()
            ticket.cancel()
            assertFalse(gate.registered(ConnectionId("a")))
            assertFalse(ticket.validateAllow())
            assertEquals(RoomCapacity(1, 0, 1), l.capacitySnapshot(), "handoff=$handoff")
            assertFalse(gate.addExistingSlot { fail("Expired registration still owns a native slot") })
            now = Duration.ofMinutes(11).toNanos()
            l.maintain()
            assertEquals(RoomCapacity(1, 0, 1), l.capacitySnapshot())
            assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), l.tryBeginStart())
            gate.closed(ConnectionId("a"))
            gate.closed(ConnectionId("a"))
            assertEquals(RoomCapacity(1, 0, 0), l.capacitySnapshot())
            assertEquals(RoomResult.Value(Unit), l.claimDirect(ConnectionRef(room, ConnectionId("next"))))
        }
    }

}
