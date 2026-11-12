package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.game.LobbyMapSelection
import tserver.game.LobbyMapType
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.MessageLane
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.api.*

class SessionCommandsTest {
    @Test fun `command actor account is a host projection not a name or fingerprint fallback`() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val id = PlayerId("player")
        val account = AuthenticatedPlayerAccount("account", "host", "subject")
        val player = PlayerView(id, game.generation, 0, true, true, 1, name = "claimed-name",
            clientFingerprint = "claimed-fingerprint", authenticatedAccount = account)
        game.players = listOf(player)
        SessionCommands(GameSession(game.ports())).use { commands ->
            val actors = mutableListOf<CommandActor?>()
            commands.pluginCommands("account-probe") { true }.register(PluginCommand(
                name = "who-am-i", description = "Read host identity", access = CommandAccess.EVERYONE,
                phases = setOf(RoomPhase.LOBBY),
            ), PluginCommandHandler { call ->
                actors += call.actor
                CommandResponse(ReplyStatus.SUCCESS, "ok")
            }).use {
                fun execute(source: CommandSource) {
                    val replies = mutableListOf<CommandMessage>()
                    commands.dispatcher.submit("who-am-i", CommandInvocation(source,
                        CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it }))
                    commands.dispatcher.drain()
                    assertEquals(CommandStatus.SUCCESS, replies.last().status)
                }
                execute(CommandSource.Player(id))
                assertEquals(AuthenticatedAccount("account", "host", "subject"), actors.last()!!.authenticatedAccount)
                game.players = listOf(player.copy(authenticatedAccount = null))
                execute(CommandSource.Player(id))
                assertNull(actors.last()!!.authenticatedAccount)
                assertEquals("claimed-fingerprint", actors.last()!!.clientFingerprint)
                execute(CommandSource.Console)
                assertNull(actors.last())
            }
        }
    }

    @Test
    fun c2CommandDefaultsSurviveCallerArgumentReplacement() {
        assertC2DefaultSnapshot { arguments ->
            arguments[0] = arguments[0].copy(defaultValue = "3601s")
        }
    }

    @Test
    fun c2CommandDefaultsSurviveCallerArgumentListClear() {
        assertC2DefaultSnapshot { it.clear() }
    }

    private fun assertC2DefaultSnapshot(mutate: (MutableList<TextArgument>) -> Unit) {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val arguments = mutableListOf(TextArgument("delay", optional = true, defaultValue = "5s",
            type = TextArgumentType.INTEGER_SECONDS))
        SessionCommands(GameSession(game.ports())).use { commands ->
            val received = mutableListOf<String?>()
            commands.pluginCommands("default-snapshot") { true }.register(PluginCommand(
                name = "snapshot-delay",
                description = "Default argument snapshot probe",
                access = CommandAccess.CONSOLE,
                phases = setOf(RoomPhase.LOBBY),
                arguments = arguments,
            ), PluginCommandHandler { call ->
                received += call.argument("delay")
                CommandResponse(ReplyStatus.SUCCESS, "ok")
            }).use {
                val replies = mutableListOf<CommandMessage>()
                val invocation = CommandInvocation(CommandSource.Console,
                    CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it })
                fun execute(text: String): CommandMessage {
                    replies.clear()
                    commands.dispatcher.submit(text, invocation)
                    commands.dispatcher.drain()
                    return replies.single()
                }

                assertEquals(CommandStatus.SUCCESS, execute("snapshot-delay").status)
                assertEquals(listOf("5s"), received)

                mutate(arguments)
                assertEquals(CommandStatus.SUCCESS, execute("snapshot-delay 9S").status)
                assertEquals(listOf("5s", "9S"), received)
                assertEquals(CommandStatus.INVALID_ARGUMENT, execute("snapshot-delay 3601s").status)
                assertEquals(2, received.size, "Invalid explicit input must not reach the handler")

                assertEquals(CommandStatus.SUCCESS, execute("snapshot-delay").status)
                assertEquals(listOf("5s", "9S", "5s"), received,
                    "Omitted input must use the default validated at registration")
            }
        }
    }

    @Test
    fun `plugin command room actions only return the match for the controller`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val game = FakeGame().apply {
            phase = EnginePhase.IN_MATCH
            controller = host
            deferReturn = true
            players = listOf(host, guest).mapIndexed { slot, id ->
                PlayerView(id, generation, slot, true, true, slot.toLong())
            }
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val results = mutableListOf<RoomReturnResult>()
        commands.pluginCommands("returner") { true }.register(PluginCommand(
            name = "returner",
            description = "请求返厅",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.IN_MATCH),
        ), PluginCommandHandler { call ->
            results += call.room.requestReturnToLobby(3)
            CommandResponse(ReplyStatus.SUCCESS, "ok")
        })
        val replies = mutableListOf<CommandMessage>()
        fun execute(source: CommandSource): CommandMessage {
            commands.dispatcher.submit("returner", CommandInvocation(source,
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it }))
            commands.dispatcher.drain()
            return replies.last()
        }

        assertEquals(CommandStatus.SUCCESS, execute(CommandSource.Player(guest)).status)
        assertEquals(RoomReturnResult.NOT_ALLOWED, results.last())

        assertEquals(CommandStatus.SUCCESS, execute(CommandSource.Player(host)).status)
        assertEquals(RoomReturnResult.ACCEPTED, results.last())
        assertEquals(3, game.lastReturnDelay)
        assertEquals(1, game.returnCalls)
    }

    @Test
    fun `match diagnostics only suggest commands executable in the current phase`() {
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        SessionCommands(GameSession(game.ports())).use { commands ->
            val invocation = CommandInvocation(CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation), CommandReply { })
            for (text in listOf("map", "map xyz", "unknown")) {
                val diagnostic = commands.dispatcher.submit(text, invocation)
                assertTrue(diagnostic.text.contains("map list"), diagnostic.text)
                assertFalse(diagnostic.text.contains("map set"), diagnostic.text)
            }
            game.phase = EnginePhase.LOBBY
            assertTrue(commands.dispatcher.submit("map", invocation).text.contains("map set"))
        }
    }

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
    fun `disabled official maps report configuration instead of an empty directory`() {
        val host = PlayerId("host")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = host
            players = listOf(PlayerView(host, generation, 0, true, true, 0))
            catalog = LobbyCatalog(
                generation,
                listOf(
                    LobbyMapOption(
                        LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("[z;p2]Official (2p).tmx")),
                        "Official",
                    ),
                    LobbyMapOption(
                        LobbyMapSelection(LobbyMapType.CUSTOM, LobbyMapId("Server Map.tmx")),
                        "Server Map",
                    ),
                ),
                emptyList(),
                disabledMapTypes = setOf(LobbyMapType.SKIRMISH),
            )
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val replies = mutableListOf<CommandMessage>()
        val invocation = CommandInvocation(CommandSource.Console,
            CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it })
        fun execute(text: String): CommandMessage {
            commands.dispatcher.submit(text, invocation)
            commands.dispatcher.drain()
            return replies.last()
        }

        assertEquals(CommandStatus.FAILED, execute("map list skirmish").status)
        assertEquals(CommandStatus.FAILED, execute("map set skirmish [z;p2]Official (2p).tmx").status)
        assertTrue(game.lobbyActions.isEmpty())
        assertEquals(CommandStatus.SUCCESS, execute("map list custom").status)
        assertTrue(replies.last().text.contains("Server Map.tmx"))
        assertEquals(CommandStatus.SUCCESS, execute("map set custom Server Map.tmx").status)
        assertEquals(1, game.lobbyActions.size)
        commands.close()
    }

    @Test
    fun `map diagnostics show real syntax and never leak subcommands the source cannot use`() {
        val host = PlayerId("host")
        val guest = PlayerId("guest")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = host
            players = listOf(host, guest).mapIndexed { slot, id ->
                PlayerView(id, generation, slot, true, true, slot.toLong())
            }
            catalog = LobbyCatalog(generation, emptyList(), emptyList())
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val replies = mutableListOf<CommandMessage>()
        fun execute(text: String, player: PlayerId = guest): CommandMessage {
            commands.dispatcher.submit(text, CommandInvocation(CommandSource.Player(player),
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it }))
            commands.dispatcher.drain()
            return replies.last()
        }

        val badPage = execute("map list custom abc")
        assertEquals(CommandStatus.INVALID_ARGUMENT, badPage.status)
        assertTrue(badPage.text.contains("参数 2「页码」的值「abc」无效"))
        assertTrue(badPage.text.contains("需：1 起的整数"))
        assertTrue(badPage.text.contains("用法：map list [类型] [页码]"))
        assertTrue(badPage.text.contains("例：map list custom 2"))
        assertTrue(badPage.text.contains("↑"))

        val upper = execute("MAP LIST CUSTOM")
        assertEquals(CommandStatus.SUCCESS, upper.status)
        assertTrue(upper.text.contains("地图目录"))

        val extra = execute("map list custom 1 extra")
        assertEquals(CommandStatus.INVALID_ARGUMENT, extra.status)
        assertTrue(extra.text.contains("参数过多"))

        val guestMissing = execute("map")
        assertEquals(CommandStatus.INVALID_ARGUMENT, guestMissing.status)
        assertTrue(guestMissing.text.contains("缺少子命令：map"))
        assertTrue(guestMissing.text.contains("map list [类型] [页码]"))
        assertFalse(guestMissing.text.contains("map set"))

        val guestUnknown = execute("map xyz")
        assertEquals(CommandStatus.UNKNOWN_COMMAND, guestUnknown.status)
        assertTrue(guestUnknown.text.contains("未知子命令「xyz」：map"))
        assertFalse(guestUnknown.text.contains("map set"))

        val hostMissing = execute("map", host)
        assertTrue(hostMissing.text.contains("map list [类型] [页码]"))
        assertTrue(hostMissing.text.contains("map set <类型> <地图…>"))
        assertTrue(game.lobbyActions.isEmpty())
        commands.close()
    }

    @Test
    fun `long diagnostics still fit the player message frame budget`() {
        val id = PlayerId("player")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(id, generation, 0, true, true, 0))
        }
        val commands = SessionCommands(GameSession(game.ports()))
        val plugin = commands.pluginCommands("long") { true }
        val registrations = (0 until 6).map { index ->
            plugin.register(PluginCommand(
                name = "long$index",
                description = "很长的用途说明".repeat(20),
                access = CommandAccess.EVERYONE,
                phases = setOf(RoomPhase.LOBBY),
                examples = listOf("long$index"),
            )) { CommandResponse(ReplyStatus.SUCCESS, "ok") }
        }

        commands.submitPlayer(PlayerTextCommand(id, game.report().sessionId, game.generation, "nope"))
        commands.dispatcher.drain()
        commands.flushMessages()
        val frames = game.messageFrames.map { it.second.text }
        assertTrue(frames.isNotEmpty(), "多命令未知提示被消息服务整条拒绝")
        assertTrue(frames.size <= 12, "单条提示超过消息帧上限：${frames.size}")
        assertTrue(frames.all { it.length <= 180 })
        assertTrue(frames.joinToString("\n").contains("未知命令"))
        assertTrue(frames.joinToString("\n").contains("long0"))
        // 原版聊天把新帧放在上面，模拟客户端从上到下读到的顺序。
        val displayed = frames.asReversed()
        assertTrue(displayed.first().contains("未知命令"))
        val inputIndex = displayed.indexOfFirst { it.startsWith("输入（不含聊天前缀）：") }
        val markerIndex = displayed.indexOfFirst { it.contains("↑ 此处命令名无效") }
        assertTrue(inputIndex >= 0 && markerIndex == inputIndex + 1)

        val before = game.messageFrames.size
        commands.submitPlayer(PlayerTextCommand(id, game.report().sessionId, game.generation,
            "map " + "中".repeat(100)))
        commands.dispatcher.drain()
        commands.flushMessages()
        val longFrames = game.messageFrames.drop(before).map { it.second.text }
        assertTrue(longFrames.isNotEmpty(), "长中文回显被消息服务整条拒绝")
        assertTrue(longFrames.size <= 12)
        assertTrue(longFrames.all { it.length <= 180 })
        assertTrue(longFrames.joinToString("\n").contains("↑"))

        registrations.forEach { it.close() }
        commands.close()
    }

    @Test
    fun `plugin typed arguments are validated centrally while handlers receive raw text`() {
        val id = PlayerId("player")
        val game = FakeGame().apply {
            phase = EnginePhase.IN_MATCH
            players = listOf(PlayerView(id, generation, 0, true, true, 0))
        }
        val commands = SessionCommands(GameSession(game.ports()))
        var received: String? = null
        var calls = 0
        fun handler() = PluginCommandHandler { call ->
            calls++
            received = call.argument("延迟")
            CommandResponse(ReplyStatus.SUCCESS, "ok")
        }
        val registration = commands.pluginCommands("demo") { true }.register(PluginCommand(
            name = "return",
            description = "整局返回战役室",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.IN_MATCH),
            arguments = listOf(TextArgument("延迟", optional = true, defaultValue = "5s",
                type = TextArgumentType.INTEGER_SECONDS,
                purpose = "返厅延迟秒数；0 表示立即返回",
                example = "5s")),
            examples = listOf("return 5s"),
        ), handler())

        val replies = mutableListOf<CommandMessage>()
        fun execute(text: String): CommandMessage {
            commands.dispatcher.submit(text, CommandInvocation(CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it }))
            commands.dispatcher.drain()
            return replies.last()
        }

        assertEquals(CommandStatus.SUCCESS, execute("return 5s").status)
        assertEquals("5s", received)
        assertEquals(CommandStatus.SUCCESS, execute("return 3600S").status)
        assertEquals("3600S", received)
        assertEquals(CommandStatus.SUCCESS, execute("return").status)
        assertEquals("5s", received)

        val callsBeforeInvalid = calls
        val invalid = execute("return 3601s")
        assertEquals(CommandStatus.INVALID_ARGUMENT, invalid.status)
        assertTrue(invalid.text.contains("参数 1「延迟」的值「3601s」无效"))
        assertTrue(invalid.text.contains("需：0 到 3600 的整数秒（可带 s）"))
        assertTrue(invalid.text.contains("用途：返厅延迟秒数；0 表示立即返回"))
        assertTrue(invalid.text.contains("示例值：5s"))
        assertTrue(invalid.text.contains("例：return 5s"))
        assertTrue(invalid.text.contains("↑"))
        assertEquals(callsBeforeInvalid, calls)

        val playerReplies = mutableListOf<CommandMessage>()
        commands.dispatcher.submit("return 1ms", CommandInvocation(CommandSource.Player(id),
            CommandScope(game.report().sessionId, game.generation), CommandReply { playerReplies += it }))
        commands.dispatcher.drain()
        assertEquals(CommandStatus.INVALID_ARGUMENT, playerReplies.last().status)
        assertTrue(playerReplies.last().text.contains("参数 1「延迟」的值「1ms」无效"))
        assertTrue(playerReplies.last().text.contains("↑"))
        assertEquals(callsBeforeInvalid, calls)

        assertThrows(IllegalArgumentException::class.java) {
            commands.pluginCommands("bad") { true }.register(PluginCommand(
                name = "bad",
                description = "坏默认值",
                access = CommandAccess.EVERYONE,
                phases = setOf(RoomPhase.IN_MATCH),
                arguments = listOf(TextArgument("延迟", optional = true, defaultValue = "3601s",
                    type = TextArgumentType.INTEGER_SECONDS)),
            ), handler())
        }
        assertThrows(IllegalArgumentException::class.java) {
            commands.pluginCommands("worse") { true }.register(PluginCommand(
                name = "worse",
                description = "坏示例",
                access = CommandAccess.EVERYONE,
                phases = setOf(RoomPhase.IN_MATCH),
                arguments = listOf(TextArgument("延迟", optional = true, example = "1ms",
                    type = TextArgumentType.INTEGER_SECONDS)),
            ), handler())
        }

        registration.close()
        commands.close()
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
}
