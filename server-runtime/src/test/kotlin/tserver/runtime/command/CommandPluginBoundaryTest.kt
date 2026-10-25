package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class CommandPluginBoundaryTest {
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
