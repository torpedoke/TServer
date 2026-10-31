package tserver.runtime.application

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.*
import java.time.Duration

class RoomAutoReturnTest {
    private class Fixture(policy: RoomAutoReturnPolicy = RoomAutoReturnPolicy(emptyGrace = Duration.ofSeconds(30))) {
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH; deferReturn = true }
        val session = GameSession(game.ports(), outcomePolicy = MatchOutcomePolicy.STANDARD_ELIMINATION)
        var now = 0L
        val lifecycleModes = RoomLifecycleModeRegistry()
        val auto = RoomAutoReturn(policy, lifecycleModes) { now }
        fun player(slot: Int = 0, connected: Boolean = true, human: Boolean = true, spectator: Boolean = false) = PlayerView(
            PlayerId("player-$slot"), game.generation, slot, connected, human, slot.toLong(),
            ai = !human, spectator = spectator, team = LobbyTeam.Fixed(slot),
            participantId = MatchParticipantId("participant-$slot"),
            matchState = PlayerMatchState(false, false, false, sampledTick = 4),
        )
        fun observe(deferred: Boolean = false, snapshot: MatchSnapshot = game.snapshot().copy(matchRules = MatchRules(false))) {
            session.pollMatchEvents(snapshot)
            auto.observe(session, snapshot, deferred)
        }
        fun infer(draw: Boolean = false) {
            game.players = listOf(player(0), player(1))
            observe()
            game.players = game.players.mapIndexed { index, player ->
                player.copy(matchState = player.matchState!!.copy(wipedOut = index == 0 || draw, sampledTick = 5))
            }
        }
    }

    @Test
    fun `official result starts countdown once and waits for lifecycle confirmation`() {
        val f = Fixture()
        f.game.players = listOf(f.player().let { it.copy(matchState = it.matchState!!.copy(victory = true)) })
        repeat(4) { f.observe() }
        assertEquals(1, f.game.returnCalls)
        assertEquals(10, f.game.lastReturnDelay)
        assertEquals(SessionEndReason.OFFICIAL_RESULT, f.session.lifecycleStatus()?.request?.reason)
        assertEquals(SessionEndState.PENDING, f.session.lifecycleStatus()?.state)
        assertEquals(EnginePhase.IN_MATCH, f.game.phase)
        f.game.completeDeferredReturn()
        assertEquals(SessionEndState.COMPLETED, f.session.pollLifecycle()?.state)
    }

    @Test
    fun `inferred winner and draw require explicit standard policy`() {
        for (draw in listOf(false, true)) {
            val official = Fixture()
            official.infer(draw)
            official.observe()
            assertNotNull(official.session.matchResult())
            assertEquals(0, official.game.returnCalls)

            val standard = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION))
            standard.infer(draw)
            standard.observe()
            assertEquals(1, standard.game.returnCalls)
            assertEquals(SessionEndReason.INFERRED_RESULT, standard.session.lifecycleStatus()?.request?.reason)
            assertEquals(draw, standard.session.matchResult()?.draw)
            assertTrue(standard.game.players.none { it.matchState?.victory == true })
        }
    }

    @Test
    fun `restart mode requests a close and one room rebuild`() {
        val f = Fixture(RoomAutoReturnPolicy(
            ResultReturnPolicy.STANDARD_ELIMINATION,
            delaySeconds = 10,
            endMode = RoomLifecycleModeRegistry.RESTART_ROOM,
        ))
        f.game.deferDestroy = true
        f.infer()
        f.observe()

        assertEquals(SessionEndTarget.CLOSE, f.session.lifecycleStatus()?.request?.target)
        assertEquals(SessionEndReason.INFERRED_RESULT, f.session.lifecycleStatus()?.request?.reason)
        assertEquals(SessionEndState.PENDING, f.session.lifecycleStatus()?.state)
        assertNull(f.game.lastReturnDelay)
        assertEquals(PendingRoomTransition.RESTART, f.auto.consumeRoomTransition())
        assertNull(f.auto.consumeRoomTransition())
        assertEquals(EnginePhase.IN_MATCH, f.game.phase)
    }

    @Test
    fun `plugin lifecycle mode can select a built in close action from match facts`() {
        val f = Fixture(RoomAutoReturnPolicy(
            ResultReturnPolicy.STANDARD_ELIMINATION,
            delaySeconds = 7,
            endMode = "example:close-after-result",
        ))
        var observedTrigger: tserver.api.RoomLifecycleTrigger? = null
        var observedPlayers = 0
        f.lifecycleModes.register("example", { true }, tserver.api.RoomLifecycleModeDefinition(
            name = "close-after-result",
            description = "测试自定义模式",
            handler = tserver.api.RoomLifecycleModeHandler { context ->
                observedTrigger = context.trigger
                observedPlayers = context.players.size
                tserver.api.RoomLifecycleAction.CLOSE_ROOM
            },
        ))
        f.game.deferDestroy = true
        f.infer()
        f.observe()

        assertEquals(tserver.api.RoomLifecycleTrigger.MATCH_RESULT, observedTrigger)
        assertEquals(2, observedPlayers)
        assertEquals(PendingRoomTransition.CLOSE, f.auto.consumeRoomTransition())
        assertEquals(SessionEndTarget.CLOSE, f.session.lifecycleStatus()?.request?.target)
        assertEquals(SessionEndReason.INFERRED_RESULT, f.session.lifecycleStatus()?.request?.reason)
    }

    @Test
    fun `official only return accepts a later native victory without rewriting the recorded inferred result`() {
        val f = Fixture()
        f.infer()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        val recorded = f.session.matchResult()
        f.game.players = f.game.players.mapIndexed { index, player ->
            player.copy(matchState = player.matchState!!.copy(victory = index == 1, sampledTick = 6))
        }
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(SessionEndReason.OFFICIAL_RESULT, f.session.lifecycleStatus()?.request?.reason)
        assertEquals(recorded, f.session.matchResult())
        f.game.generation = MatchGeneration(2)
        assertFalse(f.session.hasOfficialVictoryAnnouncement())
    }

    @Test
    fun `default empty grace lasts two minutes and reconnect resets it`() {
        val f = Fixture(RoomAutoReturnPolicy())
        f.observe()
        f.now = Duration.ofSeconds(119).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.game.players = listOf(f.player())
        f.observe()
        f.game.players = emptyList()
        f.observe()
        f.now = Duration.ofSeconds(238).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.now = Duration.ofSeconds(239).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(SessionEndReason.EMPTY_ROOM, f.session.lifecycleStatus()?.request?.reason)
    }

    @Test
    fun `empty room tolerates reconnect and counts spectators but not AI or disconnected humans`() {
        val f = Fixture()
        f.game.players = listOf(f.player(human = false), f.player(1, connected = false))
        f.observe()
        f.now = Duration.ofSeconds(29).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.game.players += f.player(2, spectator = true)
        f.now = Duration.ofSeconds(31).toNanos()
        f.observe()
        f.game.players = emptyList()
        f.observe()
        f.now = Duration.ofSeconds(60).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.now = Duration.ofSeconds(61).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(0, f.game.lastReturnDelay)
        assertEquals(SessionEndReason.EMPTY_ROOM, f.session.lifecycleStatus()?.request?.reason)
        assertNull(f.session.matchResult(), "空房不能伪造胜负或发奖")
    }

    @Test
    fun `all humans leaving after a surrender returns as empty room without a winner`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION, emptyGrace = Duration.ofSeconds(30)))
        f.game.players = listOf(f.player(0), f.player(1))
        f.observe()
        f.game.players = listOf(
            f.player(0).let {
                it.copy(matchState = it.matchState!!.copy(surrendered = true, sampledTick = 5))
            },
            f.player(1).let {
                it.copy(matchState = it.matchState!!.copy(sampledTick = 5))
            },
        )
        f.observe()
        f.game.players = listOf(
            f.player(0, connected = false).let {
                it.copy(matchState = it.matchState!!.copy(
                    surrendered = true,
                    wipedOut = true,
                    sampledTick = 6,
                ))
            },
            f.player(1, connected = false).let {
                it.copy(matchState = it.matchState!!.copy(sampledTick = 6))
            },
        )
        f.observe()
        assertNull(f.session.matchResult(), "全员离线后的采样不能伪造胜者")
        assertEquals(0, f.game.returnCalls)

        f.now = Duration.ofSeconds(30).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(0, f.game.lastReturnDelay)
        assertEquals(SessionEndReason.EMPTY_ROOM, f.session.lifecycleStatus()?.request?.reason)
        assertNull(f.session.matchResult())
    }

    @Test
    fun `plugin deferral preserves result and empty timeout until settlement is ready`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.STANDARD_ELIMINATION))
        f.infer()
        f.observe(deferred = true)
        f.game.players = emptyList()
        f.observe(deferred = true)
        f.now = Duration.ofMinutes(1).toNanos()
        f.observe(deferred = true)
        assertEquals(0, f.game.returnCalls)
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(SessionEndReason.INFERRED_RESULT, f.session.lifecycleStatus()?.request?.reason)
    }

    @Test
    fun `manual or plugin request keeps its delay and failures are never automatically retried`() {
        val f = Fixture()
        f.game.players = listOf(f.player())
        f.session.returnToLobby(27)
        f.now = Duration.ofMinutes(1).toNanos()
        repeat(4) { f.observe() }
        assertEquals(1, f.game.returnCalls)
        assertEquals(27, f.game.lastReturnDelay)

        val rejected = Fixture()
        rejected.game.rejectReturn = true
        rejected.observe()
        rejected.now = Duration.ofSeconds(30).toNanos()
        repeat(4) { rejected.observe() }
        assertEquals(1, rejected.game.returnCalls)
        assertEquals(SessionEndState.FAILED, rejected.session.lifecycleStatus()?.state)
        assertEquals(EnginePhase.IN_MATCH, rejected.game.phase)
    }

    @Test
    fun `stale observations cannot end a new match and new generation resets empty grace`() {
        val f = Fixture()
        f.observe()
        val old = f.game.snapshot()
        f.game.generation = MatchGeneration(2)
        f.now = Duration.ofSeconds(60).toNanos()
        f.observe(snapshot = old)
        f.observe()
        f.now = Duration.ofSeconds(89).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)
        f.now = Duration.ofSeconds(90).toNanos()
        f.observe()
        assertEquals(1, f.game.returnCalls)
        assertEquals(MatchGeneration(2), f.session.lifecycleStatus()?.request?.generation)
    }

    @Test
    fun `empty timeout rechecks roster before requesting return`() {
        val f = Fixture()
        f.observe()
        val staleEmpty = f.game.snapshot()
        f.game.players = listOf(f.player())
        f.now = Duration.ofSeconds(30).toNanos()
        f.observe(snapshot = staleEmpty)
        assertEquals(0, f.game.returnCalls)
    }

    @Test
    fun `disabled strategies never return and lobby cannot accumulate empty time`() {
        val f = Fixture(RoomAutoReturnPolicy(ResultReturnPolicy.DISABLED, emptyGrace = Duration.ZERO))
        f.game.players = listOf(f.player().let { it.copy(matchState = it.matchState!!.copy(victory = true)) })
        f.observe()
        f.game.players = emptyList()
        f.now = Duration.ofDays(1).toNanos()
        f.observe()
        assertEquals(0, f.game.returnCalls)

        val lobby = Fixture()
        lobby.game.phase = EnginePhase.LOBBY
        lobby.observe()
        lobby.now = Duration.ofMinutes(1).toNanos()
        lobby.game.phase = EnginePhase.IN_MATCH
        lobby.observe()
        assertEquals(0, lobby.game.returnCalls)
    }
}
