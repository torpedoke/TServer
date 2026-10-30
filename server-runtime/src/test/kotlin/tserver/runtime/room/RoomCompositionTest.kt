package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.room.*
import tserver.runtime.application.HostState

class RoomCompositionTest {
    @Test fun `game room transitions are driven by the multi room host`() {
        listOf(tserver.runtime.application.RoomLifecycleModeRegistry.CLOSE_ROOM,
            tserver.runtime.application.RoomLifecycleModeRegistry.RESTART_ROOM).forEach { mode ->
            val server = ServerRooms(testServer)
            val spec = GameRoomSpec(RoomSpecId("game"), testCompatibility)
            val games = mutableListOf<tserver.runtime.FakeGame>()
            server.register(spec) { ref ->
                val game = tserver.runtime.FakeGame().also { games += it }
                val session = tserver.runtime.GameSession(game.ports(),
                    outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION)
                val room = tserver.runtime.application.HostedGameRoom(session, null, null,
                    autoReturnPolicy = tserver.runtime.application.RoomAutoReturnPolicy(
                        tserver.runtime.application.ResultReturnPolicy.STANDARD_ELIMINATION, 0, endMode = mode))
                GameRoom(ref, spec, room)
            }
            val first = server.open(spec.id).value()
            val game = games.single().apply {
                phase = tserver.game.EnginePhase.IN_MATCH
                deferDestroy = true
                players = listOf(tserver.game.PlayerView(
                    tserver.game.PlayerId("winner"), generation, 0, true, true, 1,
                    ai = false, spectator = false, team = tserver.game.LobbyTeam.Fixed(0),
                    participantId = tserver.game.MatchParticipantId("winner"),
                    matchState = tserver.game.PlayerMatchState(true, false, false, sampledTick = 4),
                ))
            }
            server.step()
            assertEquals(HostState.CLOSING, server.hostState(spec.id))
            assertEquals(1, games.size)
            server.poll()
            assertEquals(1, games.size)
            game.completeDeferredDestroy()
            server.poll()
            if (mode == tserver.runtime.application.RoomLifecycleModeRegistry.RESTART_ROOM) {
                assertEquals(HostState.OPEN, server.hostState(spec.id))
                assertEquals(2, games.size)
                assertNotEquals(first, server.snapshots().single().ref)
            } else {
                assertEquals(HostState.CLOSED, server.hostState(spec.id))
                assertTrue(server.snapshots().isEmpty())
            }
            assertEquals(RoomResult.Value(Unit), server.shutdown())
        }
    }

    private class Backend(val transport: TestTransport = TestTransport()) : EntryBackend {
        var opened = 0
        var closed = 0
        var closeConfirmed = true
        var closeResult: OperationResult = OperationResult.Accepted
        val events = mutableListOf<EntryEvent>()
        var deniedStarts = 0
        override val connections get() = transport
        override val supportedModes = setOf(EntryMode.REDIRECT, EntryMode.LOBBY)
        override fun open(): OperationResult { opened++; return OperationResult.Accepted }
        override fun close(): OperationResult { closed++; return closeResult }
        override fun isCloseConfirmed() = closeConfirmed
        override fun capacity() = RoomCapacity(10, 0, 0)
        override fun drainEvents(limit: Int): List<EntryEvent> = events.take(limit).also { repeat(it.size) { events.removeAt(0) } }
        override fun denyStart(connection: ConnectionRef) { deniedStarts++ }
    }
    private class Flow(override val mode: EntryMode = EntryMode.REDIRECT) : EntryFlow {
        override val requiredCapabilities = setOf(RoomCapability.REDIRECT)
        var connected = 0
        var answered = 0
        override fun connected(arrival: EntryArrival) { connected++ }
        override fun answered(answer: EntryAnswer) { answered++ }
    }
    private fun spec(mode: EntryMode = EntryMode.REDIRECT) = EntryRoomSpec(RoomSpecId("entry"), testCompatibility, mode)

    @Test fun `entry rejects incompatible assembly before opening backend`() {
        val backend = Backend()
        assertThrows(IllegalArgumentException::class.java) { EntryRoom(roomRef("entry"), spec(), backend, Flow(EntryMode.LOBBY)) }
        backend.transport.capabilities = setOf(RoomCapability.REDIRECT)
        assertThrows(IllegalArgumentException::class.java) {
            EntryRoom(roomRef("entry"), spec(EntryMode.LOBBY), backend, Flow(EntryMode.LOBBY))
        }
        assertEquals(0, backend.opened)
    }

    @Test fun `entry delivers only live inputs of its own instance and never delegates start to flow`() {
        val backend = Backend()
        val flow = Flow()
        val room = EntryRoom(roomRef("entry"), spec(), backend, flow)
        backend.events += listOf(EntryEvent.Connected(EntryArrival(connection("old"))),
            EntryEvent.Answered(EntryAnswer(connection("entry", "offline"), "choose", "new")),
            EntryEvent.Connected(EntryArrival(connection("entry"))),
            EntryEvent.StartRequested(connection("entry")))
        room.step()
        assertEquals(1, flow.connected)
        assertEquals(0, flow.answered)
        assertEquals(1, backend.deniedStarts)
        assertNull(room.describe(RoomLifecycle.READY).gamePhase)
    }

    @Test fun `server retains failed cleanup and never applies stale close to rebuilt room`() {
        val server = ServerRooms(testServer)
        val backends = mutableListOf<Backend>()
        server.register(spec()) { ref ->
            val backend = Backend(TestTransport(ConnectionState(ConnectionRef(ref, ConnectionId("player")), RoomRole.ENTRY, null)))
            backends += backend
            EntryRoom(ref, spec(), backend, Flow())
        }
        val first = server.open(spec().id).value()
        backends[0].closeResult = OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        assertTrue(server.close(first) is RoomResult.Rejected)
        assertEquals(HostState.CLEANUP_FAILED, server.hostState(spec().id))
        assertEquals(first, server.snapshots().single().ref)
        assertTrue(server.open(spec().id) is RoomResult.Rejected)
        assertEquals(1, backends.size)
        backends[0].closeResult = OperationResult.Accepted
        assertEquals(RoomResult.Value(Unit), server.close(first))
        val next = server.open(spec().id).value()
        assertNotEquals(first, next)
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), server.close(first))
        assertEquals(next, server.snapshots().single().ref)
        assertEquals(RoomResult.Value(Unit), server.shutdown())
        assertTrue(server.open(spec().id) is RoomResult.Rejected)
        assertTrue(server.register(EntryRoomSpec(RoomSpecId("another"), testCompatibility, EntryMode.REDIRECT)) {
            error("must not construct after shutdown")
        } is RoomResult.Rejected)
    }

    @Test fun `invalid factory identity is still retained until cleanup confirmed`() {
        val server = ServerRooms(testServer)
        val backend = Backend().apply { closeResult = OperationResult.Rejected(RejectReason.RELEASE_FAILED) }
        server.register(spec()) { EntryRoom(roomRef("wrong"), spec(), backend, Flow()) }
        assertTrue(server.open(spec().id) is RoomResult.Rejected)
        assertEquals(1, backend.closed)
        assertEquals(HostState.CLEANUP_FAILED, server.hostState(spec().id))
        assertNotEquals(roomRef("wrong"), server.snapshots().single().ref)
        assertEquals(0, backend.opened)
    }

    @Test fun `one failed room step does not prevent another room from advancing`() {
        val server = ServerRooms(testServer)
        var secondSteps = 0
        listOf("bad", "good").forEach { id ->
            val spec = GameRoomSpec(RoomSpecId(id), testCompatibility)
            server.register(spec) { ref -> object : ManagedRoom {
                override val ref = ref
                override val spec = spec
                override val connections = TestTransport()
                override fun open() = OperationResult.Accepted
                override fun close() = OperationResult.Accepted
                override fun isCloseConfirmed() = true
                override fun describe(lifecycle: RoomLifecycle) = descriptor(ref, id)
                override fun step() { if (id == "bad") error("room failure") else secondSteps++ }
            } }
            server.open(spec.id)
        }
        server.step()
        assertEquals(HostState.CLOSED, server.hostState(RoomSpecId("bad")))
        assertEquals(HostState.OPEN, server.hostState(RoomSpecId("good")))
        assertEquals(1, secondSteps)
    }
}
