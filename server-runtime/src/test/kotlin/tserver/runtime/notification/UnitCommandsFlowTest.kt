package tserver.runtime.notification

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.EnginePhase
import tserver.game.MatchGeneration
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.UnitActionSubmission
import tserver.game.UnitMemoryValue
import tserver.game.UnitQueryResult
import tserver.game.UnitSnapshot
import tserver.game.UnitView
import tserver.plugins.units.UnitCommandsPlugin
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.command.CommandInvocation
import tserver.runtime.command.CommandMessage
import tserver.runtime.command.CommandReply
import tserver.runtime.command.CommandScope
import tserver.runtime.command.CommandSource
import tserver.runtime.command.CommandStatus
import tserver.runtime.command.SessionCommands
import tserver.runtime.plugin.PluginHost
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** 实际 Unit Commands 插件经独立加载器运行，验证 API 接线、权限与动作提交。 */
class UnitCommandsFlowTest {
    @TempDir lateinit var directory: Path

    private fun installPlugin() {
        val source = Path.of(UnitCommandsPlugin::class.java.protectionDomain.codeSource.location.toURI())
        val destination = directory.resolve("unit-commands.jar")
        if (Files.isRegularFile(source)) {
            Files.copy(source, destination)
        } else {
            JarOutputStream(Files.newOutputStream(destination)).use { jar ->
                Files.walk(source).use { files ->
                    files.filter { Files.isRegularFile(it) && it.toString().endsWith(".class") }.forEach { file ->
                        jar.putNextEntry(JarEntry(source.relativize(file).toString().replace('\\', '/')))
                        Files.copy(file, jar)
                        jar.closeEntry()
                    }
                }
                jar.putNextEntry(JarEntry("tserver-plugin.properties"))
                requireNotNull(UnitCommandsPlugin::class.java.getResourceAsStream("/tserver-plugin.properties"))
                    .use { it.copyTo(jar) }
                jar.closeEntry()
            }
        }
    }

    private fun game(): FakeGame {
        val game = FakeGame()
        game.phase = EnginePhase.IN_MATCH
        game.generation = MatchGeneration(5)
        game.controller = PlayerId("host")
        game.players = listOf(
            PlayerView(PlayerId("host"), game.generation, 0, true, true, 1, name = "host"),
            PlayerView(PlayerId("guest"), game.generation, 1, true, true, 2, name = "guest"),
        )
        game.unitRead = {
            UnitQueryResult.Available(UnitSnapshot(
                tserver.game.GameplayContext(game.report().sessionId, game.generation, game.epoch),
                31,
                listOf(UnitView(
                    tserver.game.UnitRef(
                        tserver.game.GameplayContext(game.report().sessionId, game.generation, game.epoch),
                        209,
                    ),
                    "tserverProbe", 0, 1, 100.0, 120.0, 500.0, 500.0, false,
                    setOf("t_alpha"), setOf("t_alpha"),
                    mapOf("seq" to UnitMemoryValue.Number(0.0), "missing" to UnitMemoryValue.Missing),
                    listOf("clab0001"),
                )),
            ))
        }
        game.unitWrite = {
            UnitActionSubmission.Queued(
                it.target.context, 44,
            )
        }
        return game
    }

    @Test
    fun `installed unit commands plugin lists shows and submits through real host`() {
        installPlugin()
        val game = game()
        val session = GameSession(game.ports())
        SessionCommands(session, tserver.runtime.command.DebugCommandPolicy(allowRoomController = true)).use { commands ->
            PluginHost(directory, commands).use { host ->
                host.start()
                assertTrue("tserver-unit-commands" in host.enabledPluginIds())

                fun execute(text: String, player: String?): CommandMessage {
                    val replies = mutableListOf<CommandMessage>()
                    commands.dispatcher.submit(text, CommandInvocation(
                        player?.let { CommandSource.Player(PlayerId(it)) } ?: CommandSource.Console,
                        CommandScope(game.report().sessionId, game.generation),
                        CommandReply { replies += it },
                    ))
                    commands.dispatcher.drain()
                    return replies.single()
                }

                assertEquals(CommandStatus.DENIED, execute("units", "guest").status)
                assertEquals(CommandStatus.SUCCESS, execute("units", null).status)
                val listed = execute("units 1", "host")
                assertEquals(CommandStatus.SUCCESS, listed.status)
                assertTrue(listed.text.contains("#209 tserverProbe"))
                assertTrue(listed.text.contains("tick 31"))

                val shown = execute("unit show 209", "host")
                assertEquals(CommandStatus.SUCCESS, shown.status)
                assertTrue(shown.text.contains("seq=Number(0)"))
                assertTrue(shown.text.contains("missing=Missing"))
                assertTrue(shown.text.contains("clab0001"))

                val submitted = execute("unit action 209 clab0001", "host")
                assertEquals(CommandStatus.ACCEPTED, submitted.status)
                assertTrue(submitted.text.contains("目标 tick 44"))
                assertTrue(submitted.text.contains("不代表客户端已执行"))
                assertEquals(1, game.unitActions.size)
                assertEquals(209L, game.unitActions.single().target.id)
                assertEquals("clab0001", game.unitActions.single().actionId)

                val blocked = execute("unit action 209 cnotallowed", "host")
                assertEquals(CommandStatus.DENIED, blocked.status)
                assertEquals(1, game.unitActions.size)
                val pending = mutableListOf<CommandMessage>()
                val queryCount = game.unitQueries.size
                commands.dispatcher.submit("units", CommandInvocation(
                    CommandSource.Player(PlayerId("host")),
                    CommandScope(game.report().sessionId, game.generation), CommandReply { pending += it }))
                game.controller = PlayerId("guest")
                commands.dispatcher.drain()
                assertEquals(CommandStatus.DENIED, pending.single().status)
                assertEquals(queryCount, game.unitQueries.size)
                assertEquals(CommandStatus.DENIED, execute("units", "host").status)
                assertEquals(CommandStatus.SUCCESS, execute("units", "guest").status)
            }
        }
    }

    @Test
    fun `default installed debug commands deny the room host but allow console`() {
        installPlugin()
        val game = game()
        SessionCommands(GameSession(game.ports())).use { commands ->
            PluginHost(directory, commands).use { host ->
                host.start()
                fun execute(text: String, player: String?): CommandMessage {
                    val replies = mutableListOf<CommandMessage>()
                    commands.dispatcher.submit(text, CommandInvocation(
                        player?.let { CommandSource.Player(PlayerId(it)) } ?: CommandSource.Console,
                        CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it }))
                    commands.dispatcher.drain()
                    return replies.single()
                }
                for (text in listOf("units", "unit show 209", "unit action 209 clab0001")) {
                    assertEquals(CommandStatus.DENIED, execute(text, "host").status)
                    assertEquals(CommandStatus.DENIED, execute(text, "guest").status)
                }
                assertTrue(game.unitQueries.isEmpty())
                assertTrue(game.unitActions.isEmpty())
                assertEquals(CommandStatus.SUCCESS, execute("units", null).status)
            }
        }
    }
}
