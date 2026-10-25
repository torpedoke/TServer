package tserver.runtime.command

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.game.EnginePhase
import tserver.game.GamePorts
import tserver.game.HostLifecycle
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.RejectReason
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class RoomStartCommandsTest {
    @Test
    fun `console can start from lobby and help identifies console command`() {
        withCommands(FakeGame().apply { phase = EnginePhase.LOBBY }) { game, execute ->
            val help = execute("help")
            assertEquals(CommandStatus.SUCCESS, help.status)
            assertTrue(help.text.contains("start：从战役室开始对局（仅服务端控制台）"))

            val result = execute("start")
            assertEquals(CommandStatus.SUCCESS, result.status)
            assertEquals("已请求开始对局，请以房间状态确认加载完成。", result.text)
            assertEquals(1, game.startCalls)
            assertEquals(EnginePhase.IN_MATCH, game.phase)
        }
    }

    @Test
    fun `start is rejected outside lobby without invoking lifecycle`() {
        withCommands(FakeGame().apply { phase = EnginePhase.READY }) { game, execute ->
            val result = execute("start")
            assertEquals(CommandStatus.DENIED, result.status)
            assertTrue(result.text.contains("start不可用：该命令只能在战役室内使用"))
            assertEquals(0, game.startCalls)
        }
    }

    @Test
    fun `players cannot invoke or discover start`() {
        val player = PlayerId("player")
        withCommands(FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(player, generation, 0, true, true, 0))
        }, CommandSource.Player(player)) { game, execute ->
            val help = execute("help")
            assertEquals(CommandStatus.SUCCESS, help.status)
            assertFalse(help.text.contains("start："))

            val result = execute("start")
            assertEquals(CommandStatus.DENIED, result.status)
            assertTrue(result.text.contains("当前来源不能执行此命令"))
            assertEquals(0, game.startCalls)
            assertEquals(EnginePhase.LOBBY, game.phase)
        }
    }

    @Test
    fun `lifecycle rejection is reported as failure rather than success`() {
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val lifecycle = RejectingStartLifecycle(game, RejectReason.UNSUPPORTED)
        val session = GameSession(GamePorts(lifecycle, game, game, game))
        SessionCommands(session).use { commands ->
            val replies = mutableListOf<CommandMessage>()
            val invocation = CommandInvocation(
                CommandSource.Console,
                CommandScope(game.report().sessionId, game.generation),
                CommandReply { replies += it },
            )
            val submitted = commands.dispatcher.submit("start", invocation)
            commands.dispatcher.drain()

            assertEquals(CommandStatus.ACCEPTED, submitted.status)
            val result = replies.single()
            assertEquals(CommandStatus.FAILED, result.status)
            assertEquals("开始对局失败：当前游戏适配器不支持开始对局。", result.text)
            assertEquals(EnginePhase.LOBBY, game.phase)
        }
    }

    private fun withCommands(
        game: FakeGame,
        source: CommandSource = CommandSource.Console,
        block: (FakeGame, (String) -> CommandMessage) -> Unit,
    ) {
        SessionCommands(GameSession(game.ports())).use { commands ->
            val replies = mutableListOf<CommandMessage>()
            val invocation = CommandInvocation(
                source,
                CommandScope(game.report().sessionId, game.generation),
                CommandReply { replies += it },
            )
            block(game) { text ->
                replies.clear()
                val submitted = commands.dispatcher.submit(text, invocation)
                commands.dispatcher.drain()
                replies.singleOrNull() ?: submitted
            }
        }
    }
}

private class RejectingStartLifecycle(
    private val delegate: HostLifecycle,
    private val reason: RejectReason,
) : HostLifecycle by delegate {
    override fun startMatch(): OperationResult = OperationResult.Rejected(reason)
}
