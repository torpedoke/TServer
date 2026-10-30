package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*

class SessionMatchOutcomesTest {
    private val session = SessionId("test")
    private val generation = MatchGeneration(1)
    private fun report(gen: MatchGeneration = generation, phase: EnginePhase = EnginePhase.IN_MATCH) =
        EngineReport(phase, session, gen, 100)

    private fun player(slot: Int, team: Int = slot, tick: Long = 0, surrendered: Boolean = false,
        tech: Boolean = false, wiped: Boolean = false, victory: Boolean = false,
        connected: Boolean = true, spectator: Boolean = false, connection: String = "connection-$slot",
        gen: MatchGeneration = generation) = PlayerView(
        PlayerId(connection), gen, slot, connected, true, slot.toLong(), name = "player-$slot",
        team = LobbyTeam.Fixed(team), ai = false, spectator = spectator,
        matchState = PlayerMatchState(victory, tech, wiped, surrendered, sampledTick = tick),
        participantId = MatchParticipantId("participant-$slot"),
    )

    private fun snapshot(vararg players: PlayerView, shared: Boolean = false,
        gen: MatchGeneration = generation) = MatchSnapshot(session, gen, 100,
        players.filter { it.connected }, participants = players.toList(), matchRules = MatchRules(shared))

    @Test
    fun `surrender is recorded before wipe and final inferred result only once across reconnect`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        assertTrue(tracker.observe(report(), snapshot(player(0), player(1))).isEmpty())
        val surrender = tracker.observe(report(), snapshot(player(0, tick = 10, surrendered = true), player(1, tick = 10)))
        assertEquals(listOf(PlayerMatchEventKind.SURRENDERED), surrender.filterIsInstance<MatchEvent.PlayerState>().map { it.kind })
        assertNull(tracker.result())
        val finished = tracker.observe(report(), snapshot(player(0, tick = 20, surrendered = true, wiped = true, connected = false), player(1, tick = 20)))
        val result = finished.filterIsInstance<MatchEvent.Finished>().single().result
        assertEquals(MatchResultSource.INFERRED_STANDARD_ELIMINATION, result.source)
        assertEquals(listOf(MatchParticipantId("participant-1")), result.winners.map { it.id })
        assertEquals(listOf(MatchParticipantId("participant-0")), result.losers.map { it.id })
        assertTrue(tracker.observe(report(), snapshot(player(0, tick = 30, surrendered = true, wiped = true,
            connection = "new-connection"), player(1, tick = 30))).isEmpty())
        // 同代恢复旧标记后重新置位也不能重复发布已记录事实。
        tracker.observe(report(), snapshot(player(0, tick = 40), player(1, tick = 40)))
        assertTrue(tracker.observe(report(), snapshot(player(0, tick = 50, surrendered = true, wiped = true), player(1, tick = 50))).isEmpty())
        assertEquals(result, tracker.result())
    }

    @Test
    fun `standard inference does not turn an all offline roster into a winner`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        tracker.observe(report(), snapshot(player(0), player(1)))
        tracker.observe(report(), snapshot(player(0, tick = 10, surrendered = true), player(1, tick = 10)))
        val offline = tracker.observe(report(), snapshot(
            player(0, tick = 20, surrendered = true, wiped = true, connected = false),
            player(1, tick = 20, connected = false),
        ))
        assertTrue(offline.none { it is MatchEvent.Finished })
        assertNull(tracker.result())
    }

    @Test
    fun `shared control tech defeat alone is not elimination`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        tracker.observe(report(), snapshot(player(0), player(1), shared = true))
        tracker.observe(report(), snapshot(player(0, tick = 10, tech = true), player(1, tick = 10), shared = true))
        assertNull(tracker.result())
        tracker.observe(report(), snapshot(player(0, tick = 20, tech = true, wiped = true), player(1, tick = 20), shared = true))
        assertNotNull(tracker.result())
    }

    @Test
    fun `observe only policy does not infer but accepts official victory announcement`() {
        val tracker = SessionMatchOutcomes()
        tracker.observe(report(), snapshot(player(0), player(1)))
        tracker.observe(report(), snapshot(player(0, tick = 10, wiped = true), player(1, tick = 10)))
        assertNull(tracker.result())
        val events = tracker.observe(report(), snapshot(player(0, tick = 20, wiped = true), player(1, tick = 20, victory = true)))
        assertEquals(MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT, events.filterIsInstance<MatchEvent.Finished>().single().result.source)
    }

    @Test
    fun `single team empty room and already ended first sample do not infer victory`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        tracker.observe(report(), snapshot(player(0)))
        tracker.observe(report(), snapshot())
        tracker.observe(report(), snapshot(player(0, tick = 10, team = 0), player(1, tick = 10, team = 0)))
        assertNull(tracker.result())
        val late = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        late.observe(report(), snapshot(player(0, tick = 50, wiped = true), player(1, tick = 50)))
        assertNull(late.result())
    }

    @Test
    fun `missing mixed stale and duplicate samples cannot end a match`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        tracker.observe(report(), snapshot(player(0, tick = 10), player(1, tick = 10)))
        tracker.observe(report(), snapshot(player(0, tick = 20, wiped = true), player(1, tick = 10)))
        tracker.observe(report(), snapshot(player(0, tick = 5, wiped = true), player(1, tick = 5)))
        tracker.observe(report(), snapshot(player(0, tick = 30, wiped = true).copy(matchState = null), player(1, tick = 30)))
        tracker.observe(report(), snapshot(player(0, tick = 40, wiped = true), player(0, tick = 40, wiped = true)))
        tracker.observe(report(), snapshot(player(0, tick = 50, wiped = true), player(1, tick = 50)).copy(matchRules = null))
        assertNull(tracker.result())
    }

    @Test
    fun `spectator is excluded and allied survivors are grouped as one team`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        tracker.observe(report(), snapshot(player(0), player(1), player(2, team = 1), player(3, spectator = true)))
        tracker.observe(report(), snapshot(player(0, tick = 10, wiped = true), player(1, tick = 10),
            player(2, team = 1, tick = 10), player(3, tick = 10, spectator = true)))
        assertEquals(setOf(MatchParticipantId("participant-1"), MatchParticipantId("participant-2")),
            tracker.result()!!.winners.map { it.id }.toSet())
        assertEquals(1, tracker.result()!!.losers.size)
    }

    @Test
    fun `simultaneous wipe records draw and scope change resets exactly once`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        tracker.observe(report(), snapshot(player(0), player(1)))
        tracker.observe(report(), snapshot(player(0, tick = 10, wiped = true), player(1, tick = 10, wiped = true)))
        assertTrue(tracker.result()!!.draw)
        val recorded = tracker.result()
        // 不匹配的旧快照不能清理当前结果。
        tracker.observe(report(MatchGeneration(2)), snapshot(player(0)))
        assertEquals(recorded, tracker.result())
        tracker.observe(report(MatchGeneration(2), EnginePhase.LOBBY), snapshot(gen = MatchGeneration(2)))
        assertNull(tracker.result())
        assertTrue(tracker.observe(report(phase = EnginePhase.LOBBY), snapshot(player(0, surrendered = true))).isEmpty())
    }

    @Test
    fun `participant roster or team changes invalidate standard inference for this generation`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        tracker.observe(report(), snapshot(player(0), player(1)))
        tracker.observe(report(), snapshot(player(0, tick = 10), player(1, tick = 10, team = 0)))
        tracker.observe(report(), snapshot(player(0, tick = 20, wiped = true), player(1, tick = 20)))
        assertNull(tracker.result())
    }

    @Test
    fun `rule changes invalidate inference and recording never invokes lifecycle actions`() {
        val tracker = SessionMatchOutcomes(MatchOutcomePolicy.STANDARD_ELIMINATION)
        tracker.observe(report(), snapshot(player(0), player(1)))
        tracker.observe(report(), snapshot(player(0, tick = 10, wiped = true), player(1, tick = 10), shared = true))
        assertNull(tracker.result())

        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        val gameSession = GameSession(game.ports(), outcomePolicy = MatchOutcomePolicy.STANDARD_ELIMINATION)
        fun sample(tick: Long, wiped: Boolean = false) = snapshot(player(0, tick = tick, wiped = wiped), player(1, tick = tick))
            .copy(sessionId = game.report().sessionId)
        gameSession.pollMatchEvents(sample(0))
        assertEquals(1, gameSession.pollMatchEvents(sample(10, wiped = true)).filterIsInstance<MatchEvent.Finished>().size)
        assertNotNull(gameSession.matchResult())
        assertEquals(EnginePhase.IN_MATCH, game.phase)
        assertNull(gameSession.lifecycleStatus())
        game.generation = MatchGeneration(2)
        assertNull(gameSession.matchResult())
    }
}
