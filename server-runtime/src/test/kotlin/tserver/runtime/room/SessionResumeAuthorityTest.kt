package tserver.runtime.room

import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.room.*

class SessionResumeAuthorityTest {
    private val room = roomRef("resume")
    private val ledger = RoomAdmissionLedger(room, testCompatibility, testEndpoint, 2, accepting = true, mode = AdmissionMode.OPEN)
    private val authority = SessionResumeAuthority(ledger)
    private val gate = LedgerRegistrationAdmission(ledger, resumeAuthority = authority)
    private val session = SessionId("session")
    private val generation = MatchGeneration(1)
    private val scope = "session:1"
    private val token = "a".repeat(64)
    private val owner = ConnectionId("owner")
    private val origin = MatchTimeOrigin("match", Instant.EPOCH, 1)
    private fun player(slot: Int = 0, connection: ConnectionId? = owner) = PlayerView(
        PlayerId("player"), generation, slot, connection != null, true, 1,
        participantId = MatchParticipantId("participant"), registrationConnection = connection)
    private fun report(phase: EnginePhase) = EngineReport(phase, session, generation, 0,
        matchTimeOrigin = if (phase == EnginePhase.IN_MATCH) origin else null)
    private fun sample(phase: EnginePhase, players: List<PlayerView>, start: List<PlayerView>? = null) {
        authority.publish(report(phase), MatchSnapshot(session, generation, 0, players,
            startParticipants = start, startFacts = start?.let { MatchStartFacts(origin, generation, 0) }), Duration.ofSeconds(5))
    }
    private fun admitted(): SessionResumeAuthority.Grant {
        ledger.publishSyncScope(scope)
        sample(EnginePhase.LOBBY, listOf(player()))
        assertTrue(ledger.reserveSync(scope, token) is RoomResult.Value)
        assertNull(gate.beforeRegister(owner, "txjsmd2_$token"))
        assertTrue(gate.registeredSlot(owner, 0))
        return (authority.issue(scope, token) as RoomResult.Value).value
    }
    private fun beginMatch(start: PlayerView = player()) {
        assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        sample(EnginePhase.IN_MATCH, listOf(start), listOf(start))
    }

    @Test fun issueRequiresRealAdmissionAndIsIdempotentAcrossStart() {
        ledger.publishSyncScope(scope); sample(EnginePhase.LOBBY, listOf(player()))
        assertTrue(authority.issue(scope, token) is RoomResult.Rejected)
        val grant = admitted()
        assertEquals(64, grant.secret.length)
        assertFalse(grant.toString().contains(grant.secret))
        assertEquals(grant.secret, (authority.issue(scope, token) as RoomResult.Value).value.secret)
        beginMatch()
        assertEquals(grant.secret, (authority.issue(scope, token) as RoomResult.Value).value.secret)
        assertTrue(authority.issue("other", token) is RoomResult.Rejected)
    }

    @Test fun movedPlayerMustReturnToFrozenSlotAndOnlyAfterClose() {
        val grant = admitted()
        sample(EnginePhase.LOBBY, listOf(player(slot = 1)))
        beginMatch(player(slot = 1))
        val query = SessionResumeAuthority.QUERY_PREFIX + grant.secret
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("early"), query, 1))
        gate.closed(owner)
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player(slot = 1)))
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("wrong"), query, 0))
        val next = ConnectionId("next")
        assertNull(gate.beforeRegisterExisting(next, query, 1))
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("parallel"), query, 1))
        assertFalse(gate.registeredSlot(next, 0))
        gate.closed(next)
        val retry = ConnectionId("retry")
        assertNull(gate.beforeRegisterExisting(retry, query, 1))
        assertTrue(gate.registeredSlot(retry, 1))
        gate.closed(next)
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("late"), query, 1))
    }

    @Test fun missingOrDuplicateStartIdentityFailsClosed() {
        admitted(); assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player(connection = null)))
        assertFalse(authority.status().available)
        val starter = player()
        val offline = player(1, null).copy(participantId = MatchParticipantId("other"))
        for (ambiguous in listOf(
            offline.copy(connected = true),
            offline.copy(slot = starter.slot),
            offline.copy(participantId = null),
            offline.copy(participantId = starter.participantId),
            offline.copy(registrationConnection = owner),
        )) {
            sample(EnginePhase.IN_MATCH, listOf(starter), listOf(starter, ambiguous))
            assertFalse(authority.status().available)
        }
    }

    @Test fun originalProofRemainsIdempotentAcrossGenerationTransition() {
        val grant = admitted()
        assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        val nextGeneration = MatchGeneration(2)
        val starter = player().copy(generation = nextGeneration)
        val report = EngineReport(EnginePhase.IN_MATCH, session, nextGeneration, 0, matchTimeOrigin = origin)
        authority.publish(report, MatchSnapshot(session, nextGeneration, 0, listOf(starter),
            startParticipants = listOf(starter), startFacts = MatchStartFacts(origin, nextGeneration, 0)), Duration.ofSeconds(5))
        assertEquals("session:2", authority.status().scope)
        assertEquals(grant.secret, (authority.issue(scope, token) as RoomResult.Value).value.secret)
        assertTrue(authority.issue("session:2", token) is RoomResult.Rejected)
    }

    @Test fun concurrentRestoreAllowsOnlyOneClaimAndHoldsFailedSeatUntilClose() {
        val grant = admitted(); beginMatch(); gate.closed(owner)
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player()))
        val pool = Executors.newFixedThreadPool(2)
        try {
            val ready = CountDownLatch(1)
            val ids = listOf(ConnectionId("one"), ConnectionId("two"))
            val attempts = ids.map { id -> pool.submit<String?> { ready.await(); gate.beforeRegisterExisting(id, SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0) } }
            ready.countDown()
            val results = attempts.map { it.get() }
            assertEquals(1, results.count { it == null })
            val winner = ids[results.indexOf(null)]
            assertFalse(gate.registeredSlot(winner, 1))
            assertEquals(1, ledger.capacitySnapshot().pending)
            assertNotNull(gate.beforeRegisterExisting(ConnectionId("third"), SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0))
            gate.closed(winner)
            assertEquals(0, ledger.capacitySnapshot().pending)
            assertNull(gate.beforeRegisterExisting(ConnectionId("after"), SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0))
        } finally { pool.shutdownNow() }
    }

    @Test fun expiredFactsAndRoomCloseFailClosed() {
        var now = 0L
        val timed = SessionResumeAuthority(ledger, nanoTime = { now })
        timed.publish(report(EnginePhase.LOBBY), MatchSnapshot(session, generation, 0, emptyList()), Duration.ofSeconds(1))
        assertTrue(timed.status().available)
        now = Duration.ofSeconds(1).toNanos()
        assertFalse(timed.status().available)
        assertEquals(RoomResult.Rejected(RoomFailure.NOT_READY), timed.issue(scope, token))
        timed.close()
        assertFalse(timed.status().available)
    }

    @Test fun admittedOriginalCanCatchUpAfterMatchStarts() {
        ledger.publishSyncScope(scope); sample(EnginePhase.LOBBY, listOf(player()))
        assertTrue(ledger.reserveSync(scope, token) is RoomResult.Value)
        assertNull(gate.beforeRegister(owner, "txjsmd2_$token"))
        assertTrue(gate.registeredSlot(owner, 0))
        beginMatch()
        val grant = (authority.issue(scope, token) as RoomResult.Value).value
        assertEquals(grant.secret, (authority.issue(scope, token) as RoomResult.Value).value.secret)
        assertTrue(authority.issue("other", token) is RoomResult.Rejected)
        gate.closed(owner)
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player()))
        val reconnect = ConnectionId("catchup")
        assertNull(gate.beforeRegisterExisting(reconnect, SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0))
        assertTrue(gate.registeredSlot(reconnect, 0))
    }

    @Test fun departedNonParticipantDoesNotBlockOtherFrozenGrants() {
        val first = admitted()
        val other = ConnectionId("other")
        val secondPlayer = player(1, other).copy(id = PlayerId("other"), participantId = MatchParticipantId("other"))
        sample(EnginePhase.LOBBY, listOf(player(), secondPlayer))
        val secondToken = "b".repeat(64)
        assertTrue(ledger.reserveSync(scope, secondToken) is RoomResult.Value)
        assertNull(gate.beforeRegister(other, "txjsmd2_$secondToken"))
        assertTrue(gate.registeredSlot(other, 1))
        val second = (authority.issue(scope, secondToken) as RoomResult.Value).value
        assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        gate.closed(other)
        sample(EnginePhase.IN_MATCH, listOf(player()), listOf(player()))
        assertTrue(authority.status().available)
        assertEquals(first.secret, (authority.issue(scope, token) as RoomResult.Value).value.secret)
        assertTrue(authority.issue(scope, secondToken) is RoomResult.Rejected)
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("not-starter"), SessionResumeAuthority.QUERY_PREFIX + second.secret, 1))
    }

    @Test fun offlineStarterWithoutOriginalConnectionCannotBlockOrClaimAnotherStartersSlot() {
        val grant = admitted()
        val other = ConnectionId("other")
        val otherPlayer = player(1, other).copy(id = PlayerId("other"), participantId = MatchParticipantId("other"))
        sample(EnginePhase.LOBBY, listOf(player(), otherPlayer))
        val otherToken = "b".repeat(64)
        assertTrue(ledger.reserveSync(scope, otherToken) is RoomResult.Value)
        assertNull(gate.beforeRegister(other, "txjsmd2_$otherToken"))
        assertTrue(gate.registeredSlot(other, 1))
        val otherGrant = (authority.issue(scope, otherToken) as RoomResult.Value).value

        assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        gate.closed(other)
        val roster = listOf(player(), otherPlayer.copy(connected = false, registrationConnection = null))
        sample(EnginePhase.IN_MATCH, listOf(player()), roster)
        assertEquals("match", authority.status().phase)
        gate.closed(owner)
        sample(EnginePhase.IN_MATCH, emptyList(), roster)
        val query = SessionResumeAuthority.QUERY_PREFIX + grant.secret
        for (slot in 0..1) {
            assertNotNull(gate.beforeRegisterExisting(ConnectionId("unbound-$slot"), SessionResumeAuthority.QUERY_PREFIX + otherGrant.secret, slot))
        }
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("wrong-slot"), query, 1))
        val restored = ConnectionId("restored")
        assertNull(gate.beforeRegisterExisting(restored, query, 0))
        assertTrue(gate.registeredSlot(restored, 0))
    }

    @Test fun publicationUsesOriginalSamplingDeadline() {
        var now = 10L
        val timed = SessionResumeAuthority(ledger, nanoTime = { now })
        val snapshot = MatchSnapshot(session, generation, 0, emptyList())
        timed.publish(report(EnginePhase.LOBBY), snapshot, Duration.ofNanos(10), sampledAtNanos = 0)
        assertFalse(timed.status().available)
        timed.publish(report(EnginePhase.LOBBY), snapshot, Duration.ofNanos(20), sampledAtNanos = 0)
        assertTrue(timed.status().available)
        now = 20
        assertFalse(timed.status().available)
    }

    @Test fun invalidatedGateRejectsFinalRegistrationAndRetainsSeatUntilClose() {
        val grant = admitted(); beginMatch(); gate.closed(owner)
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player()))
        val reconnect = ConnectionId("pending")
        assertNull(gate.beforeRegisterExisting(reconnect, SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0))
        authority.invalidate()
        assertFalse(gate.registeredSlot(reconnect, 0))
        assertEquals(1, ledger.capacitySnapshot().pending)
        gate.closed(reconnect)
        assertEquals(0, ledger.capacitySnapshot().pending)
    }

    @Test fun staleSnapshotAfterRegistrationFailsClosedUntilNewConnectionIsObserved() {
        val grant = admitted(); beginMatch(); gate.closed(owner)
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player()))
        val reconnect = ConnectionId("reconnected")
        assertNull(gate.beforeRegisterExisting(reconnect, SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0))
        assertTrue(gate.registeredSlot(reconnect, 0))
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player()))
        assertFalse(authority.status().available)
        sample(EnginePhase.IN_MATCH, listOf(player(connection = reconnect)), listOf(player()))
        assertTrue(authority.status().available)
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("parallel"), SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0))
    }

    @Test fun previouslyValidatedSlotCannotCommitAfterInvalidation() {
        val grant = admitted(); beginMatch(); gate.closed(owner)
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player()))
        val reconnect = ConnectionId("validated")
        assertNull(gate.beforeRegisterExisting(reconnect, SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0))
        assertTrue(authority.validateSlot(reconnect, 0))
        authority.invalidate()
        assertFalse(authority.complete(reconnect, 0))
        assertFalse(gate.registeredSlot(reconnect, 0))
        assertFalse(gate.registered(reconnect))
        assertEquals(0, ledger.capacitySnapshot().occupied)
        assertEquals(1, ledger.capacitySnapshot().pending)
        gate.closed(reconnect)
    }

    @Test fun revokedPendingResumeNeverFallsBackToOrdinaryAdmission() {
        val grant = admitted(); beginMatch(); gate.closed(owner)
        sample(EnginePhase.IN_MATCH, emptyList(), listOf(player()))
        val reconnect = ConnectionId("revoked")
        assertNull(gate.beforeRegisterExisting(reconnect, SessionResumeAuthority.QUERY_PREFIX + grant.secret, 0))
        val replacement = SessionId("replacement")
        authority.publish(EngineReport(EnginePhase.LOBBY, replacement, generation, 0),
            MatchSnapshot(replacement, generation, 0, emptyList()), Duration.ofSeconds(5))
        assertFalse(gate.registeredSlot(reconnect, 0))
        assertFalse(gate.registered(reconnect))
        assertEquals(0, ledger.capacitySnapshot().occupied)
        gate.closed(reconnect)
    }
}
