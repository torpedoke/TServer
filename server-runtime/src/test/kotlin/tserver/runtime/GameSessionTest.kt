package tserver.runtime

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.game.LobbyAssignment
import tserver.game.LockstepCommand
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.RejectReason
import tserver.game.Submission

class GameSessionTest {
    @Test
    fun `lobby and match follow the engine report`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())

        assertEquals(OperationResult.Accepted, session.openLobby())
        assertEquals(EnginePhase.LOBBY, session.phase())
        assertEquals(OperationResult.Accepted, session.startMatch())
        assertEquals(EnginePhase.IN_MATCH, session.phase())
        assertEquals(4L, session.snapshot().tick)
    }

    @Test
    fun `start is rejected before the engine is in the lobby`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())

        val result = session.startMatch()

        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), result)
        assertEquals(0, fake.startCalls)
        assertEquals(EnginePhase.ABSENT, session.phase())
    }

    @Test
    fun `a rejected open leaves the session on the engine phase`() {
        val fake = FakeGame()
        fake.rejectOpen = true
        val session = GameSession(fake.ports())

        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), session.openLobby())
        assertEquals(EnginePhase.ABSENT, session.phase())
    }

    @Test
    fun `stale and destroyed commands are not submitted again`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())
        session.openLobby()
        session.startMatch()
        val current = command(session.report().generation)
        val stale = command(MatchGeneration(0))

        assertTrue(session.submit(current) is Submission.Queued)
        assertEquals(Submission.Rejected(RejectReason.STALE_GENERATION), session.submit(stale))
        assertEquals(OperationResult.Accepted, session.destroy())
        assertEquals(Submission.Rejected(RejectReason.DESTROYED), session.submit(current))

        assertEquals(listOf(current), fake.submitted)
        assertEquals(1, fake.submitCalls)
        assertEquals(EnginePhase.DESTROYED, session.phase())
    }

    @Test
    fun `returning to the lobby retires the previous generation`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())
        session.openLobby()
        session.startMatch()
        val previous = command(session.report().generation)

        assertEquals(OperationResult.Accepted, session.returnToLobby())
        assertEquals(EnginePhase.LOBBY, session.phase())
        session.startMatch()
        assertEquals(Submission.Rejected(RejectReason.STALE_GENERATION), session.submit(previous))
        assertTrue(fake.submitted.isEmpty())
    }

    @Test
    fun `room control stops after destroy and does not accept a stale roster`() {
        val fake = FakeGame()
        val session = GameSession(fake.ports())
        val player = PlayerId("p1")

        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), session.assignLobbyTeam(
            LobbyAssignment(player, MatchGeneration(1), team = 1),
        ))
        session.openLobby()
        assertEquals(OperationResult.Accepted, session.sendChat("hello"))
        assertEquals(OperationResult.Rejected(RejectReason.STALE_GENERATION), session.assignLobbyTeam(
            LobbyAssignment(player, MatchGeneration(0), team = 2),
        ))
        session.destroy()
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), session.sendChat("again"))
        assertEquals(listOf("hello"), fake.chats)
    }

    private fun command(generation: MatchGeneration) = LockstepCommand(
        generation = generation,
        action = "spawn",
        parameters = mapOf("unit" to "builder"),
        target = null,
    )
}
