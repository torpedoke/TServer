package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.application.RoomHost

class SessionConnectionTransportTest {
    @Test fun `connection survives generation change but old adapter identity is retired on reconnect`() {
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("player"), generation, 0, true, true, 1))
        }
        val session = GameSession(fake.ports())
        val transport = SessionConnectionTransport(roomRef("game"), session)
        val first = requireNotNull(transport.snapshot()).single().ref
        fake.generation = MatchGeneration(2)
        fake.phase = EnginePhase.IN_MATCH
        assertEquals(first, requireNotNull(transport.snapshot()).single().ref)
        assertEquals(GamePhase.IN_MATCH, transport.connection(first)?.gamePhase)
        fake.messageInstanceId = "replacement"
        val next = requireNotNull(transport.snapshot()).single().ref
        assertNotEquals(first, next)
        assertNull(transport.connection(first))
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_CONNECTION), transport.message(first, "old"))
        assertTrue(fake.messageFrames.isEmpty())
        assertEquals(RoomResult.Value(Unit), transport.message(next, "new"))
        assertEquals(1, fake.messageFrames.size)
        assertFalse(RoomCapability.REDIRECT in transport.capabilities)
        assertEquals(RedirectSubmission.Rejected(RoomFailure.UNSUPPORTED), transport.redirect(next, testEndpoint))
    }

    @Test fun `existing hosted game lifecycle is reused without creating another engine or session`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())
        val hosted = HostedGameRoom(session, serverDir = null, applicationCatalog = null)
        val game = GameRoom(roomRef("game"), GameRoomSpec(RoomSpecId("game"), testCompatibility), hosted)
        val host = RoomHost { game }
        assertEquals(OperationResult.Accepted, host.open())
        assertSame(session, game.session)
        assertEquals(GamePhase.LOBBY, game.describe(RoomLifecycle.READY).gamePhase)
        assertFalse(game.describe(RoomLifecycle.READY).acceptsNewPlayers)
        assertEquals(OperationResult.Accepted, host.shutdown())
        assertEquals(EnginePhase.DESTROYED, fake.phase)
    }
}
