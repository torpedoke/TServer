package tserver.runtime.notification

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.api.match.*
import tserver.api.room.*
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.MatchEvent
import tserver.runtime.MatchEventContext
import tserver.runtime.MatchParticipant
import tserver.runtime.MatchResult
import tserver.runtime.MatchResultSource
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

class SessionMatchHistoryTest {
    @Test
    fun `ticks pagination and overflow are exact and never allocate from an unbounded limit`() {
        val history = SessionMatchHistory()
        val scope = scope(1)
        history.observeScope(scope)
        val empty = page(history.query(0, 32, null))
        assertTrue(empty.entries.isEmpty())
        assertNull(empty.oldestSequence)
        assertNull(empty.newestSequence)
        assertEquals(0L, empty.droppedThroughSequence)
        assertFalse(empty.cursorGap)
        assertFalse(empty.hasMore)
        assertEquals(0L, empty.nextAfterSequence)
        (1L..3L).forEach { assertTrue(record(history, it)) }
        val first = page(history.query(0, 2, null))
        assertEquals(listOf(1L, 2L), first.entries.map { it.sequence })
        assertEquals(1L, first.oldestSequence)
        assertEquals(3L, first.newestSequence)
        assertTrue(first.hasMore)
        val second = page(history.query(first.nextAfterSequence, 2, first.session))
        assertEquals(listOf(3L), second.entries.map { it.sequence })
        assertFalse(second.hasMore)
        assertFalse(second.cursorGap)
        assertTrue(page(history.query(3, 2, first.session)).entries.isEmpty())
        for (limit in listOf(Int.MIN_VALUE, -1, 0, 65, Int.MAX_VALUE)) {
            assertRejected(MatchHistoryFailure.INVALID_ARGUMENT, history.query(0, limit, null))
        }
        assertRejected(MatchHistoryFailure.INVALID_ARGUMENT, history.query(-1, 32, first.session))
        assertRejected(MatchHistoryFailure.CURSOR_CONTEXT_REQUIRED, history.query(1, 32, null))
        assertRejected(MatchHistoryFailure.CURSOR_AHEAD, history.query(Long.MAX_VALUE, 32, first.session))
        (4L..66L).forEach { assertTrue(record(history, it)) }
        val overflow = page(history.query(0, 64, null))
        assertEquals((3L..66L).toList(), overflow.entries.map { it.sequence })
        assertEquals(3L, overflow.oldestSequence)
        assertEquals(66L, overflow.newestSequence)
        assertEquals(2L, overflow.droppedThroughSequence)
        assertTrue(overflow.cursorGap)
        assertFalse(page(history.query(2, 64, overflow.session)).cursorGap)
        assertTrue(page(history.query(1, 64, overflow.session)).cursorGap)
        assertFalse(record(history, 1), "Evicted generations must not return as new results")
        assertFalse(record(history, 66))
        assertEquals(66L, page(history.query(66, 64, overflow.session)).nextAfterSequence)
        history.close()
    }

    @Test
    fun `trusted logical origin survives resync without a second result id`() {
        val history = SessionMatchHistory()
        history.observeScope(scope(1))
        assertTrue(record(history, 1, logicalId = "real-match", startNanos = 100))
        val original = page(history.query(0, 32, null)).entries.single()
        assertEquals(MatchId("real-match"), original.match!!.matchId)
        assertEquals(MatchHistoryQuality.CORRELATED, original.quality)
        assertTrue(original.problems.isEmpty())
        history.observeScope(scope(2))
        assertFalse(record(history, 2, logicalId = "real-match", startNanos = 100))
        assertEquals(1, page(history.query(0, 64, null)).entries.size)
        assertTrue(record(history, 3, logicalId = "next-match", startNanos = 200))
        assertFalse(record(history, 4, logicalId = "real-match", startNanos = 100))
        assertEquals(listOf("real-match", "next-match"), page(history.query(0, 64, null)).entries.map { it.match!!.matchId.value })
        history.close()
    }

    @Test
    fun `quality never invents origin result tick or complete roster`() {
        val history = SessionMatchHistory()
        history.observeScope(scope(1))
        assertTrue(record(history, 1, origin = false, resultTick = -1))
        val unknown = page(history.query(0, 32, null)).entries.single()
        assertNull(unknown.match, "The RoomView compatibility/random ID is not real-match evidence")
        assertNull(unknown.startedAt)
        assertNull(unknown.sampledTick)
        assertEquals(MatchHistoryQuality.PARTIAL, unknown.quality)
        assertTrue(unknown.problems.containsAll(listOf(MatchHistoryProblem.START_FACTS_UNAVAILABLE,
            MatchHistoryProblem.RESULT_TICK_UNAVAILABLE, MatchHistoryProblem.MATCH_REF_UNAVAILABLE)))
        assertTrue(record(history, 2, rosterState = RosterState.INCOMPLETE, startTick = null))
        val incomplete = page(history.query(0, 32, null)).entries.last()
        assertEquals(RosterState.INCOMPLETE, incomplete.rosterState)
        assertEquals(listOf(RosterProblem.START_ROSTER_UNCONFIRMED), incomplete.rosterProblems)
        assertEquals(MatchHistoryQuality.PARTIAL, incomplete.quality)
        assertTrue(MatchHistoryProblem.ROSTER_NOT_READY in incomplete.problems)
        assertFalse(MatchHistoryProblem.RESULT_PARTICIPANTS_MISMATCH in incomplete.problems)
        assertTrue(MatchHistoryProblem.START_TICK_UNAVAILABLE in incomplete.problems)
        assertTrue(record(history, 3, mismatch = true))
        val mismatch = page(history.query(0, 32, null)).entries.last()
        assertNull(mismatch.match)
        assertTrue(MatchHistoryProblem.MATCH_REF_UNAVAILABLE in mismatch.problems)
        val sample = snapshot(4)
        assertTrue(history.record(event(scope(4)), 40, sample, null))
        assertTrue(MatchHistoryProblem.ROOM_VIEW_UNAVAILABLE in page(history.query(0, 32, null)).entries.last().problems)
        val invalid = snapshot(5).let { it.copy(startFacts = it.startFacts!!.copy(generation = MatchGeneration(4))) }
        assertTrue(history.record(event(scope(5)), 50, invalid, view(invalid)))
        assertTrue(MatchHistoryProblem.START_FACTS_MISMATCH in page(history.query(0, 32, null)).entries.last().problems)
        history.close()
    }

    @Test
    fun `unknown result ids with otherwise matching slots and teams stay partial`() {
        val valid = event(scope(1))
        assertParticipantMismatch(valid.copy(winners = listOf(valid.winners.single().copy(participantId = "new-winner"))))
        assertParticipantMismatch(valid.copy(losers = listOf(valid.losers.single().copy(participantId = "new-loser"))))
    }

    @Test
    fun `duplicate and overlapping result identities stay partial even when renamed`() {
        val valid = event(scope(1))
        val renamedWinner = valid.winners.single().copy(name = "Renamed winner")
        val renamedLoser = valid.losers.single().copy(name = "Renamed loser")
        for (invalid in listOf(
            valid.copy(winners = valid.winners + renamedWinner),
            valid.copy(losers = valid.losers + renamedLoser),
            valid.copy(losers = valid.losers + renamedWinner),
            valid.copy(winners = valid.winners + renamedLoser),
        )) assertParticipantMismatch(invalid)
    }

    @Test
    fun `known result ids must match their own frozen slot and team`() {
        val valid = event(scope(1))
        for (invalid in listOf(
            valid.copy(winners = listOf(valid.winners.single().copy(slot = 1))),
            valid.copy(losers = listOf(valid.losers.single().copy(slot = 0))),
            valid.copy(winners = listOf(valid.winners.single().copy(team = 1))),
            valid.copy(losers = listOf(valid.losers.single().copy(team = 0))),
            valid.copy(winners = listOf(valid.winners.single().copy(team = null))),
            valid.copy(losers = listOf(valid.losers.single().copy(team = null))),
        )) assertParticipantMismatch(invalid)
    }

    @Test
    fun `results must cover every frozen non spectator rather than an empty READY fixture`() {
        val valid = event(scope(1))
        assertParticipantMismatch(valid.copy(winners = emptyList()))
        assertParticipantMismatch(valid.copy(losers = emptyList()))
        assertParticipantMismatch(valid.copy(winners = emptyList(), losers = emptyList()))
        assertParticipantMismatch(valid, snapshot(1, players = emptyList()))
    }

    @Test
    fun `complete results correlate regardless of names order and victory partition`() {
        val valid = event(scope(1))
        for (result in listOf(
            valid,
            valid.copy(winners = listOf(valid.winners.single().copy(name = "Renamed winner")),
                losers = listOf(valid.losers.single().copy(name = "Renamed loser"))),
            valid.copy(winners = emptyList(), losers = valid.losers + valid.winners),
            valid.copy(winners = valid.losers + valid.winners, losers = emptyList()),
        )) {
            val entry = recordedEntry(result)
            assertEquals(MatchHistoryQuality.CORRELATED, entry.quality)
            assertTrue(entry.problems.isEmpty())
            assertEquals(result.winners, entry.winners)
            assertEquals(result.losers, entry.losers)
            assertEquals(result.source, entry.source)
        }
    }

    @Test
    fun `spectators are not required in results and cannot be reported as contestants`() {
        val sample = snapshot(1).let { original ->
            snapshot(1, players = original.players + startPlayer(1, "spectator", 2, spectator = true))
        }
        val valid = event(scope(1))
        val entry = recordedEntry(valid, sample)
        assertEquals(RosterState.READY, entry.rosterState)
        assertEquals(MatchHistoryQuality.CORRELATED, entry.quality)
        assertTrue(entry.problems.isEmpty())
        val spectator = ResultParticipant("spectator", "Spectator", 2, null)
        assertParticipantMismatch(valid.copy(winners = valid.winners + spectator), sample)
        assertParticipantMismatch(valid.copy(losers = valid.losers + spectator), sample)
    }

    @Test
    fun `correlation stays bounded at the participant limit and never reads truncated tails`() {
        val players = List(1024) { startPlayer(1, "p-$it", it) }
        val sample = snapshot(1, players = players)
        val participants = players.map { ResultParticipant(it.participantId!!.value, it.name!!, it.slot,
            (it.team as LobbyTeam.Fixed).index) }
        val complete = event(scope(1), participants.take(512), participants.drop(512))
        assertEquals(MatchHistoryQuality.CORRELATED, recordedEntry(complete, sample).quality)
        assertParticipantMismatch(complete, snapshot(1, players = players + startPlayer(1, "extra", 1024)))
        assertEquals(MatchHistoryQuality.CORRELATED, recordedEntry(complete,
            snapshot(1, players = players + startPlayer(1, "spectator", 1024, spectator = true))).quality)

        var reads = 0
        val huge = object : AbstractList<ResultParticipant>() {
            override val size: Int get() = Int.MAX_VALUE
            override fun get(index: Int): ResultParticipant {
                check(index in participants.indices) { "Must not inspect unretained result participants" }
                reads++
                return participants[index]
            }
        }
        val truncated = recordedEntry(event(scope(1), huge, huge), sample)
        assertEquals(1024, reads, "Only the bounded winners prefix may be read; losers have no remaining capacity")
        assertEquals(participants, truncated.winners)
        assertTrue(truncated.losers.isEmpty())
        assertEquals(Int.MAX_VALUE, truncated.winnerCount)
        assertEquals(Int.MAX_VALUE, truncated.loserCount)
        assertEquals(MatchHistoryQuality.PARTIAL, truncated.quality)
        assertEquals(listOf(MatchHistoryProblem.PARTICIPANTS_TRUNCATED), truncated.problems)
    }

    @Test
    fun `participant bounds and immutable copies detach caller lists and old pages`() {
        val history = SessionMatchHistory()
        history.observeScope(scope(1))
        val winners = mutableListOf(ResultParticipant("winner", "Winner", 0, 0))
        val losers = mutableListOf(ResultParticipant("loser", "Loser", 1, 1))
        val sample = snapshot(1)
        assertTrue(history.record(RoomEvent.MatchFinished(scope(1), 1, RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT,
            winners, losers), 10, sample, view(sample)))
        val first = page(history.query(0, 32, null))
        winners.clear(); losers.clear()
        val entry = first.entries.single()
        assertEquals(MatchHistoryQuality.CORRELATED, entry.quality)
        assertEquals("winner", entry.winners.single().participantId)
        assertEquals("loser", entry.losers.single().participantId)
        assertThrows(UnsupportedOperationException::class.java) { (entry.winners as MutableList).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (entry.losers as MutableList).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (entry.rosterProblems as MutableList).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (entry.problems as MutableList).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (first.entries as MutableList).clear() }
        val large = List(800) { ResultParticipant("p-$it", "Player $it", it, 0) }
        val second = snapshot(2)
        assertTrue(history.record(RoomEvent.MatchFinished(scope(2), 2, RoomResultSource.INFERRED_STANDARD_ELIMINATION,
            large, large), 20, second, view(second)))
        val truncated = page(history.query(0, 32, null)).entries.last()
        assertEquals(1024, truncated.winners.size + truncated.losers.size)
        assertEquals(800, truncated.winnerCount)
        assertEquals(800, truncated.loserCount)
        assertEquals(MatchHistoryQuality.PARTIAL, truncated.quality)
        assertTrue(MatchHistoryProblem.PARTICIPANTS_TRUNCATED in truncated.problems)
        assertEquals(1, first.entries.size, "Previously returned pages must not grow")
        history.close()
        assertEquals(1, first.entries.size, "Close invalidates access, not immutable DTOs already returned")
    }

    @Test
    fun `wrong threads invalidation and same session id recreation cannot reuse a cursor`() {
        val history = SessionMatchHistory()
        assertRejected(MatchHistoryFailure.UNAVAILABLE, history.query(0, 32, null))
        history.observeScope(scope(1))
        record(history, 1)
        val first = page(history.query(0, 32, null))
        val result = AtomicReference<MatchHistoryResult>()
        val thread = Thread { result.set(history.query(0, 32, null)) }
        thread.start(); thread.join()
        assertRejected(MatchHistoryFailure.WRONG_THREAD, result.get())
        history.unavailable()
        assertRejected(MatchHistoryFailure.UNAVAILABLE, history.query(0, 32, first.session))
        history.observeScope(scope(2, RoomPhase.LOBBY))
        assertEquals(1, page(history.query(0, 32, first.session)).entries.size)
        history.observeSession("other")
        assertRejected(MatchHistoryFailure.SESSION_CHANGED, history.query(1, 32, first.session))
        assertRejected(MatchHistoryFailure.UNAVAILABLE, history.query(0, 32, null))
        history.observeScope(scope(1).copy(sessionId = "other"))
        val other = page(history.query(0, 32, null))
        assertTrue(other.entries.isEmpty())
        history.invalidate()
        history.observeScope(scope(1).copy(sessionId = "other"))
        val recreated = page(history.query(0, 32, null))
        assertNotEquals(other.session.historyId, recreated.session.historyId)
        assertRejected(MatchHistoryFailure.SESSION_CHANGED, history.query(0, 32, other.session))
        history.close()
        assertRejected(MatchHistoryFailure.OWNER_CLOSED, history.query(0, 32, null))
    }

    @Test
    fun `legacy events implementations inherit an unsupported default without subscribe changes`() {
        val legacy = object : PluginEvents {
            override fun subscribe(listener: RoomEventListener) = Registration { }
        }
        assertRejected(MatchHistoryFailure.UNSUPPORTED, legacy.matchHistory())
        assertRejected(MatchHistoryFailure.UNSUPPORTED, PluginEvents.Unsupported.matchHistory())
        assertEquals(listOf(MessageScope::class.java, Long::class.javaPrimitiveType, RoomResultSource::class.java,
            List::class.java, List::class.java), RoomEvent.MatchFinished::class.java.constructors.single().parameterTypes.toList())
    }

    @Test
    fun `late plugins query accepted facts but subscriptions never replay them`() {
        Harness().use { harness ->
            harness.observe(listOf(harness.finished())) // no listeners existed when the result arrived
            val late = harness.services("late")
            val received = mutableListOf<RoomEvent>()
            late.events.subscribe { received += it }
            val first = page(late.events.matchHistory())
            val entry = first.entries.single()
            assertEquals("real-1", entry.match!!.matchId.value)
            assertEquals(10L, entry.sampledTick)
            assertEquals(RosterState.READY, entry.rosterState)
            assertEquals(MatchHistoryQuality.CORRELATED, entry.quality)
            assertTrue(received.isEmpty())
            repeat(3) {
                harness.observe(listOf(harness.finished()))
                assertEquals(1, page(late.events.matchHistory()).entries.size)
            }
            assertTrue(received.isEmpty(), "Querying or a late listener must not replay MatchFinished")
            val observer = harness.services("observer")
            var callbackCount = 0
            observer.events.subscribe { if (it is RoomEvent.MatchFinished) callbackCount++ }
            harness.game.generation = MatchGeneration(2)
            harness.game.logicalId = "real-2"
            harness.game.startNanos = 200
            harness.observe(listOf(harness.finished()))
            assertEquals(1, callbackCount)
            assertEquals(1, received.filterIsInstance<RoomEvent.MatchFinished>().size)
            assertEquals(2, page(late.events.matchHistory()).entries.size)
            assertEquals(1, first.entries.size)
            // Returning to lobby is a new technical generation, not a new history/session.
            harness.game.phase = EnginePhase.LOBBY
            harness.game.generation = MatchGeneration(3)
            harness.observe()
            val lobby = page(late.events.matchHistory(0, 64, first.session))
            assertEquals(2, lobby.entries.size)
            assertEquals(RoomPhase.IN_MATCH, lobby.entries.first().scope.phase)
            late.close()
            assertRejected(MatchHistoryFailure.OWNER_CLOSED, late.events.matchHistory())
            val replacement = harness.services("late")
            val newEvents = mutableListOf<RoomEvent>()
            replacement.events.subscribe { newEvents += it }
            assertEquals(2, page(replacement.events.matchHistory()).entries.size)
            assertTrue(newEvents.isEmpty())
            assertThrows(IllegalStateException::class.java) { late.events.subscribe { } }
        }
    }

    @Test
    fun `history queries never sample backend and reject invalid leases and wrong threads`() {
        Harness().use { harness ->
            harness.observe(listOf(harness.finished()))
            var active = true
            var activeChecks = 0
            val services = harness.notifications.pluginServices("probe", MessageGrants()) { activeChecks++; active }
            val reads = harness.game.readCounts()
            harness.game.failReport = true
            harness.game.failMessage = true
            harness.game.failSnapshot = true
            repeat(3) { assertEquals(1, page(services.events.matchHistory()).entries.size) }
            assertEquals(reads, harness.game.readCounts(), "Queries may not invoke session.report/snapshot/messageSnapshot")
            val checked = activeChecks
            val result = AtomicReference<MatchHistoryResult>()
            val thread = Thread { result.set(services.events.matchHistory()) }
            thread.start(); thread.join()
            assertRejected(MatchHistoryFailure.WRONG_THREAD, result.get())
            assertEquals(checked, activeChecks, "Wrong-thread lookup must not invoke lease callbacks")
            active = false
            assertRejected(MatchHistoryFailure.OWNER_CLOSED, services.events.matchHistory())
            assertEquals(reads, harness.game.readCounts())
            val throwsActive = harness.notifications.pluginServices("throwing", MessageGrants()) { error("revoked") }
            assertRejected(MatchHistoryFailure.OWNER_CLOSED, throwsActive.events.matchHistory())
            harness.notifications.close()
            assertRejected(MatchHistoryFailure.OWNER_CLOSED, services.events.matchHistory())
        }
    }

    @Test
    fun `message outage retains only proven instance scopes while unknown instance stays unavailable`() {
        Harness().use { harness ->
            val services = harness.services()
            // Constructor already confirmed this instance; the very first observe loses its message sample.
            harness.game.failMessage = true
            harness.observe(listOf(harness.finished()))
            val entry = page(services.events.matchHistory()).entries.single()
            assertEquals("fake-instance", entry.scope.instanceId)
            assertEquals("session-a", entry.scope.sessionId)
            assertNull(harness.notifications.observedMessageScope(), "History scope must not grant message targets")
            assertEquals(MatchHistoryQuality.CORRELATED, entry.quality)
        }
        Harness(initialMessageMissing = true).use { harness ->
            val services = harness.services()
            harness.observe(listOf(harness.finished()))
            assertRejected(MatchHistoryFailure.UNAVAILABLE, services.events.matchHistory())
            harness.game.messageMissing = false
            harness.observe(listOf(harness.finished()))
            assertEquals(1, page(services.events.matchHistory()).entries.size)
        }
    }

    @Test
    fun `new session invalidates old cursor even when report and sample temporarily disagree`() {
        Harness().use { harness ->
            val services = harness.services()
            harness.observe(listOf(harness.finished()))
            val old = page(services.events.matchHistory())
            val oldSample = harness.game.snapshot()
            harness.game.sessionId = "session-b"
            harness.game.generation = MatchGeneration(1)
            harness.notifications.observe(oldSample, emptyList(), null)
            assertRejected(MatchHistoryFailure.SESSION_CHANGED,
                services.events.matchHistory(old.nextAfterSequence, 32, old.session))
            assertRejected(MatchHistoryFailure.UNAVAILABLE, services.events.matchHistory())
            harness.observe()
            val fresh = page(services.events.matchHistory())
            assertEquals("session-b", fresh.session.sessionId)
            assertNotEquals(old.session.historyId, fresh.session.historyId)
            assertTrue(fresh.entries.isEmpty())
            harness.observe(listOf(harness.finished()))
            val recorded = page(services.events.matchHistory())
            assertEquals(1L, recorded.entries.single().sequence)
            assertEquals("session-b", recorded.entries.single().scope.sessionId)
            assertRejected(MatchHistoryFailure.SESSION_CHANGED, services.events.matchHistory(0, 32, old.session))
            harness.game.phase = EnginePhase.DESTROYED
            harness.observe()
            assertRejected(MatchHistoryFailure.UNAVAILABLE, services.events.matchHistory())
            harness.game.phase = EnginePhase.LOBBY
            harness.observe()
            assertRejected(MatchHistoryFailure.SESSION_CHANGED, services.events.matchHistory(0, 32, recorded.session))
            assertTrue(page(services.events.matchHistory()).entries.isEmpty())
        }
    }

    @Test
    fun `origin absent roster incomplete and stale Finished stay conservative through notifications`() {
        Harness().use { harness ->
            val services = harness.services()
            harness.game.originAvailable = false
            harness.game.completeRoster = false
            val stale = harness.finished().let { it.copy(result = it.result.copy(context =
                MatchEventContext(SessionId("session-a"), MatchGeneration(0), 10))) }
            harness.observe(listOf(stale))
            assertTrue(page(services.events.matchHistory()).entries.isEmpty())
            harness.observe(listOf(harness.finished(tick = -1)))
            val partial = page(services.events.matchHistory()).entries.single()
            assertNull(partial.match)
            assertNull(partial.sampledTick)
            assertTrue(partial.rosterState in setOf(RosterState.COLLECTING, RosterState.INCOMPLETE))
            assertEquals(MatchHistoryQuality.PARTIAL, partial.quality)
            assertTrue(MatchHistoryProblem.START_FACTS_UNAVAILABLE in partial.problems)
            assertTrue(MatchHistoryProblem.ROSTER_NOT_READY in partial.problems)
            assertTrue(MatchHistoryProblem.RESULT_TICK_UNAVAILABLE in partial.problems)
            // Later quality/roster improvement is not a second observed result or a history rewrite.
            harness.game.originAvailable = true
            harness.game.completeRoster = true
            harness.observe(listOf(harness.finished()))
            assertSame(partial, page(services.events.matchHistory()).entries.single())
            harness.game.generation = MatchGeneration(2)
            harness.observe(listOf(stale))
            assertEquals(1, page(services.events.matchHistory()).entries.size)
        }
    }

    private class Harness(initialMessageMissing: Boolean = false) : AutoCloseable {
        val game = HistoryGame(FakeGame()).apply { messageMissing = initialMessageMissing }
        val session = GameSession(game.ports())
        val messages = SessionMessages(SessionMessageTransport(session))
        val notifications = SessionNotifications(session, messages)
        fun services(owner: String = "probe") = notifications.pluginServices(owner, MessageGrants()) { true }
        fun observe(events: List<MatchEvent> = emptyList()) = notifications.observe(game.snapshot(), events, null)
        fun finished(tick: Long = 10) = MatchEvent.Finished(MatchResult(
            MatchEventContext(SessionId(game.sessionId), game.generation, tick),
            MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT,
            listOf(MatchParticipant(MatchParticipantId("winner"), "Winner", 0, LobbyTeam.Fixed(0))),
            listOf(MatchParticipant(MatchParticipantId("loser"), "Loser", 1, LobbyTeam.Fixed(1))),
        ))
        override fun close() { notifications.close(); messages.close() }
    }

    /** No production engine/session edits: controls published provenance and observes backend calls locally. */
    private class HistoryGame(private val inner: FakeGame) : HostLifecycle by inner, MatchObservation by inner,
        LockstepSubmitter by inner, UnitGameplay by inner, RoomControl by inner {
        var phase = EnginePhase.IN_MATCH
        var generation = MatchGeneration(1)
        var sessionId = "session-a"
        var logicalId = "real-1"
        var startNanos = 100L
        var originAvailable = true
        var completeRoster = true
        var messageMissing = false
        var failReport = false
        var failMessage = false
        var failSnapshot = false
        private var reports = 0
        private var snapshots = 0
        private var messageSamples = 0
        fun readCounts() = listOf(reports, snapshots, messageSamples)
        private fun origin() = if (originAvailable) MatchTimeOrigin(logicalId, Instant.EPOCH, startNanos) else null
        override fun report(): EngineReport {
            reports++
            check(!failReport)
            return EngineReport(phase, SessionId(sessionId), generation, 100, matchTimeOrigin = origin())
        }
        override fun snapshot(): MatchSnapshot {
            snapshots++
            check(!failSnapshot)
            val players = listOf(player("winner", 0), player("loser", 1))
            return MatchSnapshot(SessionId(sessionId), generation, 100, players, controller = PlayerId("winner"),
                startParticipants = players.takeIf { completeRoster },
                startFacts = origin()?.let { MatchStartFacts(it, generation, 1) })
        }
        override fun messageSnapshot(): MessageRoomSnapshot? {
            messageSamples++
            check(!failMessage)
            if (messageMissing || phase !in setOf(EnginePhase.IN_MATCH, EnginePhase.LOBBY)) return null
            return MessageRoomSnapshot(SessionId(sessionId), "fake-instance", generation, phase,
                listOf("winner", "loser").map { MessageConnectionRef(SessionId(sessionId), "fake-instance", PlayerId(it)) })
        }
        private fun player(id: String, slot: Int) = PlayerView(PlayerId(id), generation, slot, true, true,
            slot.toLong(), name = id, team = LobbyTeam.Fixed(slot), ai = false, spectator = false,
            participantId = MatchParticipantId(id))
        fun ports() = GamePorts(this, this, this, this, this)
    }

    private fun scope(generation: Long, phase: RoomPhase = RoomPhase.IN_MATCH) = MessageScope("session", "instance", generation, phase)
    private fun snapshot(
        generation: Long,
        logicalId: String = "match-$generation",
        startNanos: Long = generation * 100,
        startTick: Long? = 1,
        origin: Boolean = true,
        players: List<PlayerView> = listOf(startPlayer(generation, "winner", 0), startPlayer(generation, "loser", 1)),
    ) = MatchSnapshot(SessionId("session"), MatchGeneration(generation), 100, players,
        startParticipants = players,
        startFacts = if (origin) MatchStartFacts(MatchTimeOrigin(logicalId, Instant.ofEpochSecond(generation), startNanos),
            MatchGeneration(generation), startTick) else null)

    private fun startPlayer(generation: Long, id: String, slot: Int, spectator: Boolean = false) =
        PlayerView(PlayerId(id), MatchGeneration(generation), slot, true, true, slot.toLong(), name = id,
            team = if (spectator) null else LobbyTeam.Fixed(slot), ai = false, spectator = spectator,
            participantId = MatchParticipantId(id))

    private fun view(snapshot: MatchSnapshot, state: RosterState = RosterState.READY, mismatch: Boolean = false): RoomViewSnapshot {
        val match = MatchRef(MatchId(if (mismatch) "different" else snapshot.startFacts?.origin?.matchId ?: "legacy-random"),
            snapshot.sessionId.value, snapshot.generation.value)
        val entries = snapshot.startParticipants.orEmpty().map {
            MatchRosterEntry(requireNotNull(it.participantId).value, it.name, it.slot,
                (it.team as? LobbyTeam.Fixed)?.index, it.remoteHuman, it.ai, it.spectator, null)
        }
        return RoomViewSnapshot(scope(snapshot.generation.value), 1, snapshot.tick, emptyList(), match,
            MatchRoster(match, state, 1, entries, if (state == RosterState.READY) emptyList()
                else listOf(RosterProblem.START_ROSTER_UNCONFIRMED)))
    }

    private fun event(
        scope: MessageScope,
        winners: List<ResultParticipant> = listOf(ResultParticipant("winner", "Winner", 0, 0)),
        losers: List<ResultParticipant> = listOf(ResultParticipant("loser", "Loser", 1, 1)),
    ) = RoomEvent.MatchFinished(scope, scope.generation, RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT, winners, losers)

    private fun recordedEntry(event: RoomEvent.MatchFinished, sample: MatchSnapshot = snapshot(1)): MatchHistoryEntry =
        SessionMatchHistory().use { history ->
            history.observeScope(event.scope)
            assertTrue(history.record(event, 10, sample, view(sample)))
            page(history.query(0, 32, null)).entries.single()
        }

    private fun assertParticipantMismatch(event: RoomEvent.MatchFinished, sample: MatchSnapshot = snapshot(1)) {
        val entry = recordedEntry(event, sample)
        assertEquals(RosterState.READY, entry.rosterState)
        assertEquals(view(sample).currentMatch, entry.match)
        assertEquals(MatchHistoryQuality.PARTIAL, entry.quality)
        assertEquals(listOf(MatchHistoryProblem.RESULT_PARTICIPANTS_MISMATCH), entry.problems)
        assertEquals(event.winners, entry.winners)
        assertEquals(event.losers, entry.losers)
        assertEquals(event.number, entry.number)
        assertEquals(event.source, entry.source)
    }

    private fun record(
        history: SessionMatchHistory,
        generation: Long,
        logicalId: String = "match-$generation",
        startNanos: Long = generation * 100,
        origin: Boolean = true,
        resultTick: Long = 10,
        startTick: Long? = 1,
        rosterState: RosterState = RosterState.READY,
        mismatch: Boolean = false,
    ): Boolean {
        val sample = snapshot(generation, logicalId, startNanos, startTick, origin)
        return history.record(event(scope(generation)), resultTick, sample, view(sample, rosterState, mismatch))
    }

    private fun page(result: MatchHistoryResult): MatchHistoryPage {
        assertTrue(result is MatchHistoryResult.Available, result.toString())
        return (result as MatchHistoryResult.Available).page
    }
    private fun assertRejected(reason: MatchHistoryFailure, result: MatchHistoryResult) =
        assertEquals(MatchHistoryResult.Rejected(reason), result)
}
