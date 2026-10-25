package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.MessageLane
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages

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
        assertEquals(CommandStatus.SUCCESS, execute("map list custom", console.copy(source = CommandSource.Player(guest))).status)
        assertEquals(CommandStatus.DENIED, execute("map set custom a/Trial.tmx", console.copy(source = CommandSource.Player(guest))).status)
        assertTrue(execute("map list custom").text.contains("a/Trial.tmx"))
        assertEquals(CommandStatus.INVALID_ARGUMENT, execute("map set custom Trial").status)
        assertEquals(CommandStatus.INVALID_ARGUMENT, execute("map set custom ../secret.tmx").status)
        assertTrue(game.lobbyActions.isEmpty())
        assertEquals(CommandStatus.SUCCESS, execute("map set custom a/Trial.tmx").status)
        assertEquals(RoomActor.Server, game.lobbyActions.single().actor)
        assertEquals(CommandStatus.SUCCESS, execute("map set custom b/Trial.tmx", console.copy(source = CommandSource.Player(host))).status)
        assertEquals(RoomActor.Player(host), game.lobbyActions.last().actor)
        game.phase = EnginePhase.IN_MATCH
        assertEquals(CommandStatus.DENIED, execute("map set custom a/Trial.tmx").status)
        assertEquals(2, game.lobbyActions.size)
        commands.close()
    }

    @Test
    fun `map listing requires a live human and remains visible without map editing permission`() {
        val guest = PlayerId("guest")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(guest, generation, 0, true, true, 1))
            catalog = LobbyCatalog(generation, emptyList(), emptyList())
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val replies = mutableListOf<CommandMessage>()
        val invocation = CommandInvocation(CommandSource.Player(guest),
            CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it })
        fun execute(text: String): CommandMessage {
            commands.dispatcher.submit(text, invocation)
            commands.dispatcher.drain()
            return replies.last()
        }
        assertEquals(CommandStatus.SUCCESS, execute("help").status)
        assertTrue(replies.last().text.contains("map list"))
        assertFalse(replies.last().text.contains("map set"))
        assertEquals(CommandStatus.SUCCESS, execute("map list").status)
        assertTrue(replies.last().text.contains("此类型没有地图"))
        game.players = game.players.map { it.copy(connected = false) }
        assertEquals(CommandStatus.DENIED, execute("map list").status)
        game.players = game.players.map { it.copy(connected = true, remoteHuman = false) }
        assertEquals(CommandStatus.DENIED, execute("map list").status)
        assertTrue(game.lobbyActions.isEmpty())
        commands.close()
    }

    @Test
    fun `player command replies use captured connection and message service framing`() {
        val id = PlayerId("player")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(id, generation, 0, true, true, 0))
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val input = PlayerTextCommand(id, game.report().sessionId, game.generation, "help")
        commands.submitPlayer(input)
        commands.dispatcher.drain()
        commands.flushMessages()
        assertTrue(game.messageFrames.isNotEmpty())
        assertTrue(game.messageFrames.all { it.first.player == id && it.second.text.length <= 180 })
        assertTrue(game.messageFrames.joinToString("") { it.second.text }.contains("命令帮助"))
        assertTrue(game.messageFrames.joinToString("") { it.second.text }.contains("map set").not())
        assertTrue(game.chats.isEmpty())

        val beforeStale = game.messageFrames.size
        commands.submitPlayer(input)
        game.generation = MatchGeneration(2)
        commands.dispatcher.drain()
        commands.flushMessages()
        assertTrue(game.messageFrames.drop(beforeStale).any { it.first.instanceId == "fake-instance" })
        assertTrue(game.messageFrames.drop(beforeStale).joinToString("") { it.second.text }.contains("代次已过期"))
        assertTrue(game.chats.isEmpty())
        commands.close()
    }

    @Test
    fun `stale command reply is not redirected to a reconnected player with a new id`() {
        val id = PlayerId("player")
        val reconnectedId = PlayerId("player-reconnected")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(id, generation, 0, true, true, 0))
        }
        val commands = SessionCommands(GameSession(game.ports()))
        commands.submitPlayer(PlayerTextCommand(id, game.report().sessionId, game.generation, "help"))
        game.players = listOf(PlayerView(reconnectedId, game.generation, 0, true, true, 0))
        commands.dispatcher.drain()
        commands.flushMessages()
        assertTrue(game.messageFrames.isEmpty())
        assertTrue(game.chats.isEmpty())
        commands.close()
    }

    @Test
    fun `closing commands using shared message service does not close that service`() {
        val id = PlayerId("player")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(id, generation, 0, true, true, 0))
        }
        val session = GameSession(game.ports())
        val messages = SessionMessages(SessionMessageTransport(session))
        val commands = SessionCommands(session, messages)
        commands.close()

        val sender = messages.sender("test-after-command-close", MessageGrants(direct = true), MessageLane.CORE)
        sender.send(game.messageSnapshot()!!.recipients.single(), "仍可发送")
        messages.drain()
        assertEquals("仍可发送", game.messageFrames.single().second.text)
        assertTrue(game.chats.isEmpty())
        sender.close()
        messages.close()
    }

    @Test
    fun `cli probe mistakes keep their headline and caret`() {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            catalog = LobbyCatalog(generation, emptyList(), emptyList())
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val replies = mutableListOf<CommandMessage>()
        fun execute(text: String): CommandMessage {
            commands.dispatcher.submit(text, CommandInvocation(CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it }))
            commands.dispatcher.drain()
            return replies.last()
        }
        val cases = listOf(
            Triple("map", CommandStatus.INVALID_ARGUMENT, "缺少子命令：map"),
            Triple("map ?", CommandStatus.UNKNOWN_COMMAND, "未知子命令「?」：map"),
            Triple("map set custom", CommandStatus.INVALID_ARGUMENT, "缺少参数：第 2 个参数「地图」"),
            Triple("map list custom abc", CommandStatus.INVALID_ARGUMENT, "参数 2「页码」的值「abc」无效"),
            Triple("map list custom 1 extra", CommandStatus.INVALID_ARGUMENT, "参数过多：第 5 个词「extra」多余"),
            Triple("map 'abc", CommandStatus.INVALID_ARGUMENT, "输入有误：引号未闭合"),
            Triple("status extra", CommandStatus.INVALID_ARGUMENT, "参数过多：第 2 个词「extra」多余"),
        )
        for ((text, status, headline) in cases) {
            val message = execute(text)
            assertEquals(status, message.status, text)
            assertTrue(message.text.contains(headline), "$text\n${message.text}")
            val lines = message.text.lines()
            assertTrue(lines.any { it.startsWith(".") && it.contains("↑") }, "$text\n${message.text}")
        }
        assertTrue(execute("status extra").text.contains("例：status"))
        commands.close()
    }


}
