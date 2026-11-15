package tserver.runtime.notification

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.room.*
import tserver.game.*

class SessionRoomViewTest {
    private val session = SessionId("session")
    private val generation = MatchGeneration(3)
    private val scope = MessageScope("session", "instance", 3, RoomPhase.IN_MATCH)

    private fun player(id: String, slot: Int, connected: Boolean = true) = PlayerView(
        id = PlayerId(id), generation = generation, slot = slot, connected = connected,
        remoteHuman = true, joinSequence = slot.toLong(), name = id,
        team = LobbyTeam.Fixed(slot), ai = false, spectator = false,
        participantId = MatchParticipantId("participant-$id"),
    )

    private fun snapshot(players: List<PlayerView>, participants: List<PlayerView> = players,
                         start: List<PlayerView>? = null) =
        MatchSnapshot(session, generation, 5, players, participants, startParticipants = start)

    private fun SessionRoomView.Lease.current() = (snapshot() as RoomViewResult.Available).snapshot

    @Test fun `live account changes do not rewrite the frozen start account`() {
        val account = AuthenticatedPlayerAccount("account", "host", "subject")
        val expected = tserver.api.AuthenticatedAccount("account", "host", "subject")
        val alice = player("alice", 0).copy(authenticatedAccount = account, clientFingerprint = "claim")
        val view = SessionRoomView(id = { "match" })
        val lease = view.lease { true }
        try {
            view.observe(snapshot(listOf(alice), start = listOf(alice)), scope, emptyList())
            val first = lease.current()
            assertEquals(expected, first.connections.single().authenticatedAccount)
            assertEquals(expected, first.roster!!.entries.single().authenticatedAccount)
            val anonymous = alice.copy(id = PlayerId("reconnected"), authenticatedAccount = null)
            view.observe(snapshot(listOf(anonymous)), scope, emptyList())
            assertNull(lease.current().connections.single().authenticatedAccount)
            assertEquals(expected, lease.current().roster!!.entries.single().authenticatedAccount)
            assertEquals(RosterState.READY, lease.current().roster!!.state)
            view.observe(snapshot(emptyList(), listOf(alice.copy(connected = false))), scope, emptyList())
            assertEquals(expected, lease.current().roster!!.entries.single().authenticatedAccount)
            view.observe(snapshot(listOf(anonymous), start = listOf(anonymous)), scope, emptyList())
            assertEquals(RosterState.CONFLICT, lease.current().roster!!.state,
                "changed authoritative start authentication must not silently replace frozen proof")
            assertEquals(expected, lease.current().roster!!.entries.single().authenticatedAccount)
        } finally { view.close() }
    }

    @Test
    fun `partial roster retains offline participants without fabricating a message target`() {
        var now = 0L
        val view = SessionRoomView(clock = { now }, id = { "match-1" }, collectionTimeoutNanos = 10)
        val lease = view.lease { true }
        val alice = player("alice", 0)
        val bob = player("bob", 1, connected = false)
        view.observe(snapshot(listOf(alice), listOf(alice, bob)), scope, emptyList())
        val first = lease.current()
        assertEquals(listOf("alice"), first.connections.map { it.playerId })
        assertNull(first.connections.single().target)
        assertEquals(RosterState.COLLECTING, first.roster!!.state)
        assertEquals(listOf("participant-alice", "participant-bob"), first.roster!!.entries.map { it.participantId })
        assertTrue(first.roster!!.entries.all { it.connectionAtStart == null })
        assertTrue(first.roster!!.entries.all { it.remoteHuman })
        now = 11
        view.observe(snapshot(listOf(alice), listOf(alice, bob)), scope, emptyList())
        assertEquals(RosterState.INCOMPLETE, lease.current().roster!!.state)
        assertEquals(first.currentMatch, lease.current().currentMatch)
        assertThrows(UnsupportedOperationException::class.java) {
            (first.roster!!.entries as MutableList).clear()
        }
        view.close()
    }

    @Test
    fun `only explicit complete start roster becomes ready and is frozen`() {
        val view = SessionRoomView(id = { "match" })
        val lease = view.lease { true }
        val alice = player("alice", 0)
        val bob = player("bob", 1)
        view.observe(snapshot(listOf(alice, bob), start = listOf(alice, bob)), scope, emptyList())
        val first = lease.current()
        assertEquals(RosterState.READY, first.roster!!.state)
        view.observe(snapshot(listOf(alice.copy(name = "renamed")),
            listOf(alice.copy(name = "renamed"), bob.copy(connected = false))),
            scope.copy(instanceId = "reconnected"), emptyList())
        val next = lease.current()
        assertEquals(first.currentMatch, next.currentMatch)
        assertEquals("alice", next.roster!!.entries.first().nameAtStart)
        assertEquals(RosterState.READY, next.roster!!.state)
        view.observe(snapshot(listOf(alice), listOf(alice, bob, player("intruder", 2))), scope, emptyList())
        assertEquals(RosterState.CONFLICT, lease.current().roster!!.state)
        view.close()
    }

    @Test
    fun `invalid or duplicate authoritative evidence never becomes ready`() {
        val view = SessionRoomView(id = { "match" })
        val lease = view.lease { true }
        val alice = player("alice", 0)
        view.observe(snapshot(listOf(alice), start = listOf(alice, alice.copy(slot = 1))), scope, emptyList())
        assertEquals(RosterState.CONFLICT, lease.current().roster!!.state)
        view.close()
    }

    @Test
    fun `duplicate observed participant is a conflict even before completeness is known`() {
        val view = SessionRoomView(id = { "match" })
        val lease = view.lease { true }
        val alice = player("alice", 0)
        view.observe(snapshot(listOf(alice), listOf(alice, alice.copy(slot = 1))), scope, emptyList())
        assertEquals(RosterState.CONFLICT, lease.current().roster!!.state)
        assertTrue(RosterProblem.DUPLICATE_PARTICIPANT in lease.current().roster!!.problems)
        view.close()
    }

    @Test
    fun `team changes after the roster was frozen are reported as conflicts`() {
        val view = SessionRoomView(id = { "match" })
        val lease = view.lease { true }
        val alice = player("alice", 0)
        view.observe(snapshot(listOf(alice), start = listOf(alice)), scope, emptyList())
        view.observe(snapshot(listOf(alice.copy(team = LobbyTeam.Fixed(9)))), scope, emptyList())
        assertEquals(RosterState.CONFLICT, lease.current().roster!!.state)
        view.close()
    }

    @Test
    fun `subscription is scoped to lease and does not fire for tick only changes`() {
        var active = true
        val view = SessionRoomView(id = { "match" })
        val lease = view.lease { active }
        var callbacks = 0
        lease.subscribe { callbacks++ }
        val alice = player("alice", 0)
        view.observe(snapshot(listOf(alice)), scope, emptyList())
        view.observe(snapshot(listOf(alice)).copy(tick = 6), scope, emptyList())
        assertEquals(1, callbacks)
        active = false
        view.observe(snapshot(listOf(alice, player("bob", 1))), scope, emptyList())
        assertEquals(1, callbacks)
        assertEquals(RoomViewFailure.OWNER_CLOSED, (lease.snapshot() as RoomViewResult.Rejected).reason)
        lease.close()
        view.close()
    }

    @Test
    fun `new generation receives a new match identity`() {
        var nextId = 0
        val view = SessionRoomView(id = { "match-${++nextId}" })
        val lease = view.lease { true }
        val alice = player("alice", 0)
        view.observe(snapshot(listOf(alice)), scope, emptyList())
        val first = lease.current().currentMatch
        view.observe(snapshot(listOf(alice)).copy(generation = MatchGeneration(4), players = emptyList(),
            participants = emptyList()), scope.copy(generation = 4), emptyList())
        assertNotEquals(first, lease.current().currentMatch)
        view.close()
    }

    @Test
    fun `trusted start ID joins engine origin while connection loss and resync keep frozen AI roster`() {
        val view = SessionRoomView(id = { error("must use logical match ID") })
        val lease = view.lease { true }
        val origin = MatchTimeOrigin("engine-match", java.time.Instant.EPOCH, 1)
        val facts = MatchStartFacts(origin, generation, 0)
        val ai = player("ai", 1, false).copy(ai = true, remoteHuman = false)
        val human = player("human", 0)
        view.observe(snapshot(listOf(human), listOf(human, ai), listOf(human, ai)).copy(startFacts = facts), scope, emptyList())
        val first = lease.current()
        assertEquals(origin.matchId, first.currentMatch!!.matchId.value)
        assertEquals(RosterState.READY, first.roster!!.state)
        view.observe(snapshot(emptyList(), listOf(human.copy(connected = false), ai)).copy(startFacts = facts, tick = 0),
            scope.copy(instanceId = "reconnected"), emptyList())
        assertEquals(first.currentMatch, lease.current().currentMatch)
        assertEquals(first.roster!!.entries, lease.current().roster!!.entries)
        assertTrue(lease.current().roster!!.entries.all { it.connectionAtStart == null })
        view.close()
    }

    @Test
    fun `trusted origin alone cannot fabricate complete roster and new match resets it`() {
        var now = 0L
        val view = SessionRoomView(clock = { now }, collectionTimeoutNanos = 10)
        val lease = view.lease { true }
        val alice = player("alice", 0)
        val origin = MatchTimeOrigin("one", java.time.Instant.EPOCH, 1)
        val facts = MatchStartFacts(origin, generation, 0)
        view.observe(snapshot(listOf(alice)).copy(startFacts = facts), scope, emptyList())
        now = 11
        view.observe(snapshot(listOf(alice)).copy(startFacts = facts), scope, emptyList())
        assertEquals(RosterState.INCOMPLETE, lease.current().roster!!.state)
        assertEquals("one", lease.current().currentMatch!!.matchId.value)
        view.observe(snapshot(listOf(alice), start = listOf(alice)).copy(startFacts = facts), scope, emptyList())
        assertEquals(RosterState.READY, lease.current().roster!!.state)
        val next = facts.copy(origin = origin.copy(matchId = "two"))
        view.observe(snapshot(emptyList()).copy(startFacts = next), scope, emptyList())
        assertEquals("two", lease.current().currentMatch!!.matchId.value)
        assertEquals(RosterState.COLLECTING, lease.current().roster!!.state)
        assertTrue(lease.current().roster!!.entries.isEmpty())
        view.close()
    }

    @Test
    fun `mismatched generation evidence cannot make ready and clear retires previous roster`() {
        val view = SessionRoomView(id = { "fallback" })
        val lease = view.lease { true }
        val alice = player("alice", 0)
        val facts = MatchStartFacts(MatchTimeOrigin("old", java.time.Instant.EPOCH, 1), MatchGeneration(2), 0)
        view.observe(snapshot(listOf(alice), start = listOf(alice)).copy(startFacts = facts), scope, emptyList())
        assertEquals(RosterState.CONFLICT, lease.current().roster!!.state)
        view.clear()
        view.observe(snapshot(emptyList()), scope, emptyList())
        assertEquals(RosterState.COLLECTING, lease.current().roster!!.state)
        assertTrue(lease.current().roster!!.entries.isEmpty())
        view.observe(snapshot(listOf(alice)), scope.copy(sessionId = "another"), emptyList())
        assertNull(view.snapshotForHost())
        view.close()
    }
}
