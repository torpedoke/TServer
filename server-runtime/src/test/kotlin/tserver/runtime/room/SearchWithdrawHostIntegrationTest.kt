package tserver.runtime.room

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.EnginePhase
import tserver.plugins.extraction.room.ExtractionRoomPlugin
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.command.SessionCommands
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.notification.SessionNotifications
import tserver.runtime.plugin.PluginHost
import java.nio.file.Files
import java.nio.file.Path

/**
 * 真实插件 JAR + 真实核心命令表。
 *
 * 命令表按路径前缀判重，插件里只要出现和核心同名的命令，整份插件都会启用失败，
 * 而宿主只写一条 WARNING 日志、房间照常开——线上表现是「金币系统突然全没了」。
 * 这条测试就是为了在 CI 里把这种撞名挡住：`.status` 曾被核心占用过。
 */
class SearchWithdrawHostIntegrationTest {
    @Test
    fun `bundled plugin enables next to the core command table`(@TempDir root: Path) {
        val pluginJar = Path.of(ExtractionRoomPlugin::class.java.protectionDomain.codeSource.location.toURI())
        assertTrue(Files.isRegularFile(pluginJar), "插件 JAR 必须存在：$pluginJar")
        Files.copy(pluginJar, root.resolve("tserver-search-withdraw.jar"))
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val session = GameSession(game.ports())
        SessionMessages(SessionMessageTransport(session)).use { messages ->
            SessionCommands(session, messages).use { commands ->
                SessionNotifications(session, messages).use { notifications ->
                    PluginHost(root, commands, notifications = notifications).use { host ->
                        host.start()
                        assertEquals(
                            setOf("tserver-search-withdraw"),
                            host.enabledPluginIds(),
                            "插件未能与核心命令共存（命令名称/别名冲突会让整个插件被跳过）",
                        )
                    }
                }
            }
        }
    }
}
