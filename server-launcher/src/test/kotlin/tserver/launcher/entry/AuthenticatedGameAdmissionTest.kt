package tserver.launcher.entry

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.room.ConnectionId
import tserver.room.ConnectionIdentity
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AuthenticatedGameAdmissionTest {
    private val alice = AuthenticatedPlayerAccount("account-alice", "issuer-a", "Alice")
    private val bob = AuthenticatedPlayerAccount("account-bob", "issuer-b", "Bob")
    private val identity = ConnectionIdentity(alice.subject, "fingerprint-alice")
    private val connection = ConnectionId("connection-alice")

    private class Fixture {
        var now = 0L
        val admission = AuthenticatedGameAdmission { now }
        fun atSeconds(seconds: Long) { now = Duration.ofSeconds(seconds).toNanos() }
    }

    private fun participant(
        account: AuthenticatedPlayerAccount = alice,
        fingerprint: String? = identity.clientFingerprint,
        slot: Int = 3,
        connected: Boolean = false,
        id: String = "participant-alice",
        generation: MatchGeneration = MatchGeneration(1),
    ) = PlayerView(
        PlayerId("player-" + account.accountId), generation, slot, connected, true, 1L,
        name = account.subject, participantId = MatchParticipantId(id), clientFingerprint = fingerprint,
        authenticatedAccount = AuthenticatedPlayerAccount(account.accountId, account.provider, account.subject),
    )

    private fun snapshot(
        participants: List<PlayerView> = emptyList(),
        matchId: String? = null,
        generation: MatchGeneration = MatchGeneration(1),
        players: List<PlayerView> = participants.filter { it.connected },
        startedAt: Instant = Instant.EPOCH,
        startedAtNanos: Long = 0L,
    ) = MatchSnapshot(
        SessionId("authenticated-room"), generation, 10L, players, participants = participants,
        startFacts = matchId?.let {
            MatchStartFacts(MatchTimeOrigin(it, startedAt, startedAtNanos), generation, 0L)
        },
    )

    private fun Fixture.lobby(players: List<PlayerView> = emptyList(), admitting: Boolean = true) {
        admission.publish(snapshot(players = players), inLobby = true, admitting = admitting)
    }

    private fun Fixture.match(
        participants: List<PlayerView> = listOf(participant()),
        matchId: String = "match-original",
        admitting: Boolean = true,
    ) {
        admission.publish(snapshot(participants, matchId), inLobby = false, admitting = admitting, reconnectInMatch = true)
    }

    private fun attempt(
        token: String?,
        id: ConnectionId = connection,
        client: ConnectionIdentity = identity,
    ) = RegistrationAttempt(id, token, client.name, client.clientFingerprint, "127.0.0.1")

    private fun Fixture.issue(account: AuthenticatedPlayerAccount = alice, client: ConnectionIdentity = identity): String =
        requireNotNull(admission.issue(account, client)) { "Fixture must issue a host-authenticated ticket" }

    @Test fun `ready publication accepts trusted arbitrary provider and distinct subject and game name`() {
        val f = Fixture()
        val account = alice.copy(provider = "external-oidc", subject = "opaque-subject-123")
        val client = identity.copy(name = "Game Nickname")
        assertNull(f.admission.issue(account, client))
        f.lobby(admitting = false)
        assertNull(f.admission.issue(account, client))
        f.lobby()
        val token = requireNotNull(f.admission.issue(account, client))
        assertNull(f.admission.claim(attempt(token, client = client)))
        assertEquals(account, f.admission.account(connection))
    }

    @Test fun `readiness distinguishes startup stale samples invalidation and reset from authorization failure`() {
        val f = Fixture()
        assertFalse(f.admission.isReady())
        f.lobby(admitting = false)
        assertFalse(f.admission.isReady())
        f.lobby()
        assertTrue(f.admission.isReady())
        f.atSeconds(5)
        assertFalse(f.admission.isReady())
        f.lobby()
        assertTrue(f.admission.isReady())
        f.admission.invalidate()
        assertFalse(f.admission.isReady())
        f.lobby()
        assertTrue(f.admission.isReady())
        f.admission.reset()
        assertFalse(f.admission.isReady())
    }

    @Test fun `no token direct account id and arbitrary queries never authenticate`() {
        val f = Fixture().also { it.lobby() }
        for (query in listOf(null, "", alice.accountId, identity.clientFingerprint, "made-up-ticket")) {
            assertNotNull(f.admission.claim(attempt(query)), "query=$query")
            assertFalse(f.admission.valid(connection))
            assertFalse(f.admission.registered(connection))
            assertNull(f.admission.account(connection))
        }
    }

    @Test fun `ticket is one shot bound to connection and cannot replay after close`() {
        val f = Fixture().also { it.lobby() }
        val token = f.issue()
        assertNull(f.admission.claim(attempt(token)))
        assertEquals(AuthenticatedPlayerAccount(alice.accountId, alice.provider, alice.subject), f.admission.account(connection))
        assertFalse(f.admission.reconnect(connection))
        assertTrue(f.admission.valid(connection))
        assertFalse(f.admission.valid(ConnectionId("other")))
        assertNull(f.admission.account(ConnectionId("other")))
        assertNotNull(f.admission.claim(attempt(token)))
        assertNotNull(f.admission.claim(attempt(token, ConnectionId("other"))))
        assertTrue(f.admission.validateSlot(connection, 2))
        assertTrue(f.admission.registered(connection))
        f.admission.closed(connection)
        f.admission.closed(connection)
        assertFalse(f.admission.valid(connection))
        assertNull(f.admission.account(connection))
        assertNotNull(f.admission.claim(attempt(token, ConnectionId("after-close"))))
        assertNotEquals(token, f.issue())
    }

    @Test fun `changed or omitted name and fingerprint cannot claim ticket`() {
        val changes: List<(RegistrationAttempt) -> RegistrationAttempt> = listOf(
            { it.copy(claimedName = "alice") }, { it.copy(claimedName = null) },
            { it.copy(clientFingerprint = "fingerprint-changed") }, { it.copy(clientFingerprint = null) },
        )
        for ((index, change) in changes.withIndex()) {
            val f = Fixture().also { it.lobby() }
            val token = f.issue()
            assertNotNull(f.admission.claim(change(attempt(token))), "identity mutation=$index")
            assertFalse(f.admission.valid(connection))
            assertNull(f.admission.account(connection))
        }
    }

    @Test fun `same account cannot hold simultaneous tickets or live connections`() {
        val f = Fixture().also { it.lobby() }
        val token = f.issue()
        assertNull(f.admission.issue(alice, identity))
        assertNull(f.admission.claim(attempt(token)))
        assertNull(f.admission.issue(alice, identity))
        assertTrue(f.admission.registered(connection))
        assertNull(f.admission.issue(alice, identity))
        f.admission.closed(connection)
        assertNotNull(f.admission.issue(alice, identity))
    }

    @Test fun `one connection cannot replace its principal using another accounts ticket`() {
        val f = Fixture().also { it.lobby() }
        val token = f.issue()
        val bobIdentity = ConnectionIdentity(bob.subject, "fingerprint-bob")
        val otherToken = f.issue(bob, bobIdentity)
        assertNull(f.admission.claim(attempt(token)))
        assertNotNull(f.admission.claim(attempt(otherToken, client = bobIdentity)))
        assertEquals(alice.accountId, f.admission.account(connection)?.accountId)
        assertNull(f.admission.claim(attempt(otherToken, ConnectionId("bob"), bobIdentity)))
    }

    @Test fun `racing connections can consume a ticket only once`() {
        val f = Fixture().also { it.lobby() }
        val token = f.issue()
        val ids = (1..8).map { ConnectionId("racer-$it") }
        val ready = CountDownLatch(ids.size)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(ids.size)
        try {
            val futures = ids.map { id -> pool.submit(Callable {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                f.admission.claim(attempt(token, id))
            }) }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val results = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it == null })
            assertEquals(1, ids.count { f.admission.valid(it) })
            assertEquals(1, ids.count { f.admission.account(it) != null })
        } finally {
            start.countDown()
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun `issued ticket expires at thirty seconds even with refreshed publications`() {
        for (seconds in listOf(29L, 30L)) {
            val f = Fixture().also { it.lobby() }
            val token = f.issue()
            f.atSeconds(seconds)
            f.lobby() // Keep readiness fresh; this must not extend the ticket lifetime.
            val rejection = f.admission.claim(attempt(token))
            if (seconds == 29L) assertNull(rejection) else {
                assertNotNull(rejection)
                assertFalse(f.admission.valid(connection))
                assertNotNull(f.admission.issue(alice, identity))
            }
        }
    }

    @Test fun `claim does not extend deadline and expired claim releases account`() {
        val f = Fixture().also { it.lobby() }
        val token = f.issue()
        f.atSeconds(29)
        f.lobby()
        assertNull(f.admission.claim(attempt(token)))
        assertTrue(f.admission.valid(connection))
        f.atSeconds(30)
        f.lobby()
        assertFalse(f.admission.valid(connection))
        assertFalse(f.admission.registered(connection))
        assertFalse(f.admission.validateSlot(connection, 3))
        assertNotNull(f.admission.issue(alice, identity))
    }

    @Test fun `admitted connection does not expire like an unconsumed login ticket`() {
        val f = Fixture().also { it.lobby() }
        assertNull(f.admission.claim(attempt(f.issue())))
        assertTrue(f.admission.registered(connection))
        f.atSeconds(31)
        f.lobby()
        assertTrue(f.admission.valid(connection))
        assertEquals(alice.accountId, f.admission.account(connection)?.accountId)
        assertNull(f.admission.issue(alice, identity))
    }

    @Test fun `stale or invalidated room publication blocks issue claim and final registration`() {
        for (claimed in listOf(false, true)) {
            val f = Fixture().also { it.lobby() }
            val token = f.issue()
            if (claimed) assertNull(f.admission.claim(attempt(token)))
            f.atSeconds(5)
            assertNull(f.admission.issue(bob, ConnectionIdentity(bob.subject, "fingerprint-bob")))
            assertNotNull(f.admission.claim(attempt(token, ConnectionId("stale"))))
            assertFalse(f.admission.valid(connection))
            assertFalse(f.admission.registered(connection))
            f.lobby()
            f.admission.invalidate()
            assertNull(f.admission.issue(bob, ConnectionIdentity(bob.subject, "fingerprint-bob")))
            assertNotNull(f.admission.claim(attempt(token)))
            assertFalse(f.admission.validateSlot(connection, 3))
        }
    }

    @Test fun `room reset invalidates unclaimed claimed and admitted tickets`() {
        for (stage in 0..2) {
            val f = Fixture().also { it.lobby() }
            val token = f.issue()
            if (stage >= 1) assertNull(f.admission.claim(attempt(token)))
            if (stage == 2) assertTrue(f.admission.registered(connection))
            f.admission.reset()
            assertFalse(f.admission.valid(connection), "stage=$stage")
            assertFalse(f.admission.registered(connection))
            assertNull(f.admission.account(connection))
            assertNull(f.admission.issue(alice, identity))
            f.lobby()
            assertNotNull(f.admission.claim(attempt(token)))
            assertFalse(f.admission.valid(connection))
            assertNotEquals(token, f.issue())
        }
    }

    @Test fun `reset clears old fingerprint ownership and connected slots`() {
        val f = Fixture().also { it.lobby(listOf(participant(connected = true))) }
        val client = ConnectionIdentity(bob.subject, identity.clientFingerprint)
        assertNull(f.admission.issue(bob, client))
        f.admission.reset()
        f.lobby()
        assertNull(f.admission.claim(attempt(f.issue(bob, client), client = client)))
        assertTrue(f.admission.validateSlot(connection, 3))
    }

    @Test fun `match and lobby transitions invalidate old uncompleted authorization`() {
        for (transition in 0..2) for (claimed in listOf(false, true)) {
            val f = Fixture()
            if (transition == 0) f.lobby() else f.match()
            val token = f.issue()
            if (claimed) assertNull(f.admission.claim(attempt(token)))
            when (transition) {
                0 -> f.match()
                1 -> f.lobby()
                else -> f.match(matchId = "match-next")
            }
            assertNotNull(f.admission.claim(attempt(token, ConnectionId("replay"))))
            assertFalse(f.admission.valid(connection), "transition=$transition claimed=$claimed")
            assertFalse(f.admission.registered(connection))
        }
    }

    @Test fun `same match reconnect restores original account and requires exact slot`() {
        val f = Fixture().also { it.match() }
        val token = f.issue()
        assertNull(f.admission.claim(attempt(token)))
        assertTrue(f.admission.reconnect(connection))
        assertEquals(alice.accountId, f.admission.account(connection)?.accountId)
        assertFalse(f.admission.validateSlot(connection, null))
        assertFalse(f.admission.validateSlot(connection, 2))
        assertTrue(f.admission.validateSlot(connection, 3))
        assertTrue(f.admission.registered(connection))
        f.admission.closed(connection)
        f.match()
        assertNotNull(f.admission.claim(attempt(token, ConnectionId("replay"))))
        assertNull(f.admission.claim(attempt(f.issue(), ConnectionId("reconnect-again"))))
    }

    @Test fun `match binding uses logical match id not origin timestamps or technical generation`() {
        val f = Fixture().also { it.match() }
        val token = f.issue()
        val nextGeneration = MatchGeneration(2)
        f.admission.publish(snapshot(listOf(participant(generation = nextGeneration)), "match-original",
            generation = nextGeneration, startedAt = Instant.ofEpochSecond(99), startedAtNanos = 99L),
            inLobby = false, admitting = true, reconnectInMatch = true)
        assertNull(f.admission.claim(attempt(token)))
        assertTrue(f.admission.valid(connection))
        assertTrue(f.admission.validateSlot(connection, 3))
    }

    @Test fun `running room without proven match origin cannot issue or use reconnect ticket`() {
        val f = Fixture().also { it.match() }
        val token = f.issue()
        assertNull(f.admission.claim(attempt(token)))
        f.admission.publish(snapshot(listOf(participant())), inLobby = false, admitting = true)
        assertFalse(f.admission.valid(connection))
        assertFalse(f.admission.registered(connection))
        assertNull(f.admission.issue(bob, ConnectionIdentity(bob.subject, "fingerprint-bob")))
    }

    @Test fun `new account cannot inherit old participant by matching name and fingerprint`() {
        val f = Fixture().also { it.match() }
        val impersonator = alice.copy(accountId = "new-account-same-name")
        assertNull(f.admission.issue(impersonator, identity))
        assertNull(f.admission.issue(bob, ConnectionIdentity(bob.subject, "fingerprint-bob")))
        assertNotNull(f.admission.issue(alice, identity))
    }

    @Test fun `unauthenticated or unidentifiable old participant cannot authorize reconnect`() {
        for (old in listOf(participant().copy(authenticatedAccount = null), participant().copy(participantId = null))) {
            val f = Fixture().also { it.match(listOf(old)) }
            assertNull(f.admission.issue(alice, identity))
        }
    }

    @Test fun `connected participant or missing and changed fingerprint cannot obtain reconnect`() {
        for (old in listOf(participant(connected = true), participant(fingerprint = null),
            participant(fingerprint = ""), participant(fingerprint = "different"))) {
            val f = Fixture().also { it.match(listOf(old)) }
            assertNull(f.admission.issue(alice, identity))
        }
        val f = Fixture().also { it.match() }
        assertNull(f.admission.issue(alice, identity.copy(clientFingerprint = null)))
        assertNull(f.admission.issue(alice, identity.copy(clientFingerprint = "different")))
    }

    @Test fun `participant disappearance slot identity and connection changes revoke outstanding ticket`() {
        val mutations = listOf(emptyList(), listOf(participant(id = "replacement")),
            listOf(participant(slot = 4)), listOf(participant(connected = true)))
        for ((index, changed) in mutations.withIndex()) for (claimed in listOf(false, true)) {
            val f = Fixture().also { it.match() }
            val token = f.issue()
            if (claimed) assertNull(f.admission.claim(attempt(token)))
            f.match(changed)
            if (claimed) {
                assertFalse(f.admission.valid(connection), "mutation=$index after claim")
                assertFalse(f.admission.validateSlot(connection, 3))
                assertFalse(f.admission.registered(connection))
            } else assertNotNull(f.admission.claim(attempt(token)), "mutation=$index before claim")
        }
    }

    @Test fun `participant fingerprint changes before claim reject reconnect ticket`() {
        val f = Fixture().also { it.match() }
        val token = f.issue()
        f.match(listOf(participant(fingerprint = "changed")))
        assertNotNull(f.admission.claim(attempt(token)))
        assertFalse(f.admission.valid(connection))
    }

    @Test fun `participant fingerprint changes after claim revoke reconnect authorization`() {
        val f = Fixture().also { it.match() }
        assertNull(f.admission.claim(attempt(f.issue())))
        f.match(listOf(participant(fingerprint = "changed")))
        assertFalse(f.admission.valid(connection))
        assertFalse(f.admission.validateSlot(connection, 3))
        assertFalse(f.admission.registered(connection))
    }

    @Test fun `connected lobby fingerprint belongs to account id not a reused display name`() {
        val f = Fixture().also { it.lobby(listOf(participant(connected = true))) }
        assertNull(f.admission.issue(alice.copy(accountId = "new-account"), identity))
        assertNull(f.admission.issue(bob, ConnectionIdentity(bob.subject, identity.clientFingerprint)))
        assertNotNull(f.admission.issue(bob, ConnectionIdentity(bob.subject, "fingerprint-bob")))
    }

    @Test fun `claimed fingerprint cannot be reused by another account before roster catches up`() {
        val f = Fixture().also { it.lobby() }
        assertNull(f.admission.claim(attempt(f.issue())))
        assertNull(f.admission.issue(bob, ConnectionIdentity(bob.subject, identity.clientFingerprint)))
        assertTrue(f.admission.registered(connection))
        assertNull(f.admission.issue(bob, ConnectionIdentity(bob.subject, identity.clientFingerprint)))
    }

    @Test fun `two pending tickets with same fingerprint cannot authorize two accounts`() {
        val f = Fixture().also { it.lobby() }
        val first = f.issue()
        val otherIdentity = ConnectionIdentity(bob.subject, identity.clientFingerprint)
        val second = f.admission.issue(bob, otherIdentity)
        assertNull(f.admission.claim(attempt(first)))
        // Reserving the fingerprint at issue or rejecting the second claim are both safe.
        if (second != null) {
            assertNotNull(f.admission.claim(attempt(second, ConnectionId("other"), otherIdentity)))
            assertFalse(f.admission.valid(ConnectionId("other")))
        }
    }

    @Test fun `new fingerprint ownership after issue must be rechecked at claim`() {
        val f = Fixture().also { it.lobby() }
        val token = f.issue()
        f.lobby(listOf(participant(bob, identity.clientFingerprint, slot = 4, connected = true, id = "participant-bob")))
        assertNotNull(f.admission.claim(attempt(token)))
        assertFalse(f.admission.valid(connection))
        assertNull(f.admission.account(connection))
    }

    @Test fun `new fingerprint ownership after claim must prevent final registration even in another slot`() {
        val f = Fixture().also { it.lobby() }
        assertNull(f.admission.claim(attempt(f.issue())))
        f.lobby(listOf(participant(bob, identity.clientFingerprint, slot = 4, connected = true, id = "participant-bob")))
        assertFalse(f.admission.validateSlot(connection, 3))
        assertFalse(f.admission.registered(connection))
    }

    @Test fun `lobby slot validation never lets new account overwrite a connected owner`() {
        for (publishAfterClaim in listOf(false, true)) {
            val f = Fixture().also { it.lobby() }
            val owner = participant(bob, "fingerprint-bob", connected = true, id = "participant-bob")
            if (!publishAfterClaim) f.lobby(listOf(owner))
            assertNull(f.admission.claim(attempt(f.issue())))
            if (publishAfterClaim) f.lobby(listOf(owner))
            assertFalse(f.admission.validateSlot(connection, null))
            assertFalse(f.admission.validateSlot(connection, 3))
            assertTrue(f.admission.validateSlot(connection, 4))
        }
    }

    @Test fun `reconnect cannot overwrite another connected account in its original slot`() {
        val f = Fixture().also { it.match() }
        assertNull(f.admission.claim(attempt(f.issue())))
        val owner = participant(bob, "fingerprint-bob", connected = true, id = "participant-bob")
        f.match(listOf(participant(), owner))
        assertFalse(f.admission.validateSlot(connection, 3))
        assertFalse(f.admission.validateSlot(connection, 4))
    }
}
