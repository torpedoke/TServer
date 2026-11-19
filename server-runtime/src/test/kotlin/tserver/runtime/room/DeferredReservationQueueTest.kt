package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.room.*
import java.time.Duration

class DeferredReservationQueueTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("target"))
    private val sourceRoom = room.copy(instance = RoomInstanceId("source"))
    private val compatibility = CompatibilityKey("protocol", "content")
    private val endpoint = RedirectEndpoint("localhost", 5123)
    private var now = 0L
    private fun ledger(capacity: Int = 1) = RoomAdmissionLedger(room, compatibility, endpoint, capacity,
        accepting = true, mode = AdmissionMode.OPEN, nanoTime = { now })
    private fun request(id: String = "one") = ReservationRequest(TransferId(id), ConnectionRef(sourceRoom, ConnectionId(id)),
        room, compatibility, RequestBudget(Duration.ofSeconds(10)))
    private fun runtime() = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId("plugin", "check"))),
        supported = true, nanoTime = { now }).also {
        it.attach(MessageScope("session", "instance", 1, RoomPhase.LOBBY), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1,
            Duration.ofSeconds(30))
    }
    @Test fun httpSubmissionNeverEvaluatesAndOriginalTtlIsConsumed() {
        val l = ledger(); val q = DeferredReservationQueue(l, nanoTime = { now }); val r = runtime()
        var calls = 0; var completion: ConnectionAdmissionCompletion? = null
        r.forOwner("plugin") { true }.register("check") { facts, c ->
            calls++; assertEquals(ConnectionAdmissionStage.RESERVE, facts.stage)
            assertNull(facts.connection); assertNull(facts.identity.verifiedSubject); completion = c
        }
        q.attach(r)
        Thread { assertNull(q.submit("op", request())) }.apply { start(); join() }
        assertEquals(0, calls); assertEquals(0, l.capacitySnapshot().pending)
        q.step(); r.step(); assertEquals(1, calls)
        now = Duration.ofSeconds(7).toNanos()
        completion!!.complete(ConnectionAdmissionDecision.Allow); r.step(); q.step()
        val result = q.status("op") as RoomResult.Value
        assertEquals(1, l.capacitySnapshot().pending)
        now = Duration.ofSeconds(10).toNanos()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_FOUND), l.claim(result.value.token, ConnectionRef(room, ConnectionId("late"))))
        assertEquals(ReservationState.EXPIRED, (l.lookup(room, TransferId("one")).poll() as RoomResult.Value).value.state)
    }
    @Test fun observerReceivesGrantedOnlyAfterReservationCommit() {
        val l = ledger(); val q = DeferredReservationQueue(l, nanoTime = { now }); val r = runtime()
        val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("plugin") { true }.register("check", { _, completion ->
            completion.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        q.attach(r)
        q.submit("op", request()); q.step(); r.step(); r.step()
        assertTrue(outcomes.isEmpty())
        q.step()
        assertEquals(1, l.capacitySnapshot().pending)
        assertTrue(outcomes.isEmpty(), "policy Allow is not a completed reservation")
        r.step()
        assertEquals(ConnectionAdmissionOutcomeState.GRANTED, outcomes.single().state)
        assertEquals(ConnectionAdmissionStage.RESERVE, outcomes.single().stage)
        assertNull(outcomes.single().connection)
        assertEquals(request().source, outcomes.single().source)
    }

    @Test fun cancelBeforeGrantInvalidatesLateAllow() {
        val l = ledger(); val q = DeferredReservationQueue(l, nanoTime = { now }); val r = runtime()
        var done: ConnectionAdmissionCompletion? = null
        r.forOwner("plugin") { true }.register("check") { _, c -> done = c }; q.attach(r)
        q.submit("op", request()); q.step(); r.step()
        assertEquals(RoomResult.Value(Unit), q.cancel(TransferId("one")))
        assertFalse(done!!.complete(ConnectionAdmissionDecision.Allow)); r.step(); q.step()
        assertEquals(0, l.capacitySnapshot().pending)
        assertTrue(q.status("op") is RoomResult.Rejected)
    }
    @Test fun queueFullConflictDeadlineAndUnsupportedHaveQueryableOutcomes() {
        val l = ledger(); val q = DeferredReservationQueue(l, policiesRequired = true, maxPending = 1, nanoTime = { now })
        assertNull(q.submit("op", request()))
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), q.submit("op", request("changed")))
        assertEquals(RoomResult.Rejected(RoomFailure.LIMIT_REACHED), q.submit("op2", request("two")))
        q.step(); assertEquals(RoomResult.Rejected(RoomFailure.UNSUPPORTED), q.status("op"))
        val other = DeferredReservationQueue(l, nanoTime = { now }); other.submit("late", request("late"))
        now = Duration.ofSeconds(10).toNanos(); other.step()
        assertEquals(RoomResult.Rejected(RoomFailure.EXPIRED), other.status("late"))
    }
    @Test fun allowDoesNotBypassFinalCapacityOrKickAdmittedPlayer() {
        val l = ledger(); val q = DeferredReservationQueue(l, nanoTime = { now }); val r = runtime()
        r.forOwner("plugin") { true }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }; q.attach(r)
        q.submit("op1", request("one")); q.submit("op2", request("two")); q.step(); r.step(); r.step(); q.step()
        assertTrue(q.status("op1") is RoomResult.Value)
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), q.status("op2"))
        val grant = (q.status("op1") as RoomResult.Value).value; val conn = ConnectionRef(room, ConnectionId("actual"))
        assertTrue(l.claim(grant.token, conn) is RoomResult.Value)
        assertEquals(RoomResult.Value(Unit), l.admit(conn))
        l.publish(false, 0); r.revokeOwner("plugin"); r.step()
        assertEquals(1, l.capacitySnapshot().occupied)
        assertEquals(RoomResult.Value(Unit), l.admit(conn))
    }
    @Test fun finalGrantRetainsOriginalFingerprintAndRejectsOldToken() {
        val l = ledger(); val req = request()
        val grant = (l.reserveWithRemaining(req, Duration.ofSeconds(2)).poll() as RoomResult.Value).value
        assertEquals(RoomResult.Value(grant), l.reserveWithRemaining(req, Duration.ofSeconds(1)).poll())
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), l.reserve(req.copy(budget = RequestBudget(Duration.ofSeconds(9)))).poll())
        now = Duration.ofSeconds(2).toNanos()
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_FOUND), l.claim(grant.token, ConnectionRef(room, ConnectionId("old"))))
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), l.claim(grant.token, ConnectionRef(sourceRoom, ConnectionId("old"))))
    }

    @Test fun submitRecoversFullHistoryAfterTenMinutesAndRetiresBothIndexes() {
        val q = DeferredReservationQueue(ledger(), policiesRequired = true, maxPending = 1, maxHistory = 1,
            nanoTime = { now })
        val req = request()
        assertNull(q.submit("old", req))
        q.step()
        assertEquals(RoomResult.Rejected(RoomFailure.UNSUPPORTED), q.status("old"))
        now = Duration.ofMinutes(10).toNanos() - 1
        assertEquals(RoomResult.Rejected(RoomFailure.LIMIT_REACHED), q.submit("other", request("other")))
        now++
        // A different operation can reuse the transfer only if both indexes have been retired.
        assertNull(q.submit("replacement", req))
        assertFalse(q.contains("old"))
        assertNull(q.status("old"))
        assertTrue(q.contains("replacement"))
        q.step()
        assertEquals(RoomResult.Rejected(RoomFailure.UNSUPPORTED), q.status("replacement"))
    }

    @Test fun cancelledHistoryIsRetiredByStepWithoutAnotherSubmission() {
        val q = DeferredReservationQueue(ledger(), maxPending = 1, maxHistory = 1, nanoTime = { now })
        val req = request()
        assertNull(q.submit("op", req))
        assertEquals(RoomResult.Value(Unit), q.cancel(req.transfer))
        assertEquals(RoomResult.Rejected(RoomFailure.INVALID_STATE), q.status("op"))
        now = Duration.ofMinutes(10).toNanos() - 1
        q.step()
        assertTrue(q.contains("op"))
        now++
        q.step()
        assertFalse(q.contains("op"))
        assertNull(q.status("op"))
        assertNull(q.submit("op", request("changed")))
    }

    @Test fun confirmedReleaseRetiresPendingAndDetachesOldPolicyRuntime() {
        val l = ledger()
        val q = DeferredReservationQueue(l, nanoTime = { now })
        val oldRuntime = runtime()
        var oldCalls = 0
        oldRuntime.forOwner("plugin") { true }.register("check") { _, _ -> oldCalls++ }
        q.attach(oldRuntime)
        assertNull(q.submit("old", request()))

        q.resetAfterConfirmedRoomRelease()
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), q.status("old"))
        assertTrue(q.contains("old"))
        now += Duration.ofMinutes(1).toNanos()
        q.step()
        assertEquals(0, oldCalls)

        val newRuntime = runtime()
        var newCalls = 0
        newRuntime.forOwner("plugin") { true }.register("check") { _, completion ->
            newCalls++
            completion.complete(ConnectionAdmissionDecision.Allow)
        }
        q.attach(newRuntime)
        assertNull(q.submit("new", request("new")))
        q.step()
        newRuntime.step()
        newRuntime.step()
        q.step()
        assertTrue(q.status("new") is RoomResult.Value)
        assertEquals(1, newCalls)
    }

    @Test fun duplicateQueriesAndConflictsPreserveOriginalRetentionDeadline() {
        val q = DeferredReservationQueue(ledger(), policiesRequired = true, maxPending = 1, maxHistory = 1,
            nanoTime = { now })
        val req = request()
        val denied = RoomResult.Rejected(RoomFailure.UNSUPPORTED)
        val conflict = RoomResult.Rejected(RoomFailure.KEY_CONFLICT)
        assertNull(q.submit("op", req))
        q.step()
        for (minute in listOf(5L, 9L)) {
            now = Duration.ofMinutes(minute).toNanos()
            assertEquals(denied, q.status("op"))
            assertTrue(q.contains("op"))
            assertEquals(denied, q.submit("op", req))
            assertEquals(conflict, q.submit("op", request("changed")))
            assertEquals(conflict, q.submit("other", req))
            assertEquals(conflict, q.submit("op", req.copy(budget = RequestBudget(Duration.ofSeconds(9)))))
        }
        now = Duration.ofMinutes(10).toNanos()
        assertNull(q.submit("other", req))
        assertFalse(q.contains("op"))
    }

    @Test fun successfulGrantRetiresWithLedgerHistoryAndDoesNotReplayOldToken() {
        val l = ledger()
        val q = DeferredReservationQueue(l, maxPending = 1, maxHistory = 1, nanoTime = { now })
        val req = request()
        assertNull(q.submit("op", req))
        q.step()
        val first = (q.status("op") as RoomResult.Value).value
        now = Duration.ofMinutes(9).toNanos()
        assertEquals(RoomResult.Value(first), q.submit("op", req))
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), q.submit("other", req))
        now = Duration.ofMinutes(10).toNanos()
        l.maintain()
        q.step()
        assertFalse(q.contains("op"))
        assertNull(q.submit("other", req))
        q.step()
        val second = (q.status("other") as RoomResult.Value).value
        assertNotEquals(first.id, second.id)
        assertNotEquals(first.token, second.token)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_FOUND),
            l.claim(first.token, ConnectionRef(room, ConnectionId("stale"))))
    }

    @Test fun lateStatusExpiryStartsAFullRetentionWindowAtTheKnownOutcome() {
        val q = DeferredReservationQueue(ledger(), maxPending = 1, maxHistory = 1, nanoTime = { now })
        val req = request().copy(budget = RequestBudget(Duration.ofMinutes(5)))
        assertNull(q.submit("op", req))
        now = Duration.ofMinutes(6).toNanos()
        val expired = RoomResult.Rejected(RoomFailure.EXPIRED)
        assertEquals(expired, q.status("op"))
        now = Duration.ofMinutes(16).toNanos() - 1
        q.step()
        assertEquals(expired, q.submit("op", req))
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), q.submit("other", req))
        now++
        q.step()
        assertFalse(q.contains("op"))
        assertNull(q.submit("other", req))
    }

    @Test fun pendingHistoryCannotBeEvictedBeforeItsOutcomeIsDetermined() {
        val q = DeferredReservationQueue(ledger(), maxPending = 1, maxHistory = 1, nanoTime = { now })
        val req = request().copy(budget = RequestBudget(Duration.ofMinutes(5)))
        assertNull(q.submit("op", req))
        now = Duration.ofMinutes(11).toNanos()
        // Maintenance must not silently drop even an overdue request before publishing expiry.
        assertEquals(RoomResult.Rejected(RoomFailure.LIMIT_REACHED), q.submit("other", request("other")))
        assertTrue(q.contains("op"))
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), q.submit("other", req))
        q.step()
        assertEquals(RoomResult.Rejected(RoomFailure.EXPIRED), q.status("op"))
        assertEquals(RoomResult.Rejected(RoomFailure.LIMIT_REACHED), q.submit("other", request("other")))
        now += Duration.ofMinutes(10).toNanos()
        q.step()
        assertFalse(q.contains("op"))
        assertNull(q.submit("other", req))
    }

    @Test fun retirementOfOldTerminalHistoryPreservesAnotherActiveRequest() {
        val q = DeferredReservationQueue(ledger(), maxPending = 2, maxHistory = 2, nanoTime = { now })
        val retired = request("retired")
        assertNull(q.submit("retired", retired))
        assertEquals(RoomResult.Value(Unit), q.cancel(retired.transfer))
        now = Duration.ofMinutes(9).toNanos()
        val active = request("active").copy(budget = RequestBudget(Duration.ofMinutes(5)))
        assertNull(q.submit("active", active))
        now = Duration.ofMinutes(10).toNanos()
        assertNull(q.submit("replacement", retired))
        assertFalse(q.contains("retired"))
        assertTrue(q.contains("active"))
        assertNull(q.status("active"))
        assertNull(q.submit("active", active))
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), q.submit("another", active))
        q.step()
        assertTrue(q.status("active") is RoomResult.Value)
        assertEquals(RoomResult.Rejected(RoomFailure.FULL), q.status("replacement"))
    }

    @Test fun unknownOutcomesNeverRetireOrPermitAutomaticReplay() {
        for (uncertain in listOf(RoomResult.Unknown, RoomResult.Rejected(RoomFailure.OUTCOME_UNKNOWN))) {
            now = 0
            val l = ledger()
            val q = DeferredReservationQueue(l, maxPending = 1, maxHistory = 1, nanoTime = { now })
            val req = request()
            assertNull(q.submit("op", req))
            publishUncertainResult(q, "op", uncertain)
            now = Duration.ofMinutes(30).toNanos()
            repeat(2) {
                q.step()
                assertEquals(uncertain, q.status("op"))
                assertTrue(q.contains("op"))
                assertEquals(uncertain, q.submit("op", req))
                assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), q.submit("other", req))
                assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), q.submit("op", request("changed")))
                assertEquals(RoomResult.Rejected(RoomFailure.LIMIT_REACHED), q.submit("other", request("other")))
                assertEquals(0, l.capacitySnapshot().pending)
                assertTrue(l.snapshots().isEmpty())
                now += Duration.ofMinutes(30).toNanos()
            }
        }
    }

    // The concrete local ledger completes synchronously. Inject the two uncertain publication
    // results through the real publisher to check retention without adding a production test hook.
    private fun publishUncertainResult(q: DeferredReservationQueue, operationId: String,
        result: RoomResult<ReservationGrant>) {
        val lock = DeferredReservationQueue::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(q)
        synchronized(lock) {
            val records = DeferredReservationQueue::class.java.getDeclaredField("records").apply { isAccessible = true }
                .get(q) as Map<*, *>
            val record = requireNotNull(records[operationId])
            DeferredReservationQueue::class.java.getDeclaredMethod("complete", record.javaClass, RoomResult::class.java)
                .apply { isAccessible = true }.invoke(q, record, result)
        }
    }

    @Test fun oneStepCompletesAtMostEightReservationsAndLaterStepsKeepProgressing() {
        val l = ledger(capacity = 17)
        val q = DeferredReservationQueue(l, nanoTime = { now })
        val operations = (1..17).map { "op-$it" }
        operations.forEach { assertNull(q.submit(it, request(it))) }
        var completed = 0
        repeat(operations.size) {
            q.step()
            val next = operations.count { q.status(it) is RoomResult.Value }
            if (completed < operations.size) {
                assertTrue(next - completed in 1..8, "Each step must make bounded progress")
            } else assertEquals(completed, next)
            completed = next
            assertEquals(completed, l.capacitySnapshot().pending)
        }
        assertEquals(operations.size, completed)
    }

    @Test fun waitingPoliciesDoNotStarveLaterReservations() {
        val l = ledger()
        val q = DeferredReservationQueue(l, nanoTime = { now })
        val r = runtime()
        val waiting = (1..8).map { "waiting-$it" }
        val calls = mutableMapOf<ConnectionId, Int>()
        r.forOwner("plugin") { true }.register("check") { facts, completion ->
            val source = requireNotNull(facts.source).id
            calls[source] = (calls[source] ?: 0) + 1
            if (source == ConnectionId("ready")) completion.complete(ConnectionAdmissionDecision.Allow)
        }
        q.attach(r)
        waiting.forEach { assertNull(q.submit(it, request(it))) }
        q.step()
        r.step()
        assertEquals(8, calls.size)
        assertTrue(r.history().all { it.state == ConnectionAdmissionState.WAITING })
        assertEquals(0, l.capacitySnapshot().pending)

        // The earlier policies deliberately never complete. The new request must still be evaluated.
        val ready = request("ready")
        assertNull(q.submit("ready", ready))
        repeat(4) {
            q.step()
            r.step()
            r.step()
        }
        q.step()
        val grant = q.status("ready")
        assertTrue(grant is RoomResult.Value, "A ready request must not wait for the first eight policies")
        waiting.forEach { assertNull(q.status(it)) }
        assertEquals(9, calls.size)
        assertTrue(calls.values.all { it == 1 }, "Rotation must not invoke a policy twice")
        assertEquals(1, l.capacitySnapshot().pending)
        assertEquals(grant, q.submit("ready", ready))
        assertEquals(RoomResult.Rejected(RoomFailure.KEY_CONFLICT), q.submit("ready", request("changed")))
    }

}
