package tserver.runtime.notification

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.*
import tserver.plugins.messages.RoomMessagesPlugin
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.command.SessionCommands
import tserver.runtime.message.MessageLimits
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.plugin.PluginHost
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** 实际默认插件经独立加载器运行，覆盖事件、授权、模板和发送队列之间的接线。 */
class MessageFlowIntegrationTest {
    @TempDir lateinit var directory: Path

    private fun installPlugin() {
        val source = Path.of(RoomMessagesPlugin::class.java.protectionDomain.codeSource.location.toURI())
        val destination = directory.resolve("room-messages.jar")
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
                requireNotNull(RoomMessagesPlugin::class.java.getResourceAsStream("/tserver-plugin.properties"))
                    .use { it.copyTo(jar) }
                jar.closeEntry()
            }
        }
        val data = directory.resolve("tserver-room-messages")
        Files.createDirectories(data)
        Files.writeString(data.resolve("messages.properties"), """
            join.announcement.text=PUBLIC:{name}
            welcome.personal.text=PRIVATE:{name}
            welcome.rules.enabled=false
            welcome.start.label=开始规则
            welcome.start.text=READY:{name}
            welcome.support.enabled=false
            match.started.text=START:{number}
            return.completed.text=RETURNED
        """.trimIndent(), Charsets.UTF_8)
    }

    private fun game() = FakeGame().apply {
        phase = EnginePhase.LOBBY
        generation = MatchGeneration(0)
        controller = PlayerId("A")
        players = listOf(player("A", 0, generation))
    }

    private fun player(name: String, slot: Int, generation: MatchGeneration) =
        PlayerView(PlayerId(name), generation, slot, true, true, slot.toLong(), name = name,
            team = LobbyTeam.Fixed(slot))

    private fun FakeGame.syncGeneration() {
        players = players.map { it.copy(generation = generation) }
    }

    private fun withHost(game: FakeGame, changed: (Boolean) -> Unit = {}, block: (GameSession, SessionNotifications, SessionMessages, PluginHost) -> Unit) {
        val session = GameSession(game.ports())
        // 本测试验证流转/隔离；突发限流由独立队列测试验证，不用墙钟 sleep 降低测试确定性。
        SessionMessages(SessionMessageTransport(session), MessageLimits(requestsPerSecond = 100)).use { messages ->
            SessionCommands(session, messages).use { commands ->
                SessionNotifications(session, messages).use { notifications ->
                    PluginHost(directory, commands, notifications = notifications, returnAnnouncementsChanged = changed).use { host ->
                        host.start()
                        block(session, notifications, messages, host)
                    }
                }
            }
        }
    }

    @Test
    fun `real plugin separates public and private welcome and preserves connections through three returns`() {
        installPlugin()
        val game = game()
        val claims = mutableListOf<Boolean>()
        withHost(game, { claims += it }) { session, notifications, messages, host ->
            assertTrue("tserver-room-messages" in host.enabledPluginIds())
            assertEquals(listOf(true), claims)
            notifications.observe(session.snapshot(), emptyList())
            messages.drain(100)
            game.messageFrames.clear()

            game.players += player("B", 1, game.generation)
            notifications.observe(session.snapshot(), emptyList())
            messages.drain(100)
            assertEquals(setOf("A", "B"), game.messageFrames.filter { it.second.text == "PUBLIC:B" }
                .map { it.first.player.value }.toSet())
            assertEquals(listOf("B"), game.messageFrames.filter { it.second.text == "PRIVATE:B" }
                .map { it.first.player.value })
            // 发送者标签跟着消息一起到引擎：默认 SERVER，配置改名后就是配置的名字。
            assertEquals(
                listOf(
                    "SERVER" to "PRIVATE:B",
                    "开始规则" to "READY:B",
                    "SERVER" to "PUBLIC:B",
                ),
                game.messageFrames.filter { it.first.player == PlayerId("B") }
                    .map { frame ->
                        (frame.second.appearance as MessageAppearance.ServerLabel).label to frame.second.text
                    },
            )
            game.messageFrames.clear()

            for (number in 1L..3L) {
                game.phase = EnginePhase.IN_MATCH
                game.generation = MatchGeneration(game.generation.value + 1)
                game.syncGeneration()
                repeat(2) { notifications.observe(session.snapshot(), emptyList()) }
                messages.drain(100)
                assertEquals(2, game.messageFrames.count { it.second.text == "START:$number" })
                assertFalse(game.messageFrames.any { it.second.text.startsWith("PRIVATE:") || it.second.text.startsWith("PUBLIC:") })
                game.messageFrames.clear()

                assertEquals(OperationResult.Accepted, session.returnToLobby(0))
                game.syncGeneration()
                repeat(2) { notifications.observe(session.snapshot(), emptyList()) }
                messages.drain(100)
                assertEquals(listOf("RETURNED", "RETURNED"), game.messageFrames.map { it.second.text })
                assertEquals(setOf("A", "B"), game.messageFrames.map { it.first.player.value }.toSet())
                game.messageFrames.clear()
            }
            assertEquals(6, game.generation.value)
        }
        assertEquals(listOf(true, false), claims)
    }

    @Test
    fun `opening a match discards queued lobby welcome from the real plugin`() {
        installPlugin()
        val game = game()
        withHost(game) { session, notifications, messages, _ ->
            notifications.observe(session.snapshot(), emptyList())
            game.phase = EnginePhase.IN_MATCH
            game.generation = MatchGeneration(1)
            game.syncGeneration()
            notifications.observe(session.snapshot(), emptyList())
            messages.drain(100)
            assertEquals(listOf("START:1"), game.messageFrames.map { it.second.text })
        }
    }

    @Test
    fun `invalid mandatory template prevents actual plugin from being selected as the announcement provider`() {
        installPlugin()
        Files.writeString(directory.resolve("tserver-room-messages/messages.properties"),
            "return.completed.text=\n", Charsets.UTF_8)
        val game = game()
        val claims = mutableListOf<Boolean>()
        withHost(game, { claims += it }) { session, notifications, messages, host ->
            assertFalse("tserver-room-messages" in host.enabledPluginIds())
            assertTrue(claims.isEmpty())
            notifications.observe(session.snapshot(), emptyList())
            messages.drain(100)
            assertTrue(game.messageFrames.isEmpty())
        }
    }
}
