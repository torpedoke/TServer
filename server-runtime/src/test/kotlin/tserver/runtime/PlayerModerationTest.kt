package tserver.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.game.OperationResult.Rejected
import tserver.game.PlayerId
import tserver.game.PlayerKickRequest
import tserver.game.PlayerView
import tserver.game.RejectReason
import tserver.game.RoomActor
import tserver.game.RoomControl
import tserver.game.SessionId
import tserver.runtime.command.CommandInvocation
import tserver.runtime.command.CommandMessage
import tserver.runtime.command.CommandReply
import tserver.runtime.command.CommandScope
import tserver.runtime.command.CommandSource
import tserver.runtime.command.CommandStatus
import tserver.runtime.command.SessionCommands

class PlayerModerationTest {
    @Test
    fun `controller and console can kick in lobby and match without fabricating departure`() {
        for (phase in listOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)) {
            val fixture = Fixture()
            fixture.game.phase = phase
            val before = fixture.session.snapshot()
            val controllerRequest = fixture.request()
            val consoleRequest = fixture.request(RoomActor.Server, fixture.controller)

            assertEquals(Accepted, fixture.session.kickPlayer(controllerRequest))
            assertEquals(Accepted, fixture.session.kickPlayer(consoleRequest))
            assertEquals(listOf(controllerRequest, consoleRequest), fixture.room.calls)
            assertEquals(before, fixture.session.snapshot())
            assertEquals(phase, fixture.session.phase())
            assertEquals(null, fixture.session.lifecycleStatus())
            assertTrue(fixture.game.chats.isEmpty())
            assertTrue(fixture.game.privateChats.isEmpty())
        }
    }

    @Test
    fun `ordinary player and controller self kick are rejected`() {
        val fixture = Fixture()
        assertEquals(Rejected(RejectReason.NOT_AUTHORIZED),
            fixture.session.kickPlayer(fixture.request(RoomActor.Player(fixture.target), fixture.controller)))
        assertEquals(Rejected(RejectReason.NOT_AUTHORIZED),
            fixture.session.kickPlayer(fixture.request(target = fixture.controller)))
        assertTrue(fixture.room.calls.isEmpty())
    }

    @Test
    fun `offline nonhuman AI and stale controller records cannot authorize a kick`() {
        for (invalidActor in invalidPlayers()) {
            val fixture = Fixture()
            fixture.game.players = listOf(invalidActor.copy(id = fixture.controller), fixture.game.players[1])

            assertEquals(Rejected(RejectReason.NOT_AUTHORIZED),
                fixture.session.kickPlayer(fixture.request()), invalidActor.toString())
            assertTrue(fixture.room.calls.isEmpty())
        }
    }

    @Test
    fun `console cannot bypass offline nonhuman AI stale or missing target checks`() {
        for (invalidTarget in invalidPlayers()) {
            val fixture = Fixture()
            fixture.game.players = listOf(fixture.game.players[0], invalidTarget.copy(id = fixture.target))

            assertEquals(Rejected(RejectReason.INVALID_ARGUMENT),
                fixture.session.kickPlayer(fixture.request(RoomActor.Server)), invalidTarget.toString())
            assertTrue(fixture.room.calls.isEmpty())
        }
        val fixture = Fixture()
        fixture.game.players = fixture.game.players.take(1)
        assertEquals(Rejected(RejectReason.INVALID_ARGUMENT),
            fixture.session.kickPlayer(fixture.request(RoomActor.Server)))
        assertTrue(fixture.room.calls.isEmpty())
    }

    @Test
    fun `old request session and generation are rejected for both actor kinds`() {
        val fixture = Fixture()
        for (actor in listOf(RoomActor.Server, RoomActor.Player(fixture.controller))) {
            val request = fixture.request(actor)
            for (stale in listOf(request.copy(sessionId = SessionId("old-room")),
                request.copy(generation = MatchGeneration(0)))) {
                assertEquals(Rejected(RejectReason.STALE_GENERATION), fixture.session.kickPlayer(stale))
            }
        }
        assertTrue(fixture.room.calls.isEmpty())
    }

    @Test
    fun `stale observation context cannot authorize a current request`() {
        val fixture = Fixture()
        val snapshot = fixture.game.snapshot()
        for (stale in listOf(snapshot.copy(sessionId = SessionId("old-room")),
            snapshot.copy(generation = MatchGeneration(0)))) {
            fixture.observationOverride = stale
            assertEquals(Rejected(RejectReason.STALE_GENERATION),
                fixture.session.kickPlayer(fixture.request(RoomActor.Server)))
        }
        assertTrue(fixture.room.calls.isEmpty())
    }

    @Test
    fun `kick reasons enforce nonblank ISO control exclusion and UTF16 length`() {
        val fixture = Fixture()
        for (reason in listOf("", "   ", "\t", "原因\n", "原因\u0000", "原因\u007f", "原因\u0085",
            "原".repeat(257), "😀".repeat(129))) {
            assertEquals(Rejected(RejectReason.INVALID_ARGUMENT),
                fixture.session.kickPlayer(fixture.request().copy(reason = reason)))
        }
        assertTrue(fixture.room.calls.isEmpty())
        for (reason in listOf("原".repeat(256), "😀".repeat(128))) {
            assertEquals(Accepted, fixture.session.kickPlayer(fixture.request().copy(reason = reason)))
            assertEquals(reason, fixture.room.calls.last().reason)
        }
    }

    @Test
    fun `unavailable phases reject kicks before the room port`() {
        for (phase in listOf(EnginePhase.ABSENT, EnginePhase.READY, EnginePhase.DESTROYED)) {
            val fixture = Fixture()
            fixture.game.phase = phase
            val reason = if (phase == EnginePhase.DESTROYED) RejectReason.DESTROYED else RejectReason.INVALID_STATE
            assertEquals(Rejected(reason), fixture.session.kickPlayer(fixture.request(RoomActor.Server)))
            assertTrue(fixture.room.calls.isEmpty())
        }
    }

    @Test
    fun `pending close rejects direct and native kicks without replacing the lifecycle operation`() {
        val fixture = Fixture()
        fixture.game.deferDestroy = true
        assertEquals(Accepted, fixture.session.destroy())
        val operation = fixture.session.lifecycleStatus()
        assertEquals(SessionEndState.PENDING, operation?.state)
        val request = fixture.request(RoomActor.Server)
        assertEquals(Rejected(RejectReason.INVALID_STATE), fixture.session.kickPlayer(request))
        fixture.room.pending += request

        val processed = fixture.session.processPendingRoomRequests()

        assertEquals(listOf(PlayerKickOutcome(request, Rejected(RejectReason.INVALID_STATE))), processed.kicks)
        assertTrue(fixture.room.pending.isEmpty())
        assertTrue(fixture.room.calls.isEmpty())
        assertEquals(operation, fixture.session.lifecycleStatus())
        assertEquals(EnginePhase.LOBBY, fixture.session.phase())
        assertEquals(Accepted, fixture.game.completeDeferredDestroy())
        assertEquals(SessionEndState.COMPLETED, fixture.session.pollLifecycle()?.state)
        assertEquals(Rejected(RejectReason.DESTROYED), fixture.session.kickPlayer(request))
    }

    @Test
    fun `an idle native queue cannot claim Server provenance`() {
        val fixture = Fixture()
        val forged = fixture.request(RoomActor.Server)
        fixture.room.pending += forged
        assertEquals(listOf(PlayerKickOutcome(forged, Rejected(RejectReason.NOT_AUTHORIZED))),
            fixture.session.processPendingRoomRequests().kicks)
        assertTrue(fixture.room.calls.isEmpty())
        assertTrue(fixture.room.pending.isEmpty())
        // The explicitly bound trusted path still accepts the genuine host request.
        assertEquals(Accepted, fixture.session.kickTrustedPlayer(forged))
        assertEquals(listOf(forged), fixture.room.calls)
    }

    @Test
    fun `native queue preserves accepted and rejected results and drains only once`() {
        val fixture = Fixture()
        val accepted = fixture.request()
        val denied = fixture.request(target = fixture.controller)
        fixture.room.pending += listOf(accepted, denied)

        val processed = fixture.session.processPendingRoomRequests()

        assertEquals(listOf(PlayerKickOutcome(accepted, Accepted),
            PlayerKickOutcome(denied, Rejected(RejectReason.NOT_AUTHORIZED))), processed.kicks)
        assertEquals(listOf(accepted), fixture.room.calls)
        assertTrue(fixture.room.pending.isEmpty())
        assertTrue(fixture.session.processPendingRoomRequests().kicks.isEmpty())
        assertEquals(listOf(accepted), fixture.room.calls)
    }

    @Test
    fun `room engine rejections propagate unchanged through direct and native entry points`() {
        for (reason in listOf(RejectReason.UNSUPPORTED, RejectReason.INVALID_STATE, RejectReason.NOT_AUTHORIZED)) {
            val fixture = Fixture()
            val rejection = Rejected(reason)
            fixture.room.result = rejection
            val request = fixture.request()
            assertSame(rejection, fixture.session.kickPlayer(request))
            fixture.room.pending += request

            val outcome = fixture.session.processPendingRoomRequests().kicks.single()

            assertSame(request, outcome.request)
            assertSame(rejection, outcome.result)
            assertEquals(listOf(request, request), fixture.room.calls)
            assertTrue(fixture.room.pending.isEmpty())
        }
    }

    @Test
    fun `real session commands register players for humans and kicks for controller and console`() = withCommands { f, commands ->
        assertEquals(CommandStatus.SUCCESS, f.execute(commands, "players", CommandSource.Player(f.target)).status)
        assertEquals(CommandStatus.DENIED, f.execute(commands, "kick 1", CommandSource.Player(f.target)).status)
        assertEquals(CommandStatus.ACCEPTED, f.execute(commands, "kick 2", CommandSource.Player(f.controller)).status)
        assertEquals(CommandStatus.DENIED, f.execute(commands, "kick 1", CommandSource.Player(f.controller)).status)
        assertEquals(CommandStatus.ACCEPTED, f.execute(commands, "kick 1").status)
        assertEquals(listOf(RoomActor.Player(f.controller), RoomActor.Server), f.room.calls.map { it.actor })
        assertEquals(listOf(f.target, f.controller), f.room.calls.map { it.target })
    }

    @Test
    fun `real session command admission rejects offline nonhuman AI and stale player records`() {
        for (invalidActor in invalidPlayers()) {
            withCommands { f, commands ->
                f.game.players = listOf(invalidActor.copy(id = f.controller), f.game.players[1])
                for (command in listOf("players", "kick 2")) {
                    assertEquals(CommandStatus.DENIED,
                        f.submit(commands, command, CommandSource.Player(f.controller)).status, invalidActor.toString())
                }
                assertEquals(0, commands.dispatcher.drain())
                assertTrue(f.room.calls.isEmpty())
            }
        }
    }

    @Test
    fun `real session commands recheck controller authority after admission`() = withCommands { f, commands ->
        assertEquals(CommandStatus.ACCEPTED, f.submit(commands, "kick 2", CommandSource.Player(f.controller)).status)
        f.game.controller = f.target
        assertEquals(1, commands.dispatcher.drain())
        assertEquals(CommandStatus.DENIED, f.replies.single().status)
        assertTrue(f.room.calls.isEmpty())
    }

    @Test
    fun `real session commands recheck actor facts before execution`() {
        for (invalidActor in invalidPlayers()) {
            withCommands { f, commands ->
                assertEquals(CommandStatus.ACCEPTED, f.submit(commands, "kick 2", CommandSource.Player(f.controller)).status)
                f.game.players = listOf(invalidActor.copy(id = f.controller), f.game.players[1])
                assertEquals(1, commands.dispatcher.drain())
                assertEquals(CommandStatus.DENIED, f.replies.single().status, invalidActor.toString())
                assertTrue(f.room.calls.isEmpty())
            }
        }
    }

    @Test
    fun `console command rechecks real targets after admission`() {
        for (invalidTarget in invalidPlayers()) {
            withCommands { f, commands ->
                assertEquals(CommandStatus.ACCEPTED, f.submit(commands, "kick 2").status)
                f.game.players = listOf(f.game.players[0], invalidTarget.copy(id = f.target))
                commands.dispatcher.drain()
                assertEquals(CommandStatus.INVALID_ARGUMENT, f.replies.single().status, invalidTarget.toString())
                assertTrue(f.room.calls.isEmpty())
            }
        }
    }

    @Test
    fun `console commands do not bypass stale scopes or pending close`() {
        withCommands { f, commands ->
            assertEquals(CommandStatus.ACCEPTED, f.submit(commands, "kick 2").status)
            f.game.generation = MatchGeneration(2)
            commands.dispatcher.drain()
            assertEquals(CommandStatus.STALE, f.replies.single().status)
            assertTrue(f.room.calls.isEmpty())
        }
        withCommands { f, commands ->
            assertEquals(CommandStatus.ACCEPTED, f.submit(commands, "kick 2").status)
            f.game.deferDestroy = true
            assertEquals(Accepted, f.session.destroy())
            commands.dispatcher.drain()
            assertEquals(CommandStatus.DENIED, f.replies.single().status)
            assertEquals(SessionEndState.PENDING, f.session.lifecycleStatus()?.state)
            assertTrue(f.room.calls.isEmpty())
        }
    }

    private fun invalidPlayers(): List<PlayerView> {
        val human = PlayerView(PlayerId("invalid"), MatchGeneration(1), 0, true, true, 1)
        return listOf(
            human.copy(connected = false),
            human.copy(remoteHuman = false, ai = false),
            human.copy(remoteHuman = false, ai = true),
            human.copy(remoteHuman = true, ai = true),
            human.copy(generation = MatchGeneration(0)),
        )
    }

    private fun withCommands(block: (Fixture, SessionCommands) -> Unit) {
        val fixture = Fixture()
        SessionCommands(fixture.session).use { block(fixture, it) }
    }

    private class Fixture {
        val controller = PlayerId("controller")
        val target = PlayerId("target")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = this@Fixture.controller
            players = listOf(
                PlayerView(this@Fixture.controller, generation, 0, true, true, 1),
                PlayerView(target, generation, 1, true, true, 2),
            )
        }
        val room = RecordingRoom(game)
        var observationOverride: MatchSnapshot? = null
        val session = GameSession(game.ports().copy(room = room, observation = object : MatchObservation by game {
            override fun snapshot(): MatchSnapshot = observationOverride ?: game.snapshot()
        }))
        val replies = mutableListOf<CommandMessage>()

        fun request(actor: RoomActor = RoomActor.Player(controller), target: PlayerId = this.target): PlayerKickRequest {
            val report = session.report()
            return PlayerKickRequest(actor, report.sessionId, report.generation, target)
        }

        fun submit(commands: SessionCommands, text: String, source: CommandSource = CommandSource.Console): CommandMessage {
            val report = session.report()
            return commands.dispatcher.submit(text, CommandInvocation(source,
                CommandScope(report.sessionId, report.generation), CommandReply { replies += it }))
        }

        fun execute(commands: SessionCommands, text: String, source: CommandSource = CommandSource.Console): CommandMessage {
            replies.clear()
            submit(commands, text, source)
            commands.dispatcher.drain()
            return replies.single()
        }
    }

    private class RecordingRoom(game: FakeGame) : RoomControl by game {
        val calls = mutableListOf<PlayerKickRequest>()
        val pending = mutableListOf<PlayerKickRequest>()
        var result: OperationResult = Accepted

        override fun kickPlayer(request: PlayerKickRequest): OperationResult {
            calls += request
            return result
        }

        override fun drainKickRequests(): List<PlayerKickRequest> = pending.toList().also { pending.clear() }
    }
}
