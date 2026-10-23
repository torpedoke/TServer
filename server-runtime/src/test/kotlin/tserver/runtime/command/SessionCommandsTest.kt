package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class SessionCommandsTest {
    @Test
    fun `console and online players can query but stale sessions cannot execute`() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val session = GameSession(game.ports())
        val commands = SessionCommands(session)
        val responses = mutableListOf<CommandMessage>()
        val invocation = CommandInvocation(CommandSource.Console,
            CommandScope(game.report().sessionId, game.generation), CommandReply { responses += it })
        commands.dispatcher.submit("help", invocation)
        commands.dispatcher.drain()
        assertTrue(responses.last().text.contains("status"))
        commands.dispatcher.submit("status", invocation)
        game.generation = MatchGeneration(2)
        commands.dispatcher.drain()
        assertEquals(CommandStatus.STALE, responses.last().status)
        commands.close()
    }
}
