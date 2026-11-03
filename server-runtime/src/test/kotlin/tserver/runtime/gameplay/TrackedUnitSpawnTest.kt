package tserver.runtime.gameplay

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.gameplay.*
import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.GamePorts
import tserver.game.GuardedUnitSpawnRequest
import tserver.game.HostLifecycle
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchParticipantId
import tserver.game.MatchSnapshot
import tserver.game.MatchStartFacts
import tserver.game.MatchTimeOrigin
import tserver.game.PlayerId
import tserver.game.PlayerMatchState
import tserver.game.PlayerView
import tserver.game.SessionId
import tserver.game.SimulationEpoch
import tserver.game.UnitGameplay
import tserver.game.UnitSpawnSubmission as GameSpawnSubmission
import tserver.game.UnitGameplayFailure as GameFailure
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class TrackedUnitSpawnTest {
    @Test fun `old public implementations default unsupported without invoking legacy spawn`() {
        var legacyCalls = 0
        val old = object : PluginGameplay {
            override fun readUnits(query: UnitQuery) = UnitQueryResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
            override fun submit(operationId: String, target: UnitRef, actionId: String) =
                UnitActionSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)
            override fun spawnUnit(ownerSlot: Int, typeKey: String, x: Double, y: Double): UnitSpawnSubmission {
                legacyCalls++
                return UnitSpawnSubmission.Queued(1L)
            }
        }
        assertFalse(old.supportsTrackedSpawns())
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.UNSUPPORTED), old.spawnTracked("key", request()))
        assertEquals(TrackedSpawnLookup.Rejected(TrackedSpawnFailure.UNSUPPORTED), old.spawnOperation(TrackedSpawnId("id")))
        assertFalse(PluginGameplay.Unsupported.supportsTrackedSpawns())
        assertEquals(0, legacyCalls)
    }

    @Test fun `public validation rejects invalid identity context coordinates and keys before admission`() {
        assertThrows(IllegalArgumentException::class.java) { GameplayContext(" ", 1L, 0L) }
        assertThrows(IllegalArgumentException::class.java) { GameplayContext("session", -1L, 0L) }
        assertThrows(IllegalArgumentException::class.java) { GameplayContext("session", 1L, -1L) }
        val base = request()
        val invalid = listOf(
            base.copy(context = base.context.copy(sessionId = "a\tb")),
            base.copy(context = base.context.copy(sessionId = "s".repeat(257))),
            base.copy(expectedParticipantId = " "), base.copy(expectedParticipantId = "p\n1"),
            base.copy(expectedParticipantId = "p\u00851"), base.copy(expectedParticipantId = "p".repeat(257)),
            base.copy(ownerSlot = -1), base.copy(typeKey = ""), base.copy(typeKey = "unit\u007f"),
            base.copy(typeKey = "u".repeat(129)), base.copy(x = Double.NaN), base.copy(y = Double.POSITIVE_INFINITY),
            base.copy(x = 100_001.0), base.copy(y = -100_001.0),
        )
        val f = Fixture(limit = 1)
        invalid.forEachIndexed { index, value ->
            assertFalse(value.valid())
            assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.INVALID_ARGUMENT),
                f.adapter.spawnTracked("invalid-$index", value))
        }
        listOf("", "bad key", "key\n", "k".repeat(129)).forEach { key ->
            assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.INVALID_ARGUMENT), f.adapter.spawnTracked(key, base))
        }
        assertEquals(0, f.supportProbes)
        assertEquals(0, f.observationReads)
        assertTrue(f.calls.isEmpty())
        assertTrue(base.copy(expectedParticipantId = "p".repeat(256), x = -100_000.0, y = 100_000.0).valid())
        assertTrue(base.copy(ownerSlot = Int.MAX_VALUE).valid(), "actual slot capacity is the backend's final responsibility")
        assertInstanceOf(TrackedSpawnOutcome.Queued::class.java, recorded(f.adapter.spawnTracked("valid", base)).operation.outcome)
    }

    @Test fun `tracked request reaches only guarded backend and records immutable queue evidence`() {
        val f = Fixture()
        assertTrue(f.adapter.supportsTrackedSpawns())
        val submission = recorded(f.adapter.spawnTracked("private-key", request()))
        assertFalse(submission.duplicate)
        assertEquals("private-key", submission.operation.operationKey)
        assertEquals(request(), submission.operation.request)
        assertEquals(TrackedSpawnOutcome.Queued(request().context, 43L), submission.operation.outcome)
        assertEquals(1, f.calls.size)
        val sent = f.calls.single()
        assertEquals(request().context.sessionId, sent.expectedContext.sessionId.value)
        assertEquals(request().context.generation, sent.expectedContext.generation.value)
        assertEquals(request().context.epoch, sent.expectedContext.epoch.value)
        assertEquals(MatchParticipantId(request().expectedParticipantId), sent.expectedParticipantId)
        assertEquals(request().ownerSlot, sent.ownerSlot)
        assertEquals(request().typeKey, sent.typeKey)
        assertEquals(request().x, sent.x)
        assertEquals(request().y, sent.y)
        assertEquals(0, f.legacyCalls)
        val snapshot = found(f.adapter.spawnOperation(submission.operation.id))
        val changedCopy = snapshot.copy(request = snapshot.request.copy(typeKey = "different"))
        assertNotEquals(changedCopy, found(f.adapter.spawnOperation(submission.operation.id)))
        assertEquals(snapshot, found(f.adapter.spawnOperation(submission.operation.id)))
    }

    @Test fun `same key and complete payload returns same id and result without a second call`() {
        val f = Fixture()
        val first = recorded(f.adapter.spawnTracked("same", request()))
        val second = recorded(f.adapter.spawnTracked("same", request().copy()))
        assertTrue(second.duplicate)
        assertEquals(first.operation, second.operation)
        assertEquals(1, f.calls.size)
        val probes = f.supportProbes
        val observations = f.observationReads
        f.supportProbe = { error("queries and duplicates must not re-probe the backend") }
        f.report = f.report.copy(epoch = SimulationEpoch(9L), phase = EnginePhase.LOBBY)
        assertEquals(first.operation, recorded(f.adapter.spawnTracked("same", request())).operation)
        assertEquals(first.operation, found(f.adapter.spawnOperation(first.operation.id)))
        assertEquals(probes, f.supportProbes)
        assertEquals(observations, f.observationReads)
        assertEquals(1, f.calls.size)
    }

    @Test fun `every changed payload field conflicts and leaves original evidence unchanged`() {
        val f = Fixture()
        val first = recorded(f.adapter.spawnTracked("same", request()))
        val base = request()
        listOf(
            base.copy(context = base.context.copy(sessionId = "other")),
            base.copy(context = base.context.copy(generation = 2L)),
            base.copy(context = base.context.copy(epoch = 1L)),
            base.copy(expectedParticipantId = "other-participant"), base.copy(ownerSlot = 2),
            base.copy(typeKey = "other-type"), base.copy(x = 3.0), base.copy(y = 4.0),
        ).forEach { changed ->
            assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.KEY_CONFLICT), f.adapter.spawnTracked("same", changed))
        }
        assertEquals(first.operation, found(f.adapter.spawnOperation(first.operation.id)))
        assertEquals(1, f.calls.size)
    }

    @Test fun `capacity refuses new keys without evicting unknown or old scope evidence`() {
        val f = Fixture(limit = 1)
        f.onSpawn = { GameSpawnSubmission.Unknown(it.expectedContext) }
        val first = recorded(f.adapter.spawnTracked("kept", request()))
        assertInstanceOf(TrackedSpawnOutcome.Unknown::class.java, first.operation.outcome)
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.LEDGER_FULL), f.adapter.spawnTracked("new", request()))
        f.report = f.report.copy(epoch = SimulationEpoch(1L))
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.KEY_CONFLICT),
            f.adapter.spawnTracked("kept", request().copy(context = request().context.copy(epoch = 1L))))
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.LEDGER_FULL),
            f.adapter.spawnTracked("new-scope", request().copy(context = request().context.copy(epoch = 1L))))
        assertEquals(first.operation, recorded(f.adapter.spawnTracked("kept", request())).operation)
        assertEquals(first.operation, found(f.adapter.spawnOperation(first.operation.id)))
        assertEquals(1, f.calls.size)
    }

    @Test fun `legacy action and tracked spawn keep independent key namespaces and capacity`() {
        val f = Fixture(limit = 1)
        val ref = UnitRef(request().context, 7L)
        assertInstanceOf(UnitActionSubmission.Queued::class.java, f.adapter.submit("same", ref, "clab0001"))
        assertInstanceOf(TrackedSpawnOutcome.Queued::class.java, recorded(f.adapter.spawnTracked("same", request())).operation.outcome)
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.LEDGER_FULL), f.adapter.submit("next", ref, "clab0001"))
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.LEDGER_FULL), f.adapter.spawnTracked("next", request()))
        assertEquals(1, f.actionCalls)
        assertEquals(1, f.calls.size)
    }

    @Test fun `unsupported backend is honestly probed and its unstarted refusal remains queryable`() {
        val f = Fixture()
        f.supportProbe = { false }
        assertFalse(f.adapter.supportsTrackedSpawns())
        val first = recorded(f.adapter.spawnTracked("unsupported", request()))
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.UNSUPPORTED), first.operation.outcome)
        assertEquals(first.operation, found(f.adapter.spawnOperation(first.operation.id)))
        f.supportProbe = { true }
        assertTrue(f.adapter.supportsTrackedSpawns())
        assertEquals(first.operation, recorded(f.adapter.spawnTracked("unsupported", request())).operation)
        assertTrue(f.calls.isEmpty())
        assertEquals(0, f.legacyCalls)
        f.supportProbe = { throw IllegalStateException("probe failed") }
        assertFalse(f.adapter.supportsTrackedSpawns())
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.UNSUPPORTED),
            recorded(f.adapter.spawnTracked("probe-error", request())).operation.outcome)
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `backend exception timeout and explicit unknown are retained and never retried`() {
        val uncertain: List<(GuardedUnitSpawnRequest) -> GameSpawnSubmission> = listOf(
            { throw java.io.IOException("receipt lost after enqueue") },
            { throw java.util.concurrent.TimeoutException("backend may still enqueue") },
            { throw AssertionError("backend failed after side effect") },
            { GameSpawnSubmission.Unknown(it.expectedContext) },
        )
        uncertain.forEachIndexed { index, behavior ->
            val f = Fixture()
            f.onSpawn = behavior
            val first = recorded(f.adapter.spawnTracked("unknown-$index", request()))
            val outcome = assertInstanceOf(TrackedSpawnOutcome.Unknown::class.java, first.operation.outcome)
            assertEquals(request().context, outcome.context)
            assertTrue(outcome.reason in setOf(TrackedSpawnUncertainty.BACKEND_UNKNOWN, TrackedSpawnUncertainty.BACKEND_EXCEPTION))
            f.onSpawn = { error("duplicate/query must never call the backend") }
            assertEquals(first.operation, recorded(f.adapter.spawnTracked("unknown-$index", request())).operation)
            repeat(3) { assertEquals(first.operation, found(f.adapter.spawnOperation(first.operation.id))) }
            assertEquals(1, f.calls.size)
        }
    }

    @Test fun `untrusted backend queue receipt remains unknown with reported evidence`() {
        val f = Fixture()
        f.onSpawn = { GameSpawnSubmission.Queued(it.expectedContext.copy(epoch = SimulationEpoch(7L)), -1L) }
        val first = recorded(f.adapter.spawnTracked("bad-receipt", request()))
        val unknown = assertInstanceOf(TrackedSpawnOutcome.Unknown::class.java, first.operation.outcome)
        assertEquals(TrackedSpawnUncertainty.INVALID_BACKEND_RECEIPT, unknown.reason)
        assertEquals(request().context, unknown.context)
        assertEquals(request().context.copy(epoch = 7L), unknown.reportedContext)
        assertEquals(-1L, unknown.reportedTargetTick)
        assertEquals(first.operation, recorded(f.adapter.spawnTracked("bad-receipt", request())).operation)
        assertEquals(1, f.calls.size)
    }

    @Test fun `unstarted backend denial remains recorded instead of being resubmitted after permission changes`() {
        val f = Fixture(limit = 1)
        f.onSpawn = { GameSpawnSubmission.Rejected(GameFailure.NOT_AUTHORIZED) }
        val first = recorded(f.adapter.spawnTracked("denied", request()))
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.NOT_AUTHORIZED), first.operation.outcome)
        f.onSpawn = { GameSpawnSubmission.Queued(it.expectedContext, 90L) }
        assertEquals(first.operation, recorded(f.adapter.spawnTracked("denied", request())).operation)
        assertEquals(first.operation, found(f.adapter.spawnOperation(first.operation.id)))
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.LEDGER_FULL), f.adapter.spawnTracked("replacement", request()))
        assertEquals(1, f.calls.size)
    }

    @Test fun `operation is registered before support or backend callbacks can reenter`() {
        val f = Fixture()
        val snapshots = mutableListOf<TrackedSpawnOperation>()
        f.supportProbe = {
            val duplicate = recorded(f.adapter.spawnTracked("reentrant", request()))
            assertTrue(duplicate.duplicate)
            snapshots += found(f.adapter.spawnOperation(duplicate.operation.id))
            true
        }
        f.onSpawn = {
            val duplicate = recorded(f.adapter.spawnTracked("reentrant", request()))
            assertTrue(duplicate.duplicate)
            snapshots += found(f.adapter.spawnOperation(duplicate.operation.id))
            GameSpawnSubmission.Queued(it.expectedContext, 43L)
        }
        val result = recorded(f.adapter.spawnTracked("reentrant", request()))
        assertTrue(snapshots.isNotEmpty())
        assertTrue(snapshots.all { it.id == result.operation.id })
        snapshots.forEach { pending ->
            assertEquals(TrackedSpawnUncertainty.SUBMISSION_IN_PROGRESS,
                assertInstanceOf(TrackedSpawnOutcome.Unknown::class.java, pending.outcome).reason)
        }
        assertEquals(TrackedSpawnOutcome.Queued(request().context, 43L), found(f.adapter.spawnOperation(result.operation.id)).outcome)
        assertTrue(snapshots.all { it.outcome is TrackedSpawnOutcome.Unknown }, "previous snapshots must remain immutable")
        assertEquals(1, f.calls.size)
    }

    @Test fun `full stale context and unknown start evidence are rejected before guarded submission`() {
        val base = request()
        listOf(
            base.copy(context = base.context.copy(sessionId = "other")),
            base.copy(context = base.context.copy(generation = 2L)),
            base.copy(context = base.context.copy(epoch = 1L)),
        ).forEachIndexed { index, stale ->
            val f = Fixture()
            val first = recorded(f.adapter.spawnTracked("stale-$index", stale))
            assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.STALE_CONTEXT), first.operation.outcome)
            assertEquals(first.operation, found(f.adapter.spawnOperation(first.operation.id)))
            assertTrue(f.calls.isEmpty())
        }
        val missingFacts = Fixture()
        missingFacts.snapshot = missingFacts.snapshot.copy(startFacts = null)
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.NOT_READY),
            recorded(missingFacts.adapter.spawnTracked("no-facts", base)).operation.outcome)
        assertTrue(missingFacts.calls.isEmpty())
        val missingRoster = Fixture()
        missingRoster.snapshot = missingRoster.snapshot.copy(startParticipants = null)
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.NOT_READY),
            recorded(missingRoster.adapter.spawnTracked("no-roster", base)).operation.outcome)
        assertTrue(missingRoster.calls.isEmpty())
        val wrongOrigin = Fixture()
        wrongOrigin.snapshot = wrongOrigin.snapshot.copy(startFacts = wrongOrigin.snapshot.startFacts!!.copy(
            origin = wrongOrigin.origin.copy(matchId = "another-logical-match")))
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.STALE_CONTEXT),
            recorded(wrongOrigin.adapter.spawnTracked("old-start", base)).operation.outcome)
        assertTrue(wrongOrigin.calls.isEmpty())
    }

    @Test fun `replacement player in the same slot cannot borrow the original participant identity`() {
        val f = Fixture()
        val replacement = f.snapshot.participants.single().copy(
            id = PlayerId("new-player"), participantId = MatchParticipantId("new-participant"), joinSequence = 2L)
        f.snapshot = f.snapshot.copy(players = listOf(replacement), participants = listOf(replacement))
        val first = recorded(f.adapter.spawnTracked("old-player", request()))
        assertInstanceOf(TrackedSpawnOutcome.Rejected::class.java, first.operation.outcome)
        assertTrue(f.calls.isEmpty())
        val newIdentity = request().copy(expectedParticipantId = "new-participant")
        assertInstanceOf(TrackedSpawnOutcome.Rejected::class.java,
            recorded(f.adapter.spawnTracked("new-not-in-start", newIdentity)).operation.outcome)
        assertTrue(f.calls.isEmpty())
        f.snapshot = f.snapshot.copy(startParticipants = listOf(replacement), startFacts = null)
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.NOT_READY),
            recorded(f.adapter.spawnTracked("unproven-start", newIdentity)).operation.outcome)
    }

    @Test fun `epoch change during observation and backend final guard cannot become a successful new spawn`() {
        val duringSample = Fixture()
        duringSample.onObservation = { duringSample.report = duringSample.report.copy(epoch = SimulationEpoch(1L)) }
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.STALE_CONTEXT),
            recorded(duringSample.adapter.spawnTracked("changed-during-sample", request())).operation.outcome)
        assertTrue(duringSample.calls.isEmpty())
        val atBackend = Fixture()
        atBackend.onSpawn = {
            atBackend.report = atBackend.report.copy(epoch = SimulationEpoch(1L))
            GameSpawnSubmission.Rejected(GameFailure.STALE_CONTEXT)
        }
        val rejected = recorded(atBackend.adapter.spawnTracked("final-guard", request()))
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.STALE_CONTEXT), rejected.operation.outcome)
        assertEquals(rejected.operation, recorded(atBackend.adapter.spawnTracked("final-guard", request())).operation)
        assertEquals(1, atBackend.calls.size)
    }

    @Test fun `lease closed before entry refuses access and cannot be resurrected by a later active result`() {
        val f = Fixture()
        val first = recorded(f.adapter.spawnTracked("before-close", request()))
        f.active = false
        assertFalse(f.adapter.supportsTrackedSpawns())
        assertEquals(TrackedSpawnLookup.Rejected(TrackedSpawnFailure.OWNER_CLOSED), f.adapter.spawnOperation(first.operation.id))
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.OWNER_CLOSED), f.adapter.spawnTracked("before-close", request()))
        f.active = true
        assertFalse(f.adapter.supportsTrackedSpawns())
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.OWNER_CLOSED), f.adapter.spawnTracked("new-key", request()))
        assertEquals(1, f.calls.size)
    }

    @Test fun `lease revocation during support probe prevents entry but post submission closure does not rewrite queued evidence`() {
        val before = Fixture()
        before.supportProbe = { before.active = false; true }
        val cancelled = recorded(before.adapter.spawnTracked("closed-in-probe", request()))
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.OWNER_CLOSED), cancelled.operation.outcome)
        assertTrue(before.calls.isEmpty())
        val after = Fixture()
        after.onSpawn = { after.active = false; GameSpawnSubmission.Queued(it.expectedContext, 43L) }
        val queued = recorded(after.adapter.spawnTracked("closed-in-backend", request()))
        assertEquals(TrackedSpawnOutcome.Queued(request().context, 43L), queued.operation.outcome)
        assertEquals(TrackedSpawnLookup.Rejected(TrackedSpawnFailure.OWNER_CLOSED), after.adapter.spawnOperation(queued.operation.id))
        assertEquals(1, after.calls.size)
    }

    @Test fun `lease revoked by GameSession second support probe never enters guarded backend`() {
        val f = Fixture()
        f.supportProbe = {
            if (f.supportProbes == 2) f.active = false
            true
        }
        assertFinalLeaseRefusal(f, "second-support")
        assertEquals(2, f.supportProbes)
    }

    @Test fun `lease revoked by observation after adapter check never enters guarded backend`() {
        val f = Fixture()
        f.onObservation = { f.active = false }
        assertFinalLeaseRefusal(f, "observation-close")
        assertEquals(1, f.observationReads)
    }

    @Test fun `lease revoked by either report callback never enters guarded backend`() {
        for (reportNumber in 1..2) {
            val f = Fixture()
            f.reportReads = 0
            f.onReport = { if (f.reportReads == reportNumber) f.active = false }
            assertFinalLeaseRefusal(f, "report-close-$reportNumber")
            assertEquals(2, f.reportReads)
        }
    }

    @Test fun `final authorization false or exception is an unstarted refusal outside backend`() {
        val f = Fixture()
        val request = GuardedUnitSpawnRequest(
            tserver.game.GameplayContext(f.report.sessionId, f.report.generation, f.report.epoch),
            MatchParticipantId("participant"), 1, "helper", 1.0, 2.0,
        )
        val authorizations = listOf<() -> Boolean>(
            { false },
            { throw IllegalStateException("lease probe failed") },
            { throw AssertionError("lease probe assertion") },
        )
        authorizations.forEach { authorize ->
            var calls = 0
            var observedBeforeAuthorization = false
            var readReentered = false
            val observationsBeforeCall = f.observationReads
            val result = f.session.spawnGuardedUnit(request, authorized = {
                calls++
                observedBeforeAuthorization = f.observationReads > observationsBeforeCall
                // Record rather than assert here: authorization failures are deliberately converted to a refusal.
                readReentered = f.snapshot == f.session.snapshot()
                authorize()
            })
            assertEquals(GameSpawnSubmission.Rejected(GameFailure.OWNER_CLOSED), result)
            assertEquals(1, calls)
            assertTrue(observedBeforeAuthorization, "authorization must follow observation")
            assertTrue(readReentered, "authorization remains outside the backend call")
            assertTrue(f.calls.isEmpty())
            assertEquals(0, f.legacyCalls)
        }
    }

    private fun assertFinalLeaseRefusal(f: Fixture, key: String) {
        val recorded = recorded(f.adapter.spawnTracked(key, request()))
        assertEquals(TrackedSpawnOutcome.Rejected(UnitGameplayFailure.OWNER_CLOSED), recorded.operation.outcome)
        assertFalse(recorded.duplicate)
        assertTrue(f.calls.isEmpty(), "revocation before the backend boundary proves no submission occurred")
        assertEquals(0, f.legacyCalls)
        assertEquals(TrackedSpawnLookup.Rejected(TrackedSpawnFailure.OWNER_CLOSED), f.adapter.spawnOperation(recorded.operation.id))
        f.active = true // The adapter must not resurrect the revoked lease or re-enter with the same key.
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.OWNER_CLOSED), f.adapter.spawnTracked(key, request()))
        assertTrue(f.calls.isEmpty())
    }

    @Test fun `wrong thread never samples active reads the ledger or calls backend`() {
        val f = Fixture()
        val first = recorded(f.adapter.spawnTracked("owner-thread", request()))
        val activeSamples = f.activeSamples
        val probes = f.supportProbes
        val lookup = AtomicReference<TrackedSpawnLookup?>()
        val submission = AtomicReference<TrackedSpawnSubmission?>()
        val support = AtomicReference<Boolean?>()
        val failure = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val caller = Thread {
            try {
                lookup.set(f.adapter.spawnOperation(first.operation.id))
                submission.set(f.adapter.spawnTracked("other-thread", request()))
                support.set(f.adapter.supportsTrackedSpawns())
            } catch (error: Throwable) { failure.set(error) }
            finally { done.countDown() }
        }
        try {
            caller.start()
            assertTrue(done.await(5, TimeUnit.SECONDS))
        } finally { caller.join(5_000) }
        assertFalse(caller.isAlive)
        assertNull(failure.get())
        assertEquals(TrackedSpawnLookup.Rejected(TrackedSpawnFailure.WRONG_THREAD), lookup.get())
        assertEquals(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.WRONG_THREAD), submission.get())
        assertEquals(false, support.get())
        assertEquals(activeSamples, f.activeSamples)
        assertEquals(probes, f.supportProbes)
        assertEquals(1, f.calls.size)
    }

    @Test fun `ids and private keys cannot be queried from another lease and unknown ids never submit`() {
        val f = Fixture()
        val other = PluginGameplayAdapter(f.session, { true })
        val first = recorded(f.adapter.spawnTracked("private-key", request()))
        assertEquals(TrackedSpawnLookup.Missing, other.spawnOperation(first.operation.id))
        assertEquals(TrackedSpawnLookup.Missing, f.adapter.spawnOperation(TrackedSpawnId("not-issued")))
        assertEquals(TrackedSpawnLookup.Rejected(TrackedSpawnFailure.INVALID_ARGUMENT), f.adapter.spawnOperation(TrackedSpawnId("bad\n")))
        assertEquals(1, f.calls.size)
        val second = recorded(other.spawnTracked("private-key", request()))
        assertNotEquals(first.operation.id, second.operation.id)
        assertEquals(TrackedSpawnLookup.Missing, f.adapter.spawnOperation(second.operation.id))
        assertEquals(2, f.calls.size)
    }

    @Test fun `active callback reentry fails closed without locks or recursive submission`() {
        val f = Fixture()
        val reentrant = mutableListOf<TrackedSpawnSubmission>()
        var probe = false
        f.onActive = {
            if (probe) {
                probe = false
                reentrant += f.adapter.spawnTracked("nested-active", request())
            }
            f.active
        }
        probe = true
        val result = recorded(f.adapter.spawnTracked("outer", request()))
        assertEquals(TrackedSpawnOutcome.Queued(request().context, 43L), result.operation.outcome)
        assertEquals(listOf(TrackedSpawnSubmission.Rejected(TrackedSpawnFailure.OWNER_CLOSED)), reentrant)
        assertEquals(1, f.calls.size)
    }

    private class Fixture(limit: Int = 4) {
        private val fake = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val origin = MatchTimeOrigin("logical-match", Instant.parse("2026-11-03T00:00:00Z"), 1L)
        var report = EngineReport(EnginePhase.IN_MATCH, SessionId("session"), MatchGeneration(1L), 42L,
            SimulationEpoch(0L), origin)
        private val participant = PlayerView(PlayerId("player"), MatchGeneration(1L), 1, connected = true,
            remoteHuman = true, joinSequence = 1L, ai = false, spectator = false,
            matchState = PlayerMatchState(victory = false, defeatedByTech = false, wipedOut = false, sampledTick = 42L),
            participantId = MatchParticipantId("participant"))
        var snapshot = MatchSnapshot(report.sessionId, report.generation, 42L, listOf(participant),
            participants = listOf(participant), startParticipants = listOf(participant),
            startFacts = MatchStartFacts(origin, report.generation, 0L))
        var active = true
        var activeSamples = 0
        var supportProbes = 0
        var observationReads = 0
        var reportReads = 0
        var legacyCalls = 0
        var actionCalls = 0
        val calls = mutableListOf<GuardedUnitSpawnRequest>()
        var supportProbe: () -> Boolean = { true }
        var onActive: () -> Boolean = { active }
        var onObservation: () -> Unit = { }
        var onReport: () -> Unit = { }
        var onSpawn: (GuardedUnitSpawnRequest) -> GameSpawnSubmission = { GameSpawnSubmission.Queued(it.expectedContext, 43L) }
        private val lifecycle = object : HostLifecycle by fake {
            override fun report(): EngineReport {
                reportReads++
                onReport()
                return this@Fixture.report
            }
        }
        private val observation = object : MatchObservation {
            override fun snapshot(): MatchSnapshot {
                observationReads++
                onObservation()
                return this@Fixture.snapshot
            }
        }
        private val gameplay = object : UnitGameplay {
            override fun supportsTrackedSpawns(): Boolean { supportProbes++; return supportProbe() }
            override fun spawnGuardedUnit(request: GuardedUnitSpawnRequest): GameSpawnSubmission {
                calls += request
                return onSpawn(request)
            }
            override fun spawnUnit(request: tserver.game.UnitSpawnRequest): GameSpawnSubmission {
                legacyCalls++
                return GameSpawnSubmission.Queued(tserver.game.GameplayContext(report.sessionId, report.generation, report.epoch), 43L)
            }
            override fun submitUnitAction(request: tserver.game.UnitActionRequest): tserver.game.UnitActionSubmission {
                actionCalls++
                return tserver.game.UnitActionSubmission.Queued(request.target.context, 43L)
            }
        }
        val session = GameSession(GamePorts(lifecycle, observation, fake, fake, gameplay))
        val adapter = PluginGameplayAdapter(session, { activeSamples++; onActive() }, ledgerLimit = 1,
            trackedSpawnLedgerLimit = limit)
    }

    private fun request() = TrackedUnitSpawnRequest(GameplayContext("session", 1L, 0L), "participant", 1, "helper", 1.0, 2.0)
    private fun recorded(value: TrackedSpawnSubmission) = assertInstanceOf(TrackedSpawnSubmission.Recorded::class.java, value)
    private fun found(value: TrackedSpawnLookup) = assertInstanceOf(TrackedSpawnLookup.Found::class.java, value).operation
}
