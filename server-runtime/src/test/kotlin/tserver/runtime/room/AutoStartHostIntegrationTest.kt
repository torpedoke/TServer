package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.EnginePhase
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.plugins.autostart.AutoStartPlugin
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.command.*
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.notification.SessionNotifications
import tserver.runtime.plugin.PluginHost
import java.nio.file.Files
import java.nio.file.Path

/** 实际插件 jar + 隔离类加载器 + 消息服务 + 命令权限 + 会话循环。 */
class AutoStartHostIntegrationTest {
    @Test
    fun `production hosted room step drives the bundled plugin`(@TempDir root: Path) {
        val plugins = Files.createDirectories(root.resolve("plugins"))
        val pluginJar = Path.of(AutoStartPlugin::class.java.protectionDomain.codeSource.location.toURI())
        Files.copy(pluginJar, plugins.resolve("tserver-auto-start.jar"))
        val data = Files.createDirectories(plugins.resolve("tserver-auto-start"))
        Files.writeString(data.resolve("auto-start.properties"), "enabled=true\nplayers=2\ncountdownSeconds=0\n")
        val game = FakeGame().apply {
            players = listOf("host", "guest").mapIndexed { slot, id ->
                PlayerView(PlayerId(id), generation, slot, true, true, slot.toLong(), ai = false, spectator = false)
            }
        }
        val room = tserver.runtime.application.HostedGameRoom(GameSession(game.ports()), root, null)
        try {
            assertEquals(tserver.game.OperationResult.Accepted, room.open())
            assertEquals(0, game.startCalls)
            assertNull(game.controller, "native controller election happens during the first production boundary")
            assertNull(game.snapshot().lobbySettings, "legacy start must not require new lobby write facts")
            assertTrue(game.players.all { it.team == null })
            room.step()
            assertEquals(1, game.startCalls)
            assertEquals(PlayerId("host"), game.controller)
            assertEquals(EnginePhase.IN_MATCH, game.phase)
        } finally {
            room.close()
        }
        assertTrue(room.isCloseConfirmed())
    }

    @Test
    fun `bundled plugin observes host sync reservations and resumes without manual command`(@TempDir root: Path) {
        val plugins = Files.createDirectories(root.resolve("plugins"))
        val pluginJar = Path.of(AutoStartPlugin::class.java.protectionDomain.codeSource.location.toURI())
        Files.copy(pluginJar, plugins.resolve("tserver-auto-start.jar"))
        val data = Files.createDirectories(plugins.resolve("tserver-auto-start"))
        Files.writeString(data.resolve("auto-start.properties"), "enabled=true\nplayers=2\ncountdownSeconds=0\n")
        val game = FakeGame().apply {
            players = listOf("host", "guest").mapIndexed { slot, id ->
                PlayerView(PlayerId(id), generation, slot, true, true, slot.toLong(), ai = false, spectator = false)
            }
        }
        var pending = 1
        var guarded = 0
        val room = tserver.runtime.application.HostedGameRoom(GameSession(game.ports(),
            syncPendingProvider = { pending },
            startGuard = { start ->
                guarded++
                if (pending == 0) start() else tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
            }), root, null)
        try {
            assertEquals(tserver.game.OperationResult.Accepted, room.open())
            repeat(3) { room.step() }
            assertEquals(0, game.startCalls)
            assertEquals(0, guarded, "同步尚未完成时插件不应提交开局")
            pending = 0
            room.step()
            assertEquals(1, guarded)
            assertEquals(1, game.startCalls)
            assertEquals(EnginePhase.IN_MATCH, game.phase)
        } finally {
            room.close()
        }
        assertTrue(room.isCloseConfirmed())
    }

    @Test
    fun `official plugin loads starts returns and is revoked by host`(@TempDir root: Path) {
        // 直接装载实际产出的插件 jar，包括配置类和真实元数据，验证发行插件边界。
        val pluginJar = Path.of(AutoStartPlugin::class.java.protectionDomain.codeSource.location.toURI())
        assertTrue(Files.isRegularFile(pluginJar))
        Files.copy(pluginJar, root.resolve("tserver-auto-start.jar"))
        val data = Files.createDirectories(root.resolve("tserver-auto-start"))
        Files.writeString(data.resolve("auto-start.properties"), "enabled=true\nplayers=2\ncountdownSeconds=0\n")
        val game = FakeGame().apply { phase = EnginePhase.LOBBY; controller = PlayerId("host") }
        fun roster() {
            game.players = listOf("host", "guest").mapIndexed { slot, id ->
                PlayerView(PlayerId(id), game.generation, slot, true, true, slot.toLong(), ai = false, spectator = false)
            }
        }
        roster()
        val session = GameSession(game.ports())
        SessionMessages(SessionMessageTransport(session)).use { messages ->
            SessionCommands(session, messages).use { commands ->
                SessionNotifications(session, messages).use { notifications ->
                    PluginHost(root, commands, notifications = notifications).use { host ->
                        host.start()
                        assertEquals(setOf("tserver-auto-start"), host.enabledPluginIds())
                        val scope = CommandScope(session.report().sessionId, game.generation)
                        val denied = commands.dispatcher.submit("autostart off", CommandInvocation(
                            CommandSource.Player(PlayerId("guest")), scope, CommandReply { }))
                        assertEquals(CommandStatus.DENIED, denied.status)

                        fun step() {
                            val snapshot = session.snapshot()
                            notifications.observe(snapshot, emptyList())
                            commands.observePlugins(snapshot)
                            messages.drain(24)
                        }
                        step()
                        assertEquals(1, game.startCalls)
                        assertEquals(EnginePhase.IN_MATCH, game.phase)
                        step()
                        game.completeDeferredReturn()
                        roster()
                        step()
                        assertEquals(2, game.startCalls)

                        host.close()
                        game.completeDeferredReturn()
                        roster()
                        step()
                        assertEquals(2, game.startCalls, "宿主关闭后不能遗留自动开局观察者")
                    }
                }
            }
        }
    }
}
