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

    @Test
    fun `server map selection uses catalog and room permission without guessing names`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = host
            players = listOf(host, guest).mapIndexed { slot, id ->
                PlayerView(id, generation, slot, true, true, slot.toLong())
            }
            catalog = LobbyCatalog(generation, listOf(
                LobbyMapOption(LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("a/Trial.tmx")), "Trial"),
                LobbyMapOption(LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("b/Trial.tmx")), "Trial"),
            ), emptyList())
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val replies = mutableListOf<CommandMessage>()
        val console = CommandInvocation(CommandSource.Console, CommandScope(game.report().sessionId, game.generation),
            CommandReply { replies += it })
        fun execute(text: String, invocation: CommandInvocation = console): CommandMessage {
            commands.dispatcher.submit(text, invocation)
            commands.dispatcher.drain()
            return replies.last()
        }
        assertEquals(CommandStatus.DENIED, execute("map list custom", console.copy(source = CommandSource.Player(guest))).status)
        assertTrue(execute("map list custom").text.contains("a/Trial.tmx"))
        assertEquals(CommandStatus.INVALID_ARGUMENT, execute("map set custom Trial").status)
        assertEquals(CommandStatus.INVALID_ARGUMENT, execute("map set custom ../secret.tmx").status)
        assertTrue(game.lobbyActions.isEmpty())
        assertEquals(CommandStatus.SUCCESS, execute("map set custom a/Trial.tmx").status)
        assertEquals(RoomActor.Server, game.lobbyActions.single().actor)
        assertEquals(CommandStatus.SUCCESS, execute("map set custom b/Trial.tmx", console.copy(source = CommandSource.Player(host))).status)
        assertEquals(RoomActor.Player(host), game.lobbyActions.last().actor)
        game.phase = EnginePhase.IN_MATCH
        assertEquals(CommandStatus.FAILED, execute("map set custom a/Trial.tmx").status)
        assertEquals(2, game.lobbyActions.size)
        commands.close()
    }

    @Test
    fun `player command replies are directed and never broadcast or sent to next generation`() {
        val id = PlayerId("player")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(id, generation, 0, true, true, 0))
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val input = PlayerTextCommand(id, game.report().sessionId, game.generation, "help")
        commands.submitPlayer(input)
        commands.dispatcher.drain()
        assertTrue(game.privateChats.isNotEmpty())
        assertTrue(game.privateChats.all { it.first == id && it.second.length <= 240 })
        assertTrue(game.privateChats.none { it.second.startsWith("map set") })
        assertTrue(game.chats.isEmpty())
        val count = game.privateChats.size
        game.generation = MatchGeneration(2)
        commands.submitPlayer(input)
        commands.dispatcher.drain()
        assertEquals(count, game.privateChats.size)
        assertTrue(game.chats.isEmpty())
        commands.close()
    }
}
