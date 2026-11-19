package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.room.*
import java.time.Duration

class ConnectionAdmissionRuntimeTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("target"))
    private fun scope(gen: Long = 1) = MessageScope("session", "instance", gen, RoomPhase.LOBBY)
    private fun connection(id: String) = ConnectionRef(room, ConnectionId(id))
    private var now = 0L
    private fun runtime(max: Int = 64, bytes: Int = 262144, supported: Boolean = true) =
        ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId("plugin", "check"))), supported,
            maxPending = max, maxPendingBytes = bytes, nanoTime = { now }).also {
            it.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
        }
    private fun request(id: String, timeout: Duration = Duration.ofSeconds(3), binding: String = "") =
        ConnectionAdmissionRequest(id, room, connection = connection(id), stage = ConnectionAdmissionStage.DIRECT,
            identity = AdmissionIdentity(declaredName = id, trust = AdmissionIdentityTrust.CLIENT_DECLARED), timeout = timeout, binding = binding)

    @Test fun differentApplicantsAndNextBoundary() {
        val r = runtime()
        r.forOwner("plugin") { true }.register("check") { facts, done ->
            assertNull(facts.identity.verifiedSubject)
            assertEquals(AdmissionIdentityTrust.CLIENT_DECLARED, facts.identity.trust)
            done.complete(if (facts.connection == connection("yes")) ConnectionAdmissionDecision.Allow
                else ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY))
        }
        val yes = request("yes"); val no = request("no")
        Thread { r.submit(yes); r.submit(no) }.apply { start(); join() }
        r.step()
        assertEquals(ConnectionAdmissionState.WAITING, r.status("yes")!!.state)
        r.step()
        assertEquals(ConnectionAdmissionState.ALLOWED, r.status("yes")!!.state)
        assertEquals(ConnectionAdmissionState.DENIED, r.status("no")!!.state)
        assertTrue(r.consume(yes)); assertFalse(r.consume(yes))
    }
    @Test fun unverifiedDeclarationsCannotBeAuthenticated() {
        assertThrows(IllegalArgumentException::class.java) { AdmissionIdentity(verifiedSubject = "client") }
        assertThrows(IllegalArgumentException::class.java) { AdmissionIdentity(trust = AdmissionIdentityTrust.AUTHENTICATED) }
        assertNull(AdmissionIdentity(observedAddress = "127.0.0.1", trust = AdmissionIdentityTrust.HOST_OBSERVED).verifiedSubject)
    }
    @Test fun boundedCountsBytesAndConflicts() {
        val r = runtime(max = 1)
        r.forOwner("plugin") { true }.register("check") { _, _ -> }
        val first = request("one")
        assertEquals(ConnectionAdmissionState.QUEUED, r.submit(first).state)
        now += 1_000_000
        assertEquals(r.status("one")!!.remaining, r.submit(first).remaining)
        assertEquals(ConnectionAdmissionReason.CONFLICT, r.submit(first.copy(binding = "changed")).reason)
        assertEquals(ConnectionAdmissionReason.QUEUE_FULL, r.submit(request("two")).reason)
        assertEquals(ConnectionAdmissionReason.QUEUE_FULL, runtime(bytes = 512).submit(request("bytes", binding = "large")).reason)
    }
    @Test fun fixedDeadlineAndOffThreadCompletion() {
        val r = runtime(); var done: ConnectionAdmissionCompletion? = null
        r.forOwner("plugin") { true }.register("check") { _, c -> done = c }
        val req = request("one")
        r.submit(req); r.step()
        var accepted = true
        Thread { accepted = done!!.complete(ConnectionAdmissionDecision.Allow) }.apply { start(); join() }
        assertFalse(accepted)
        now = req.timeout.toNanos()
        assertFalse(done!!.complete(ConnectionAdmissionDecision.Allow))
        assertTrue(done!!.cancellation.isCancellationRequested())
        assertEquals(ConnectionAdmissionState.EXPIRED, r.status("one")!!.state)
        assertEquals(ConnectionAdmissionState.EXPIRED, r.submit(req).state)
    }
    @Test fun disconnectRevocationAndPublicationReplacementInvalidate() {
        for (mode in 0..2) {
            val r = runtime(); var done: ConnectionAdmissionCompletion? = null
            val reg = r.forOwner("plugin") { true }.register("check") { _, c -> done = c }
            r.submit(request("one")); r.step()
            when (mode) {
                0 -> r.disconnected(connection("one"))
                1 -> r.revokeOwner("plugin")
                else -> { reg.close(); r.forOwner("plugin") { true }.register("check") { _, _ -> } }
            }
            assertFalse(done!!.complete(ConnectionAdmissionDecision.Allow))
            r.step()
            assertNotEquals(ConnectionAdmissionState.ALLOWED, r.status("one")!!.state)
        }
    }
    @Test fun staleScopeAndFrozenSampleRejectLateEvidence() {
        val r = runtime(); var done: ConnectionAdmissionCompletion? = null
        r.forOwner("plugin") { true }.register("check") { _, c -> done = c }
        r.submit(request("one")); r.step()
        r.attach(scope(2), GamePhase.LOBBY, RoomSampleQuality.FRESH, 2)
        assertFalse(done!!.complete(ConnectionAdmissionDecision.Allow))
        assertEquals(ConnectionAdmissionState.STALE, r.status("one")!!.state)
        val long = request("long", Duration.ofSeconds(20))
        r.submit(long); r.step(); now = Duration.ofSeconds(6).toNanos()
        r.attach(scope(2), GamePhase.LOBBY, RoomSampleQuality.FRESH, 3)
        assertEquals(ConnectionAdmissionReason.FACTS_UNAVAILABLE, r.status("long")!!.reason)
    }
    @Test fun unsupportedAndMissingProviderFailClosed() {
        assertThrows(IllegalStateException::class.java) { runtime(supported = false).validateSelection() }
        assertEquals(ConnectionAdmissionReason.UNSUPPORTED, runtime(supported = false).submit(request("one")).reason)
        val r = runtime(); r.submit(request("one")); r.step()
        assertEquals(ConnectionAdmissionReason.PROVIDER_UNAVAILABLE, r.status("one")!!.reason)
    }
    @Test fun stageAndBindingCannotReuseAllowAndHistoryIsDetached() {
        val r = runtime(); r.forOwner("plugin") { true }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
        val req = request("one", binding = "token-old")
        r.submit(req); r.step(); r.step()
        assertFalse(r.consume(req.copy(stage = ConnectionAdmissionStage.FINAL_REGISTER)))
        assertFalse(r.consume(req.copy(binding = "token-new")))
        val before = r.history(); r.cancel("one")
        assertEquals(ConnectionAdmissionState.ALLOWED, before.single().state)
        assertEquals(ConnectionAdmissionState.CANCELLED, r.status("one")!!.state)
    }
    @Test fun handlerFailureAndInactiveLeaseDoNotAllow() {
        val r = runtime(); r.forOwner("plugin") { true }.register("check") { _, c ->
            c.complete(ConnectionAdmissionDecision.Allow); throw IllegalStateException("after vote")
        }
        r.submit(request("one")); r.step(); r.step()
        assertEquals(ConnectionAdmissionReason.HANDLER_FAILED, r.status("one")!!.reason)
        val q = runtime(); var active = true
        q.forOwner("plugin") { active }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
        q.submit(request("two")); q.step(); active = false; q.step()
        assertEquals(ConnectionAdmissionReason.PROVIDER_UNAVAILABLE, q.status("two")!!.reason)
    }
    @Test fun providerIntersectionAndCallbackBudget() {
        val r = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId("p", "one"), PolicyId("p", "two"))),
            supported = true, maxRequestsPerStep = 1, nanoTime = { now })
        r.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
        var calls = 0
        r.forOwner("p") { true }.register("one") { _, c -> calls++; c.complete(ConnectionAdmissionDecision.Allow) }
        r.forOwner("p") { true }.register("two") { _, c -> calls++; c.complete(ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY)) }
        r.submit(request("one")); r.step(); assertEquals(1, calls)
        r.step(); assertEquals(2, calls); assertEquals(ConnectionAdmissionState.WAITING, r.status("one")!!.state)
        r.step(); assertEquals(ConnectionAdmissionState.DENIED, r.status("one")!!.state)
    }
    @Test fun historyCapacityCannotForgetActiveOrRecentEvidence() {
        val r = ConnectionAdmissionRuntime(room, maxPending = 1, maxHistory = 1, supported = true, nanoTime = { now })
        r.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
        val first = request("one"); r.submit(first); r.step()
        assertTrue(r.consume(first))
        assertEquals(ConnectionAdmissionReason.QUEUE_FULL, r.submit(request("two")).reason)
        now = Duration.ofMinutes(5).toNanos()
        r.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, 2)
        assertEquals(ConnectionAdmissionState.QUEUED, r.submit(request("two")).state)
        assertNull(r.status("one"))
    }
    @Test fun configurationAndRoomBindingInvalidateEvidence() {
        val r = runtime()
        r.forOwner("plugin") { true }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
        val req = request("one"); r.submit(req); r.step(); r.step()
        r.select(ConnectionAdmissionSelection())
        assertFalse(r.consume(req))
        assertEquals(ConnectionAdmissionState.STALE, r.status("one")!!.state)
        assertEquals(ConnectionAdmissionReason.STALE, r.submit(request("wrong").copy(target = room.copy(instance = RoomInstanceId("other")))).reason)
    }
    @Test fun factGapImmediatelyCancelsQueuedVotesAndNeverRevivesThem() {
        val r = runtime(); val completions = mutableMapOf<String, ConnectionAdmissionCompletion>()
        r.forOwner("plugin") { true }.register("check") { f, c -> completions[f.requestId] = c }
        val req = request("one"); r.submit(req); r.step()
        assertTrue(completions.getValue("one").complete(ConnectionAdmissionDecision.Allow))
        r.invalidateFacts()
        assertEquals(ConnectionAdmissionReason.FACTS_UNAVAILABLE, r.status("one")!!.reason)
        assertTrue(completions.getValue("one").cancellation.isCancellationRequested())
        assertFalse(completions.getValue("one").complete(ConnectionAdmissionDecision.Allow))
        assertFalse(r.consume(req)); assertFalse(r.validate(req))
        r.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, 2)
        r.step()
        assertEquals(ConnectionAdmissionState.DENIED, r.submit(req).state)
        assertFalse(r.validate(req))
    }
    @Test fun factGapAlsoRevokesAllowedConsumedAndUnevaluatedEvidence() {
        for (mode in 0..2) {
            val r = runtime(); var calls = 0
            r.forOwner("plugin") { true }.register("check") { _, c -> calls++; c.complete(ConnectionAdmissionDecision.Allow) }
            val req = request("one"); r.submit(req)
            if (mode != 0) { r.step(); r.step() }
            if (mode == 2) assertTrue(r.consume(req))
            r.invalidateFacts()
            assertFalse(r.validate(req)); assertFalse(r.consume(req))
            r.step(); assertEquals(if (mode == 0) 0 else 1, calls)
            r.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, 2)
            assertFalse(r.validate(req))
            assertEquals(ConnectionAdmissionReason.FACTS_UNAVAILABLE, r.status("one")!!.reason)
        }
    }
    @Test fun nonFreshAttachCannotReviveEvidenceAndFrozenDeadlineCannotSlide() {
        for (quality in listOf(RoomSampleQuality.FAILED, RoomSampleQuality.STALE, RoomSampleQuality.NEVER_SAMPLED)) {
            val r = runtime()
            r.forOwner("plugin") { true }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
            val req = request("one"); r.submit(req); r.step(); r.step()
            r.attach(scope(), GamePhase.LOBBY, quality, 2)
            assertFalse(r.validate(req))
            r.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, 3)
            assertFalse(r.validate(req))
        }
        val r = runtime(); var done: ConnectionAdmissionCompletion? = null
        r.forOwner("plugin") { true }.register("check") { _, c -> done = c }
        val req = request("long", Duration.ofSeconds(20)); r.submit(req); r.step()
        for (second in 1L..5L) {
            now = Duration.ofSeconds(second).toNanos()
            r.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, second + 1)
        }
        assertFalse(done!!.complete(ConnectionAdmissionDecision.Allow))
        assertEquals(ConnectionAdmissionReason.FACTS_UNAVAILABLE, r.status("long")!!.reason)
    }
    @Test fun selectionDefensiveCopiesAndQueriesNeverCallActiveUnderMetadataLock() {
        val mutable = linkedSetOf(PolicyId("plugin", "check"))
        val selection = ConnectionAdmissionSelection(mutable)
        mutable.clear()
        assertEquals(setOf(PolicyId("plugin", "check")), selection.policies)
        assertThrows(UnsupportedOperationException::class.java) { (selection.policies as MutableSet).clear() }
        val copyInput = linkedSetOf(PolicyId("plugin", "other")); val copied = selection.copy(copyInput); copyInput.clear()
        assertEquals(setOf(PolicyId("plugin", "other")), copied.policies)
        val r = runtime(); val field = ConnectionAdmissionRuntime::class.java.getDeclaredField("lock").apply { isAccessible = true }
        val metadataLock = field.get(r); val thread = Thread.currentThread(); var activeCalls = 0
        r.forOwner("plugin") {
            assertFalse(Thread.holdsLock(metadataLock)); assertSame(thread, Thread.currentThread()); activeCalls++; true
        }.register("check") { _, c -> c.complete(ConnectionAdmissionDecision.Allow) }
        val req = request("one"); r.submit(req); r.step(); r.step(); r.validateSelection()
        val before = activeCalls
        Thread { r.status("one"); r.history(); r.validate(req); r.consume(req); r.disconnected(req.connection!!) }.apply { start(); join() }
        assertEquals(before, activeCalls)
    }
    @Test fun revokeImmediatelyInvalidatesSubmittedVoteAndLateAllowWithoutAnotherStep() {
        val r = runtime(); var done: ConnectionAdmissionCompletion? = null
        r.forOwner("plugin") { true }.register("check") { _, c -> done = c }
        val req = request("one"); r.submit(req); r.step()
        assertTrue(done!!.complete(ConnectionAdmissionDecision.Allow))
        r.revokeOwner("plugin")
        assertFalse(done!!.complete(ConnectionAdmissionDecision.Allow))
        assertTrue(done!!.cancellation.isCancellationRequested())
        assertFalse(r.validate(req)); assertEquals(ConnectionAdmissionState.STALE, r.status("one")!!.state)
    }
    @Test fun legacyRegistrationDoesNotReserveOutcomeDelivery() {
        val r = runtime()
        r.forOwner("plugin") { true }.register("check") { _, done ->
            done.complete(ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY))
        }
        r.submit(request("legacy")); r.step(); r.step()
        val outcomes = ConnectionAdmissionRuntime::class.java.getDeclaredField("pendingOutcomes").apply { isAccessible = true }
        assertTrue((outcomes.get(r) as Collection<*>).isEmpty())
        assertEquals(ConnectionAdmissionState.DENIED, r.status("legacy")!!.state)
    }

    @Test fun observedAttemptUsesStableIdAndWaitsForRealAdmission() {
        val r = runtime(); val factsSeen = mutableListOf<ConnectionAdmissionFacts>(); val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("plugin") { true }.register("check", { facts, done ->
            factsSeen += facts
            done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        val first = request("one")
        r.submit(first); r.step(); r.step(); assertTrue(r.consume(first))
        val final = first.copy(requestId = "final-one", stage = ConnectionAdmissionStage.FINAL_REGISTER)
        r.submit(final); r.step(); r.step(); assertTrue(r.consume(final))
        assertEquals(listOf("one", "final-one"), factsSeen.map { it.requestId })
        assertEquals(listOf(first.attemptId, first.attemptId), factsSeen.map { it.attemptId })
        assertTrue(outcomes.isEmpty(), "policy Allow and CONSUMED are not admission outcomes")
        assertTrue(r.beginCommit(final))
        r.invalidateFacts()
        assertTrue(r.settle(final, ConnectionAdmissionOutcomeState.ADMITTED, admitted = final.connection))
        r.step()
        assertEquals(1, outcomes.size)
        assertEquals(ConnectionAdmissionOutcomeState.ADMITTED, outcomes.single().state)
        assertEquals(first.attemptId, outcomes.single().attemptId)
        assertEquals(final.connection, outcomes.single().connection)
        assertEquals(ConnectionAdmissionState.ADMITTED, r.status("final-one")!!.state)
    }

    @Test fun onlyProvidersAlreadyInvokedReceiveTerminalOutcome() {
        val ids = linkedSetOf(PolicyId("plugin", "first"), PolicyId("plugin", "second"))
        val r = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(ids), true,
            maxRequestsPerStep = 1, nanoTime = { now }).also {
            it.attach(scope(), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
        }
        val firstOutcomes = mutableListOf<ConnectionAdmissionOutcome>(); val secondOutcomes = mutableListOf<ConnectionAdmissionOutcome>()
        var secondEvaluated = false
        r.forOwner("plugin") { true }.register("first", { _, done ->
            done.complete(ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY))
        }, ConnectionAdmissionOutcomeListener { firstOutcomes += it })
        r.forOwner("plugin") { true }.register("second", { _, done ->
            secondEvaluated = true; done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { secondOutcomes += it })
        r.submit(request("denied")); r.step(); r.step(); r.step()
        assertFalse(secondEvaluated)
        assertEquals(1, firstOutcomes.size)
        assertEquals(ConnectionAdmissionOutcomeState.DENIED, firstOutcomes.single().state)
        assertTrue(secondOutcomes.isEmpty())
    }

    @Test fun disconnectBeforeRegistrationIsCancelled() {
        val r = runtime(); val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("plugin") { true }.register("check", { _, done ->
            done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        val request = request("disconnect")
        r.submit(request); r.step(); r.step(); assertTrue(r.consume(request))
        r.disconnected(request.connection!!)
        r.step()
        assertEquals(listOf(ConnectionAdmissionOutcomeState.CANCELLED), outcomes.map { it.state })
        assertEquals(ConnectionAdmissionState.CANCELLED, r.status("disconnect")!!.state)
    }

    @Test fun revokedProviderDropsQueuedOutcome() {
        val r = runtime(); val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        val registration = r.forOwner("plugin") { true }.register("check", { _, done ->
            done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        val request = request("revoked")
        r.submit(request); r.step(); r.step(); assertTrue(r.consume(request))
        r.disconnected(request.connection!!)
        registration.close()
        r.step()
        assertTrue(outcomes.isEmpty())
    }

    @Test fun consumedWithoutFinalStageExpiresWithoutStatusPolling() {
        val r = runtime(); val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("plugin") { true }.register("check", { _, done ->
            done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        val request = request("orphan", Duration.ofSeconds(2))
        r.submit(request); r.step(); r.step(); assertTrue(r.consume(request))
        now = Duration.ofSeconds(2).toNanos()
        r.step()
        assertEquals(ConnectionAdmissionState.EXPIRED, r.status("orphan")!!.state)
        r.step()
        assertEquals(ConnectionAdmissionOutcomeState.EXPIRED, outcomes.single().state)
    }

    @Test fun sampledScopeChangePublishesStaleOutcomeAtNextBoundary() {
        val r = runtime(); val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("plugin") { true }.register("check", { _, done ->
            done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        r.submit(request("scope")); r.step(); r.step()
        r.attach(scope(2), GamePhase.LOBBY, RoomSampleQuality.FRESH, 1)
        r.step(); r.step()
        assertEquals(listOf(ConnectionAdmissionOutcomeState.STALE), outcomes.map { it.state })
        assertEquals(ConnectionAdmissionReason.STALE, outcomes.single().reason)
    }

    @Test fun deadlinePublishesExpiredOnlyAfterPolicyWasEvaluated() {
        val r = runtime(); val outcomes = mutableListOf<ConnectionAdmissionOutcome>()
        r.forOwner("plugin") { true }.register("check", { _, done ->
            done.complete(ConnectionAdmissionDecision.Allow)
        }, ConnectionAdmissionOutcomeListener { outcomes += it })
        val request = request("expires", Duration.ofSeconds(2))
        r.submit(request); r.step(); r.step()
        now = Duration.ofSeconds(2).toNanos()
        assertEquals(ConnectionAdmissionState.EXPIRED, r.status("expires")!!.state)
        assertTrue(outcomes.isEmpty())
        r.step()
        assertEquals(ConnectionAdmissionOutcomeState.EXPIRED, outcomes.single().state)
        assertEquals(request.attemptId, outcomes.single().attemptId)
    }

    private class FatalVm : VirtualMachineError("test")
    @Test fun fatalProviderAndHandlerErrorsPropagateInsteadOfFailingClosedSilently() {
        for (error in listOf<Error>(FatalVm(), ThreadDeath())) {
            val r = runtime(); var activeError: Error? = null
            r.forOwner("plugin") { activeError?.let { throw it }; true }.register("check") { _, _ -> }
            r.submit(request("one")); activeError = error
            val caught = assertThrows(error.javaClass) { r.step() }
            assertSame(error, caught)
            val h = runtime(); h.forOwner("plugin") { true }.register("check") { _, _ -> throw error }
            h.submit(request("two"))
            assertSame(error, assertThrows(error.javaClass) { h.step() })
            val c = runtime(); var completion: ConnectionAdmissionCompletion? = null; var bad: Error? = null
            c.forOwner("plugin") { bad?.let { throw it }; true }.register("check") { _, done -> completion = done }
            c.submit(request("three")); c.step(); bad = error
            assertSame(error, assertThrows(error.javaClass) { completion!!.complete(ConnectionAdmissionDecision.Allow) })
        }
    }
}
