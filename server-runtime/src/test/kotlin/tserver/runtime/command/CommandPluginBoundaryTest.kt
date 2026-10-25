package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class CommandPluginBoundaryTest {
    @Test
    fun `console-only plugin commands remain room-bound and disappear on unload`() {
        val id = PlayerId("guest")
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(id, generation, 0, true, true, 0))
        }
        SessionCommands(GameSession(game.ports())).use { commands ->
            var calls = 0
            val registration = commands.pluginCommands("demo") { true }.register(PluginCommand(
                name = "audit", description = "房间审计查询", access = CommandAccess.CONSOLE,
                phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            ), PluginCommandHandler { calls++; CommandResponse(ReplyStatus.SUCCESS, "ok") })
            val replies = mutableListOf<CommandMessage>()
            val console = CommandInvocation(CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it })
            val allowAll = CommandPermissionPolicy { _, _ -> true }
            val definition = commands.registry.visible(console, allowAll).single { it.name == "audit" }
            assertEquals(CommandDomain.ROOM, definition.domain)
            assertEquals(setOf(CommandSourceKind.CONSOLE), definition.sources)
            val player = console.copy(source = CommandSource.Player(id))
            assertTrue(commands.registry.visible(player, allowAll).none { it.name == "audit" })
            assertEquals(CommandStatus.DENIED, commands.dispatcher.submit("audit", player).status)
            assertEquals(0, calls)
            commands.dispatcher.submit("audit", console)
            commands.dispatcher.drain()
            assertEquals(1, calls)
            commands.dispatcher.submit("audit", console)
            registration.close()
            commands.dispatcher.drain()
            assertEquals(CommandStatus.STALE, replies.last().status)
            assertEquals(1, calls)
            assertTrue(commands.registry.visible(console, allowAll).none { it.name == "audit" })
        }
    }

    @Test
    fun `help hides lobby-only map changes during a match even for console`() {
        val game = FakeGame().apply { phase = EnginePhase.IN_MATCH }
        SessionCommands(GameSession(game.ports())).use { commands ->
            val replies = mutableListOf<CommandMessage>()
            val console = CommandInvocation(CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it })
            val mapSet = commands.registry.visible(console, CommandPermissionPolicy { _, _ -> true })
                .single { it.name == "map set" }
            assertEquals(CommandDomain.ROOM, mapSet.domain)
            assertEquals(setOf(EnginePhase.LOBBY), mapSet.phases)
            val listed = StringBuilder()
            // 本测试只有 help/status/map list 三条当前可用命令，位于第一页。
            commands.dispatcher.submit("help", console.copy(reply = CommandReply { listed.append(it.text) }))
            commands.dispatcher.drain()
            assertTrue("map list" in listed)
            assertFalse("map set" in listed)
            assertEquals(CommandStatus.DENIED, commands.dispatcher.submit("map set custom anything", console).status)
            assertTrue("战役室" in replies.last().text)
            assertTrue(game.lobbyActions.isEmpty())
        }
    }
}
