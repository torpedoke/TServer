package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.*
import tserver.game.*
import tserver.runtime.command.*
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.notification.SessionNotifications
import tserver.runtime.plugin.RoomPluginResourceScope
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginHost
import example.plugin.FixturePlugin
import example.plugin.MessageFixturePlugin
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class PluginHostTest {
    @Test
    fun `current API jar receives room view and scheduler through a real lease`() {
        val directory = root.resolve("native-view")
        fixtureJar(directory, api = PluginApiLevel.CURRENT.toString(), main = example.plugin.NativeViewFixturePlugin::class.java)
        val game = game()
        val session = GameSession(game.ports())
        val native = tserver.runtime.io.PluginNativeServices()
        try {
            SessionMessages(SessionMessageTransport(session)).use { messages ->
                SessionCommands(session, messages).use { commands ->
                    SessionNotifications(session, messages).use { notifications ->
                        PluginHost(directory, commands, notifications = notifications, nativeServices = native).use { host ->
                            host.start()
                            assertEquals(setOf("fixture"), host.enabledPluginIds())
                            notifications.observe(session.snapshot(), emptyList())
                            native.drain()
                            assertEquals("fake", System.getProperty("tserver.test.view"))
                            assertEquals("fired", System.getProperty("tserver.test.timer"))
                        }
                    }
                }
            }
        } finally {
            native.close()
            native.finishClose()
            System.clearProperty("tserver.test.view")
            System.clearProperty("tserver.test.timer")
        }
    }

    @Test
    fun `required host capability blocks plugin before construction`() {
        val directory = root.resolve("missing-host-capability")
        fixtureJar(directory, hostCapabilities = "core.application.context")
        val game = game()
        val catalog = PluginCatalog.scan(directory)
        SessionCommands(GameSession(game.ports())).use { commands ->
            PluginHost(directory, commands, catalog = catalog).use { host ->
                host.start()
                assertTrue(host.enabledPluginIds().isEmpty())
                val diagnostic = catalog.diagnostics.snapshot().single { it.id == "fixture" }
                assertEquals("CAPABILITY_MISSING", diagnostic.code)
            }
        }
    }


    @Test
    fun `announcement lease restores default on disable and enable failure`() {
        for (fails in listOf(false, true)) {
            val directory = root.resolve("announcement-$fails")
            fixtureJar(directory, id = "custom-announcer", main = example.plugin.AnnouncementFixturePlugin::class.java,
                access = "broadcast")
            System.setProperty(example.plugin.AnnouncementFixturePlugin.FAIL, fails.toString())
            val game = game()
            val session = GameSession(game.ports())
            val changes = mutableListOf<Boolean>()
            try {
                SessionMessages(SessionMessageTransport(session)).use { messages ->
                    SessionCommands(session, messages).use { commands ->
                        SessionNotifications(session, messages).use { notifications ->
                            val host = PluginHost(directory, commands, notifications = notifications,
                                returnAnnouncementsChanged = {
                                    changes += it
                                    System.setProperty(example.plugin.AnnouncementFixturePlugin.MANAGED, it.toString())
                                })
                            host.start()
                            assertEquals(if (fails) emptySet<String>() else setOf("custom-announcer"), host.enabledPluginIds())
                            assertEquals(if (fails) listOf(true, false) else listOf(true), changes)
                            host.close()
                            host.close()
                            assertEquals(listOf(true, false), changes)
                            assertEquals("false", System.getProperty(example.plugin.AnnouncementFixturePlugin.DISABLE_STATE))
                        }
                    }
                }
            } finally {
                System.clearProperty(example.plugin.AnnouncementFixturePlugin.FAIL)
                System.clearProperty(example.plugin.AnnouncementFixturePlugin.MANAGED)
                System.clearProperty(example.plugin.AnnouncementFixturePlugin.DISABLE_STATE)
            }
        }
    }

    @Test
    fun `announcement takeover requires broadcast permission and event service`() {
        for (events in listOf(false, true)) {
            val directory = root.resolve("no-announcement-grant-$events")
            fixtureJar(directory, main = example.plugin.AnnouncementFixturePlugin::class.java)
            val session = GameSession(game().ports())
            val changes = mutableListOf<Boolean>()
            SessionMessages(SessionMessageTransport(session)).use { messages ->
                SessionCommands(session, messages).use { commands ->
                    SessionNotifications(session, messages).use { notifications ->
                        PluginHost(directory, commands, notifications = notifications.takeIf { events },
                            returnAnnouncementsChanged = { changes += it }).use { host ->
                            host.start()
                            assertTrue(host.enabledPluginIds().isEmpty())
                            assertTrue(changes.isEmpty())
                        }
                    }
                }
            }
        }
    }

    @TempDir lateinit var root: Path
    private fun fixtureJar(
        directory: Path,
        file: String = "plugin.jar",
        id: String = "fixture",
        api: String = PluginApiLevel.CURRENT.toString(),
        main: Class<*> = FixturePlugin::class.java,
        access: String? = null,
        hostCapabilities: String? = null,
    ) {
        Files.createDirectories(directory)
        JarOutputStream(Files.newOutputStream(directory.resolve(file))).use { jar ->
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            val properties = buildString {
                append("id=$id\nname=Fixture\nversion=1\nauthor=Someone\napi-version=$api\nmain=${main.name}\n")
                if (access != null) append("message-access=$access\n")
                if (hostCapabilities != null) append("host-capabilities.required=$hostCapabilities\n")
            }
            jar.write(properties.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            classFiles(main).forEach { path ->
                jar.putNextEntry(JarEntry("example/plugin/${path.fileName}"))
                Files.copy(path, jar)
                jar.closeEntry()
            }
        }
    }
    /** 插件被独立加载器加载，测试 jar 必须包含入口及其 lambda/inner 类。 */
    private fun classFiles(main: Class<*>): List<Path> {
        val resource = requireNotNull(main.classLoader.getResource(main.name.replace('.', '/') + ".class"))
        val file = Path.of(resource.toURI())
        val directory = file.parent
        if (!Files.isDirectory(directory)) return listOf(file)
        return Files.list(directory).use { files ->
            files.filter {
                it.fileName.toString().startsWith(main.simpleName) && it.fileName.toString().endsWith(".class")
            }.toList()
        }
    }
    private fun game() = FakeGame().apply {
        phase = EnginePhase.IN_MATCH
        controller = PlayerId("host")
        players = listOf("host", "guest").mapIndexed { slot, name ->
            PlayerView(PlayerId(name), generation, slot, true, true, slot.toLong(), name = name)
        }
    }
    private fun invocation(game: FakeGame, replies: MutableList<CommandMessage>, player: String? = null) =
        CommandInvocation(player?.let { CommandSource.Player(PlayerId(it)) } ?: CommandSource.Console,
            CommandScope(game.report().sessionId, game.generation), CommandReply { replies += it })

    private fun registrationScopeOf(host: PluginHost): RoomPluginResourceScope {
        val engineField = PluginHost::class.java.getDeclaredField("engine")
        engineField.isAccessible = true
        val engine = requireNotNull(engineField.get(host))
        val loadedField = engine.javaClass.getDeclaredField("loaded")
        loadedField.isAccessible = true
        val lease = requireNotNull((loadedField.get(engine) as List<*>).single())
        val scopeField = lease.javaClass.getDeclaredField("resources")
        scopeField.isAccessible = true
        return scopeField.get(lease) as RoomPluginResourceScope
    }

    @Test
    fun `ordinary jar commands aliases permissions phases and completion use runtime`() {
        listOf("return", "return 0", "return 0s", "return 5s", "returnRoom", "回房", "返回战役室").forEachIndexed { index, text ->
            val directory = root.resolve("case-$index")
            fixtureJar(directory)
            val game = game()
            val session = GameSession(game.ports())
            SessionCommands(session).use { commands ->
                PluginHost(directory, commands).use { host ->
                    host.start()
                    val replies = mutableListOf<CommandMessage>()
                    assertEquals(CommandStatus.DENIED, commands.dispatcher.submit(text, invocation(game, replies, "guest")).status)
                    assertEquals(CommandStatus.INVALID_ARGUMENT, commands.dispatcher.submit("return wrong", invocation(game, replies)).status)
                    assertEquals(CommandStatus.ACCEPTED, commands.dispatcher.submit(text, invocation(game, replies, "host")).status)
                    commands.dispatcher.drain()
                    assertEquals(EnginePhase.LOBBY, game.phase)
                    assertEquals(if (text in setOf("return 0", "return 0s")) 0 else 5, game.lastReturnDelay)
                    assertEquals(SessionEndState.COMPLETED, session.lifecycleStatus()!!.state)
                    assertEquals("ACCEPTED", replies.last().text)
                    assertEquals(CommandStatus.DENIED, commands.dispatcher.submit(text, invocation(game, replies, "host")).status)
                    assertTrue(replies.last().text.contains("对局内"))
                    commands.dispatcher.submit("help", invocation(game, replies))
                    commands.dispatcher.drain()
                    assertFalse(replies.last().text.lines().any { it.startsWith("return ") })
                }
            }
        }
    }

    @Test
    fun `unload invalidates queued plugin commands`() {
        fixtureJar(root)
        val game = game()
        SessionCommands(GameSession(game.ports())).use { commands ->
            val host = PluginHost(root, commands)
            host.start()
            val replies = mutableListOf<CommandMessage>()
            commands.dispatcher.submit("return", invocation(game, replies))
            host.close()
            commands.dispatcher.drain()
            assertEquals(CommandStatus.STALE, replies.last().status)
            assertEquals(EnginePhase.IN_MATCH, game.phase)
            assertEquals(CommandStatus.UNKNOWN_COMMAND, commands.dispatcher.submit("return", invocation(game, replies)).status)
        }
    }

    @Test
    fun `cleanup failure keeps room plugin retryable and closes its loader after recovery`() {
        fixtureJar(root)
        val game = game()
        var attempts = 0
        SessionCommands(GameSession(game.ports())).use { commands ->
            val host = PluginHost(root, commands)
            host.start()
            // 注入一个首次关闭失败、之后可恢复的注册，验证宿主不会清空失败租约。
            registrationScopeOf(host).own(AutoCloseable {
                attempts += 1
                if (attempts == 1) throw IllegalStateException("测试注册首次关闭失败")
            })

            assertThrows(IllegalStateException::class.java) { host.close() }
            assertEquals(1, attempts)
            assertTrue(host.enabledPluginIds().isEmpty())

            host.close()
            assertEquals(2, attempts)
            assertTrue(host.enabledPluginIds().isEmpty())
            // 类加载器已释放，Windows 上可以删除插件 jar。
            assertTrue(Files.deleteIfExists(root.resolve("plugin.jar")))
        }
    }

    @Test
    fun `disabled duplicate incompatible and partially failed plugins leave no commands`() {
        for (case in listOf("disabled", "duplicate", "incompatible", "partial")) {
            val directory = root.resolve(case)
            fixtureJar(directory, api = if (case == "incompatible") "99" else PluginApiLevel.CURRENT.toString())
            if (case == "duplicate") fixtureJar(directory, file = "copy.jar")
            if (case == "partial") System.setProperty("tserver.test.failPlugin", "true")
            val game = game()
            try {
                SessionCommands(GameSession(game.ports())).use { commands ->
                    PluginHost(directory, commands, if (case == "disabled") setOf("fixture") else emptySet()).use { host ->
                        host.start()
                        assertEquals(CommandStatus.UNKNOWN_COMMAND,
                            commands.dispatcher.submit("return", invocation(game, mutableListOf())).status)
                    }
                }
            } finally { System.clearProperty("tserver.test.failPlugin") }
        }
    }

    @Test
    fun `plugin integer argument types validate before the handler runs`() {
        val game = game()
        SessionCommands(GameSession(game.ports())).use { commands ->
            val executed = mutableListOf<String>()
            commands.pluginCommands("types") { true }.register(PluginCommand(
                "count", "count", CommandAccess.EVERYONE, setOf(RoomPhase.IN_MATCH),
                arguments = listOf(
                    TextArgument("index", type = TextArgumentType.NON_NEGATIVE_INTEGER),
                    TextArgument("page", optional = true, defaultValue = "1", type = TextArgumentType.POSITIVE_INTEGER),
                ),
            )) { call ->
                executed += "${call.argument("index")}/${call.argument("page")}"
                CommandResponse(ReplyStatus.SUCCESS, "ok")
            }
            val replies = mutableListOf<CommandMessage>()
            fun execute(text: String): CommandStatus {
                replies.clear()
                commands.dispatcher.submit(text, invocation(game, replies))
                commands.dispatcher.drain()
                return replies.single().status
            }
            assertEquals(CommandStatus.SUCCESS, execute("count 0"))
            assertEquals(CommandStatus.SUCCESS, execute("count 7 2"))
            assertEquals(CommandStatus.INVALID_ARGUMENT, execute("count -1"))
            assertEquals(CommandStatus.INVALID_ARGUMENT, execute("count 1 0"))
            assertEquals(CommandStatus.INVALID_ARGUMENT, execute("count x"))
            assertEquals(listOf("0/1", "7/2"), executed)
        }
    }

    @Test
    fun `room action does not inherit console authority from plugin or survive handler lifetime`() {
        val game = game()
        val session = GameSession(game.ports(), allowControllerReturn = false)
        SessionCommands(session).use { commands ->
            var retained: RoomActions? = null
            commands.pluginCommands("test") { true }.register(PluginCommand("probe", "probe", CommandAccess.EVERYONE,
                setOf(RoomPhase.IN_MATCH))) { call ->
                retained = call.room
                CommandResponse(ReplyStatus.SUCCESS, call.room.requestReturnToLobby().name)
            }
            val replies = mutableListOf<CommandMessage>()
            commands.dispatcher.submit("probe", invocation(game, replies, "host"))
            commands.dispatcher.drain()
            assertEquals("NOT_ALLOWED", replies.last().text)
            assertEquals(EnginePhase.IN_MATCH, game.phase)
            assertEquals(RoomReturnResult.STALE, retained!!.requestReturnToLobby())
        }
    }

    private fun clearMessageProperties() {
        listOf(
            MessageFixturePlugin.EVENT_COUNT,
            MessageFixturePlugin.LAST_EVENT,
            MessageFixturePlugin.MESSAGE_RESULT,
            MessageFixturePlugin.MESSAGE_REPORT,
            MessageFixturePlugin.FAIL,
        ).forEach(System::clearProperty)
    }

    private fun withMessageHost(
        directory: Path,
        block: (PluginHost, SessionNotifications, SessionMessages, FakeGame) -> Unit,
    ) {
        val game = game()
        val session = GameSession(game.ports())
        val messages = SessionMessages(SessionMessageTransport(session))
        val notifications = SessionNotifications(session, messages)
        SessionCommands(session, messages).use { commands ->
            PluginHost(directory, commands, notifications = notifications).use { host ->
                block(host, notifications, messages, game)
            }
        }
        notifications.close()
    }

    @Test
    fun `message plugin loses queued messages and subscriptions when unloaded`() {
        clearMessageProperties()
        try {
            fixtureJar(root, main = MessageFixturePlugin::class.java, access = "broadcast")
            withMessageHost(root) { host, notifications, messages, game ->
                host.start()
                assertEquals(setOf("fixture"), host.enabledPluginIds())
                assertEquals("ACCEPTED/1", System.getProperty(MessageFixturePlugin.MESSAGE_RESULT))
                notifications.observe(game.snapshot(), emptyList())
                val delivered = requireNotNull(System.getProperty(MessageFixturePlugin.EVENT_COUNT)).toInt()
                assertTrue(delivered >= 1)

                host.close()
                game.messageInstanceId = "reconnected"
                notifications.observe(game.snapshot(), emptyList())
                assertEquals(delivered.toString(), System.getProperty(MessageFixturePlugin.EVENT_COUNT))
                assertTrue(host.enabledPluginIds().isEmpty())
                assertEquals(0, messages.drain())
                assertEquals("REJECTED/OWNER_CLOSED", System.getProperty(MessageFixturePlugin.MESSAGE_REPORT))
            }
        } finally {
            clearMessageProperties()
        }
    }

    @Test
    fun `plugin assertion during enable rolls back queued messages and listeners`() {
        clearMessageProperties()
        System.setProperty(MessageFixturePlugin.FAIL, "assertion")
        try {
            fixtureJar(root, main = MessageFixturePlugin::class.java, access = "broadcast")
            withMessageHost(root) { host, notifications, messages, game ->
                assertDoesNotThrow { host.start() }
                assertTrue(host.enabledPluginIds().isEmpty())
                assertEquals("ACCEPTED/1", System.getProperty(MessageFixturePlugin.MESSAGE_RESULT))
                assertEquals(0, messages.drain())
                assertEquals("REJECTED/OWNER_CLOSED", System.getProperty(MessageFixturePlugin.MESSAGE_REPORT))
                notifications.observe(game.snapshot(), emptyList())
                assertEquals("0", System.getProperty(MessageFixturePlugin.EVENT_COUNT))
            }
        } finally {
            clearMessageProperties()
        }
    }

    @Test
    fun `missing access is denied while unknown metadata and enable failure leave nothing`() {
        clearMessageProperties()
        try {
            fixtureJar(root.resolve("denied"), main = MessageFixturePlugin::class.java)
            withMessageHost(root.resolve("denied")) { host, _, _, _ ->
                host.start()
                assertEquals(setOf("fixture"), host.enabledPluginIds())
                assertEquals("REJECTED/DENIED", System.getProperty(MessageFixturePlugin.MESSAGE_RESULT))
            }
        } finally {
            clearMessageProperties()
        }

        try {
            fixtureJar(root.resolve("unknown"), main = MessageFixturePlugin::class.java, access = "admin")
            withMessageHost(root.resolve("unknown")) { host, _, _, _ ->
                host.start()
                assertTrue(host.enabledPluginIds().isEmpty())
                assertNull(System.getProperty(MessageFixturePlugin.MESSAGE_RESULT))
            }
        } finally {
            clearMessageProperties()
        }

        System.setProperty(MessageFixturePlugin.FAIL, "true")
        try {
            fixtureJar(root.resolve("failure"), main = MessageFixturePlugin::class.java, access = "broadcast")
            withMessageHost(root.resolve("failure")) { host, notifications, messages, game ->
                host.start()
                assertTrue(host.enabledPluginIds().isEmpty())
                assertEquals("ACCEPTED/1", System.getProperty(MessageFixturePlugin.MESSAGE_RESULT))
                assertEquals(0, messages.drain())
                assertEquals("REJECTED/OWNER_CLOSED", System.getProperty(MessageFixturePlugin.MESSAGE_REPORT))
                notifications.observe(game.snapshot(), emptyList())
                assertEquals("0", System.getProperty(MessageFixturePlugin.EVENT_COUNT))
            }
        } finally {
            clearMessageProperties()
        }
    }
}
