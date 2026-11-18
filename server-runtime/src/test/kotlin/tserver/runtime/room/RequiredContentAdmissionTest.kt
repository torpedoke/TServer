package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.room.*
import java.time.Duration
import java.time.Instant

class RequiredContentAdmissionTest {
    private val room = roomRef("content")
    private val revision = "e".repeat(64)
    private val ledger = RoomAdmissionLedger(room, testCompatibility, testEndpoint, 2, accepting = true,
        mode = AdmissionMode.OPEN, requiredContentRevision = revision)
    private val authority = SessionResumeAuthority(ledger)
    private val gate = LedgerRegistrationAdmission(ledger, resumeAuthority = authority)
    private val scope = "session:1"
    private val token = "a".repeat(64)
    private val owner = ConnectionId("owner")
    private val session = SessionId("session")
    private val generation = MatchGeneration(1)
    private val origin = MatchTimeOrigin("match", Instant.EPOCH, 1)
    private fun player(connection: ConnectionId? = owner) = PlayerView(PlayerId("player"), generation, 0,
        connection != null, true, 1, participantId = MatchParticipantId("participant"), registrationConnection = connection)
    private fun sample(match: Boolean, players: List<PlayerView>) = authority.publish(
        EngineReport(if (match) EnginePhase.IN_MATCH else EnginePhase.LOBBY, session, generation, 0,
            matchTimeOrigin = if (match) origin else null),
        MatchSnapshot(session, generation, 0, players, startParticipants = if (match) listOf(player()) else null,
            startFacts = if (match) MatchStartFacts(origin, generation, 0) else null), Duration.ofSeconds(5))

    @Test fun `required revision and ready receipt cannot be bypassed by ordinary direct or old query`() {
        ledger.publishSyncScope(scope)
        assertTrue(ledger.reserveSync(scope, token) is RoomResult.Rejected)
        assertTrue(ledger.reserveSync(scope, token, 4, "f".repeat(64)) is RoomResult.Rejected)
        assertTrue(ledger.reserveSync(scope, token, 4, revision) is RoomResult.Value)
        assertNotNull(gate.beforeRegister(owner, null))
        assertNotNull(gate.beforeRegister(owner, "txjsmd2_$token"))
        assertNotNull(gate.beforeRegister(owner, "txjsmd4_$token"))
        assertTrue(ledger.markContentReady(scope, token, "f".repeat(64)) is RoomResult.Rejected)
        assertTrue(ledger.markContentReady(scope, token, revision) is RoomResult.Value)
        assertTrue(ledger.markContentReady(scope, token, revision) is RoomResult.Value)
        assertNull(gate.beforeRegister(owner, "txjsmd4_$token"))
        assertTrue(gate.registeredSlot(owner, 0))
        assertEquals(1, ledger.capacitySnapshot().occupied)
    }

    @Test fun `cancel and room change cannot resurrect a prepared receipt`() {
        ledger.publishSyncScope(scope)
        ledger.reserveSync(scope, token, 4, revision)
        ledger.markContentReady(scope, token, revision)
        ledger.releaseSync(scope, token)
        assertNotNull(gate.beforeRegister(owner, "txjsmd4_$token"))
        ledger.publishSyncScope("next")
        assertTrue(ledger.markContentReady(scope, token, revision) is RoomResult.Rejected)
        assertEquals(0, ledger.capacitySnapshot().pending)
    }

    @Test fun `resume confirmation binds a fresh nonce to real native completed registration`() {
        ledger.publishSyncScope(scope)
        sample(false, listOf(player()))
        ledger.reserveSync(scope, token, 4, revision)
        ledger.markContentReady(scope, token, revision)
        assertNull(gate.beforeRegister(owner, "txjsmd4_$token"))
        assertTrue(gate.registeredSlot(owner, 0))
        val grant = (authority.issue(scope, token) as RoomResult.Value).value
        assertEquals(RoomResult.Value(Unit), ledger.beginStart())
        sample(true, listOf(player()))
        val nonce = "c".repeat(32)
        assertTrue(authority.checkResume(scope, grant.secret, nonce) is RoomResult.Rejected)
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("early"), "txjsmd4r_${grant.secret}_$nonce", 0))
        gate.closed(owner)
        sample(true, emptyList())
        assertNotNull(gate.beforeRegisterExisting(ConnectionId("old"), "txjsmd3r_${grant.secret}", 0))
        val interrupted = ConnectionId("interrupted")
        val interruptedNonce = "b".repeat(32)
        assertNull(gate.beforeRegisterExisting(interrupted, "txjsmd4r_${grant.secret}_$interruptedNonce", 0))
        assertFalse(gate.registeredSlot(interrupted, 1))
        assertTrue(authority.checkResume(scope, grant.secret, interruptedNonce) is RoomResult.Rejected)
        gate.closed(interrupted)
        val next = ConnectionId("next")
        assertNull(gate.beforeRegisterExisting(next, "txjsmd4r_${grant.secret}_$nonce", 0))
        assertEquals(ReservationState.CLAIMED, (authority.checkResume(scope, grant.secret, nonce) as RoomResult.Value).value.state)
        assertTrue(authority.checkResume(scope, grant.secret, "d".repeat(32)) is RoomResult.Rejected)
        assertTrue(gate.registeredSlot(next, 0))
        assertEquals(ReservationState.ADMITTED, (authority.checkResume(scope, grant.secret, nonce) as RoomResult.Value).value.state)
        assertEquals(1, ledger.capacitySnapshot().occupied)
        gate.closed(next)
        assertTrue(authority.checkResume(scope, grant.secret, nonce) is RoomResult.Rejected)
    }
}
