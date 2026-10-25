package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.message.*

class CommandReplyIsolationTest {
    private val noisy = PlayerId("noisy")
    private val other = PlayerId("other")
    private fun game() = FakeGame().apply {
        phase = EnginePhase.LOBBY
        players = listOf(noisy, other).mapIndexed { slot, id -> PlayerView(id, generation, slot, true, true, slot.toLong()) }
    }
    private fun FakeGame.input(id: PlayerId, text: String) = PlayerTextCommand(id, report().sessionId, generation, text)

    @Test
    fun `one player's error replies do not exhaust another player's quota`() {
        val game = game()
        SessionCommands(GameSession(game.ports())).use { commands ->
            repeat(8) {
                commands.submitPlayer(game.input(noisy, "status extra"))
                commands.flushMessages()
            }
            commands.submitPlayer(game.input(other, "status"))
            commands.dispatcher.drain()
            commands.flushMessages()
            assertTrue(game.messageFrames.any { it.first.player == other && "阶段：战役室" in it.second.text })
            assertTrue(game.chats.isEmpty())
        }
    }

    @Test
    fun `disconnect frees reply owner and exhausted owner pool keeps fallback alive`() {
        for (maxOwners in listOf(1, 2)) {
            val game = game()
            val session = GameSession(game.ports())
            SessionMessages(SessionMessageTransport(session), MessageLimits(maxOwners = maxOwners)).use { messages ->
                SessionCommands(session, messages).use { commands ->
                    commands.submitPlayer(game.input(noisy, "status"))
                    commands.dispatcher.drain()
                    messages.drain()
                    game.players = game.players.filter { it.id == other }
                    commands.submitPlayer(game.input(other, "status"))
                    commands.dispatcher.drain()
                    messages.drain()
                    assertTrue(game.messageFrames.any { it.first.player == other && "阶段：战役室" in it.second.text },
                        "发送者容量 $maxOwners 下仍应回复第二位玩家")
                    assertTrue(game.chats.isEmpty())
                }
            }
        }
    }
}
