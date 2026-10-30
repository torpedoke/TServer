package tserver.runtime.room

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import tserver.game.*
import tserver.runtime.MatchOutcomePolicy
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.io.PluginIoRuntime
import tserver.runtime.io.PluginNativeServices
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.ExtractionConfig
import java.util.jar.JarFile
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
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
import tserver.runtime.plugin.PluginCatalog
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
    fun `real room step gives already observed victory priority over deadline`(@TempDir root: Path) {
        withRoom(root) { fixture ->
            fixture.start()
            fixture.now = TimeUnit.MINUTES.toNanos(1)
            fixture.victory()
            fixture.step()
            fixture.step()
            assertEquals(0L, fixture.store.account("alpha")?.pending)
            assertEquals(2L, fixture.store.account("beta")?.pending)
            assertEquals(1, fixture.store.account("beta")?.winsInRank)
            assertEquals(1, fixture.game.unitCountQueries.size)
            assertEquals(1, fixture.game.returnCalls)
        }
    }

    @Test
    fun `real room step ignores next step victory after time limit`(@TempDir root: Path) {
        withRoom(root) { fixture ->
            fixture.start()
            fixture.now = TimeUnit.MINUTES.toNanos(1)
            fixture.step()
            fixture.victory()
            repeat(3) { fixture.step() }
            fixture.assertTimeLimit()
        }
    }

    @Test
    fun `real plugin settles and returns despite persistent missing or throwing message samples`(@TempDir root: Path) {
        for (throws in listOf(false, true)) withRoom(root.resolve("throws-$throws")) { fixture ->
            fixture.start()
            fixture.throwMessages = throws
            fixture.messageSamplesLeft = 0
            fixture.now = TimeUnit.MINUTES.toNanos(1)
            repeat(3) { assertDoesNotThrow { fixture.step() } }
            fixture.assertTimeLimit()
        }
    }

    @Test
    fun `message failure immediately after match started does not remove the deadline`(@TempDir root: Path) {
        withRoom(root) { fixture ->
            fixture.messageSamplesLeft = 1 // MatchStarted can be emitted; automation cannot sample messages again.
            fixture.start()
            fixture.now = TimeUnit.MINUTES.toNanos(1)
            repeat(3) { fixture.step() }
            fixture.assertTimeLimit()
        }
    }

    private inline fun withRoom(root: Path, action: (RoomFixture) -> Unit) {
        val fixture = RoomFixture(root)
        try { action(fixture) } finally { fixture.close() }
    }

    private class RoomFixture(val root: Path) : AutoCloseable {
        val game = FakeGame().apply { deferReturn = true }
        var messageSamplesLeft = Int.MAX_VALUE
        var throwMessages = false
        var now: Long = 0
            set(value) { field = value; System.setProperty("tserver.test.extraction.clock", value.toString()) }
        val native = PluginNativeServices(runtime = PluginIoRuntime(nanoTime = { now }))
        val store: AccountStore
        val room: HostedGameRoom

        init {
            now = 0
            val data = root.resolve("plugins/tserver-search-withdraw")
            val shared = ExtractionConfig.sharedDirectory(data)
            Files.createDirectories(shared)
            Files.writeString(shared.resolve("search-withdraw.properties"), """
                startingCoins=10
                defaultSpend=0
                mineRewardCoins=1
                extractorTypes=extractorT1
                passwordIterations=1000
                matchMinutes=1
                warnMinutes=
                countdownSeconds=0
                returnDelaySeconds=0
            """.trimIndent() + "\n")
            store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test.integration")))
            for ((slot, name) in listOf("Alpha", "Beta").withIndex()) {
                store.ensurePlayer("uuid-$name", name)
                store.setSpend(name.lowercase(), 0)
            }
            game.players = listOf("Alpha", "Beta").mapIndexed { slot, name ->
                PlayerView(PlayerId(name.lowercase()), game.generation, slot, true, true, slot.toLong(),
                    name = name, team = LobbyTeam.Fixed(slot), ai = false, spectator = false,
                    participantId = MatchParticipantId("participant-$slot"), clientFingerprint = "uuid-$name",
                    matchState = PlayerMatchState(false, false, false, sampledTick = 4))
            }
            game.unitCount = {
                val report = game.report()
                UnitCountResult.Available(UnitCountSnapshot(GameplayContext(report.sessionId, report.generation, report.epoch),
                    4, listOf(UnitCount(0, "extractorT1", 1), UnitCount(1, "extractorT1", 2))))
            }
            val control = object : RoomControl by game {
                override fun messageSnapshot(): MessageRoomSnapshot? {
                    if (messageSamplesLeft > 0) { messageSamplesLeft--; return game.messageSnapshot() }
                    if (throwMessages) error("injected message failure")
                    return null
                }
            }
            installTestPlugin(root.resolve("plugins"))
            room = HostedGameRoom(GameSession(game.ports().copy(room = control), outcomePolicy = MatchOutcomePolicy.STANDARD_ELIMINATION),
                root, null, nativeServices = native, requiredPlugins = setOf("tserver-search-withdraw"))
            assertEquals(OperationResult.Accepted, room.open())
            room.step()
        }

        fun start() {
            assertEquals(OperationResult.Accepted, game.startMatch())
            step()
        }
        fun step() { native.drain(); room.step() }
        fun victory() {
            game.players = game.players.map { it.copy(matchState = PlayerMatchState(
                victory = it.slot == 1, defeatedByTech = it.slot == 0, wipedOut = it.slot == 0, sampledTick = 5)) }
        }
        fun assertTimeLimit() {
            assertEquals(1L, store.account("alpha")?.pending)
            assertEquals(2L, store.account("beta")?.pending)
            assertEquals(0, store.account("alpha")?.winsInRank)
            assertEquals(0, store.account("beta")?.winsInRank)
            assertEquals(1, game.unitCountQueries.size)
            assertEquals(1, game.returnCalls)
        }
        override fun close() {
            try { room.close() } finally {
                native.close()
                native.finishClose()
                System.clearProperty("tserver.test.extraction.clock")
            }
        }
    }

    companion object {
        private fun installTestPlugin(directory: Path) {
            Files.createDirectories(directory)
            val source = Path.of(ExtractionRoomPlugin::class.java.protectionDomain.codeSource.location.toURI())
            val wrapper = example.plugin.ControlledExtractionFixturePlugin::class.java
            JarOutputStream(Files.newOutputStream(directory.resolve("extraction-test.jar"))).use { out ->
                JarFile(source.toFile()).use { jar ->
                    jar.entries().asSequence().filter { it.name != "tserver-plugin.properties" }.forEach { entry ->
                        out.putNextEntry(JarEntry(entry.name))
                        if (!entry.isDirectory) jar.getInputStream(entry).use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
                out.putNextEntry(JarEntry("tserver-plugin.properties"))
                out.write(("id=tserver-search-withdraw\nname=Extraction Test\nversion=1\nauthor=Test\n" +
                    "api-version=3\nmain=${wrapper.name}\nmessage-access=direct,broadcast\n").toByteArray(Charsets.UTF_8))
                out.closeEntry()
                val file = Path.of(requireNotNull(wrapper.classLoader.getResource(wrapper.name.replace('.', '/') + ".class")).toURI())
                Files.list(file.parent).use { files ->
                    files.filter { it.fileName.toString().startsWith(wrapper.simpleName) && it.toString().endsWith(".class") }.forEach {
                        out.putNextEntry(JarEntry("example/plugin/${it.fileName}"))
                        Files.copy(it, out)
                        out.closeEntry()
                    }
                }
            }
        }
    }

    @Test
    fun `optional plugin enables next to the core command table when its mod is enabled`(@TempDir root: Path) {
        val pluginJar = Path.of(ExtractionRoomPlugin::class.java.protectionDomain.codeSource.location.toURI())
        assertTrue(Files.isRegularFile(pluginJar), "插件 JAR 必须存在：$pluginJar")
        Files.copy(pluginJar, root.resolve("tserver-search-withdraw.jar"))
        val catalog = PluginCatalog.scan(root, enabledMods = setOf("tserver-search-withdraw"))
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val session = GameSession(game.ports())
        SessionMessages(SessionMessageTransport(session)).use { messages ->
            SessionCommands(session, messages).use { commands ->
                SessionNotifications(session, messages).use { notifications ->
                    PluginHost(root, commands, notifications = notifications, catalog = catalog).use { host ->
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
