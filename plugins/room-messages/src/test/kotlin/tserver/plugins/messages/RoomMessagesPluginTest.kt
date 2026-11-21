package tserver.plugins.messages

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.MessageColor
import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.PluginCommand
import tserver.api.PluginCommandHandler
import tserver.api.PluginCommands
import tserver.api.PluginContext
import tserver.api.PluginEvents
import tserver.api.PluginMessageFailure
import tserver.api.PluginMessageReport
import tserver.api.PluginMessageStatus
import tserver.api.PluginMessageSubmission
import tserver.api.PluginMessages
import tserver.api.Registration
import tserver.api.ResultParticipant
import tserver.api.RoomEvent
import tserver.api.RoomEventListener
import tserver.api.RoomMember
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.api.RoomResultSource
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * 用 API 替身验证默认消息插件：收件人隔离、阶段行为、模板一次替换、坏配置回退、scope 与停用登记。
 * 不启动 runtime、不连接引擎，也不覆盖宿主的队列、限流和分段实现。
 */
class RoomMessagesPluginTest {
    @Test
    fun `first enable writes utf8 defaults and restart reads the edited file`(@TempDir dir: Path) {
        val first = start(dir)
        val file = dir.resolve("messages.properties")
        assertTrue(Files.isRegularFile(file))
        val config = Files.readString(file, StandardCharsets.UTF_8)
        assertTrue(config.contains("welcome.personal.text="))
        assertTrue(config.contains("welcome.start.label=SERVER"))
        assertTrue(config.contains("welcome.support.text=技术支持："))
        assertTrue(config.contains("server.name=TServer"))
        assertTrue(config.contains("return.completed.text="))
        assertTrue(config.contains("join.announcement.enabled=true"))
        first.plugin.onDisable()
        assertTrue(first.context.bus.closed)

        Files.writeString(
            file,
            """
                welcome.personal.enabled=true
                welcome.personal.text=自定义欢迎 {name}
                welcome.rules.enabled=false
                welcome.start.enabled=false
                welcome.support.enabled=false
            """.trimIndent() + "\n",
            StandardCharsets.UTF_8,
        )
        val second = start(dir)
        second.fire(RoomEvent.PlayerJoined(scope(), member("小明")))
        assertEquals(listOf("自定义欢迎 小明"), second.outbox.directTexts())
    }

    @Test
    fun `the preset sends the whole welcome as one private message`(@TempDir dir: Path) {
        val running = start(dir)
        val lobby = scope(RoomPhase.LOBBY)
        val joined = member("小明")

        running.fire(RoomEvent.PlayerJoined(lobby, joined))

        val announcement = running.outbox.roomMessages.single()
        assertEquals("小明 加入了房间。", announcement.text)
        assertEquals(MessageColor.GREEN, announcement.color)
        assertEquals("SERVER", announcement.senderLabel)
        assertEquals(lobby, announcement.scope)

        // 预设只用一个发送名，段落名写在正文里：一次进房是一条私信加一条全房公告。
        assertEquals(
            listOf(
                "SERVER" to listOf(
                    "欢迎 小明 加入 TServer。",
                    "开始规则：准备就绪后，房主可以开始对局。",
                    "基本规则：公平游戏，请勿刷屏或恶意退出。",
                    "技术支持：此服以 TServer 框架开发，由 TKZH 提供技术支持。",
                ),
            ),
            running.outbox.directMessages.map { it.second.senderLabel to it.second.text.lines() },
        )
        assertTrue(running.outbox.directMessages.all { it.first == joined.target })
        assertTrue(running.outbox.directMessages.all { it.second.scope == lobby })
        assertTrue(running.outbox.directMessages.all { it.second.color == MessageColor.DEFAULT })
    }

    @Test
    fun `renaming one welcome label moves just that line into its own message`(@TempDir dir: Path) {
        val running = startWith(dir, "welcome.support.label=技术支持\n")

        running.fire(RoomEvent.PlayerJoined(scope(), member("小明")))

        // 分段是可选项：改一个 label 只把那一行拆出去，其余同标签行仍合成一条。
        assertEquals(
            listOf(
                "SERVER" to listOf(
                    "欢迎 小明 加入 TServer。",
                    "开始规则：准备就绪后，房主可以开始对局。",
                    "基本规则：公平游戏，请勿刷屏或恶意退出。",
                ),
                "技术支持" to listOf(
                    "技术支持：此服以 TServer 框架开发，由 TKZH 提供技术支持。",
                ),
            ),
            running.outbox.directMessages.map { it.second.senderLabel to it.second.text.lines() },
        )
    }

    @Test
    fun `welcome labels and server names come from the config`(@TempDir dir: Path) {
        val running = startWith(
            dir,
            """
                server.name=鱼雷的战役室
                server.provider=邻居老王
                welcome.personal.label=公告
                welcome.start.label=怎么开始
                welcome.start.text={server} 由房主带队，准备好就开局。
                welcome.rules.enabled=false
                welcome.notice.enabled=true
                welcome.notice.text=今天打
                welcome.notice.label=公告
                welcome.support.enabled=false
            """.trimIndent(),
        )

        running.fire(RoomEvent.PlayerJoined(scope(), member("小明")))

        // 标签从配置取，{server} 也一样替换；同名标签只合并相邻段，中间换了名字就另起一条。
        assertEquals(
            listOf(
                "公告" to "欢迎 小明 加入 鱼雷的战役室。",
                "怎么开始" to "鱼雷的战役室 由房主带队，准备好就开局。",
                "公告" to "今天打",
            ),
            running.outbox.directMessages.map { it.second.senderLabel to it.second.text },
        )
    }

    @Test
    fun `same label merges adjacent parts while a new label starts a new message`(@TempDir dir: Path) {
        val running = startWith(
            dir,
            """
                welcome.personal.label=规则
                welcome.personal.text=第一行\n第二行
                welcome.start.label=规则
                welcome.start.text=第三条
                welcome.rules.label=提示
                welcome.rules.text=第四条
                welcome.support.enabled=false
            """.trimIndent(),
        )

        running.fire(RoomEvent.PlayerJoined(scope(), member("小明")))

        // 相邻同标签合成一条；标签一变就另起一条，未启用项不占任何额度。
        assertEquals(
            listOf(
                "规则" to listOf("第一行", "第二行", "第三条"),
                "提示" to listOf("第四条"),
            ),
            running.outbox.directMessages.map { it.second.senderLabel to it.second.text.lines() },
        )
    }

    @Test
    fun `in-match join sends a short personal notice and never the lobby welcome`(@TempDir dir: Path) {
        val running = start(dir)
        val match = scope(RoomPhase.IN_MATCH)

        running.fire(RoomEvent.PlayerJoined(match, member("小红")))

        assertTrue(running.outbox.roomMessages.isEmpty(), "公开接入通知默认关闭")
        val notice = running.outbox.directMessages.single()
        assertEquals("你已接入进行中的对局。", notice.second.text)
        assertEquals(match, notice.second.scope)
        assertFalse(notice.second.text.contains("欢迎"))
    }

    @Test
    fun `opted-in public in-match notice is short and separate from the direct notice`(@TempDir dir: Path) {
        val running = startWith(dir, "match.joined.public.enabled=true\n")
        val match = scope(RoomPhase.IN_MATCH)

        running.fire(RoomEvent.PlayerJoined(match, member("小红")))

        assertEquals("小红 接入了进行中的对局。", running.outbox.roomMessages.single().text)
        assertEquals(1, running.outbox.directMessages.size)
    }

    @Test
    fun `return lifecycle announces countdown completion and failure without re-welcome`(@TempDir dir: Path) {
        val running = start(dir)
        val match = scope(RoomPhase.IN_MATCH)

        running.fire(RoomEvent.ReturnStarted(match, operationId = 1, delaySeconds = 5))
        running.fire(RoomEvent.ReturnStarted(match, operationId = 2, delaySeconds = 0))
        running.fire(RoomEvent.ReturnedToLobby(match, operationId = 1))
        running.fire(RoomEvent.ReturnFailed(match, operationId = 3, reason = tserver.api.RoomReturnFailure.REJECTED))
        running.fire(RoomEvent.ReturnStarted(match, operationId = 1, delaySeconds = 5))

        assertEquals(
            listOf(
                "房主/管理员请求返厅，5 秒后返回战役室。",
                "房主/管理员请求返厅，立即返回战役室。",
                "已返回战役室，可以准备下一局。",
                "返回战役室失败：引擎拒绝了本次返厅请求。",
            ),
            running.outbox.roomMessages.map { it.text },
        )
        assertTrue(running.outbox.directMessages.isEmpty(), "返厅不能补发欢迎")
        assertTrue(running.outbox.roomMessages.all { it.scope == match })
    }

    @Test
    fun `invalid labels and undeclared variables fail enable instead of dropping the message later`(
        @TempDir dir: Path,
    ) {
        // 宿主会用同一规则把非法标签的整条消息判 INVALID_CONTENT，所以启用阶段就必须报错。
        val cases = listOf(
            "welcome.start.label=\n" to "welcome.start.label",
            "welcome.rules.label=" + "字".repeat(65) + "\n" to "welcome.rules.label",
            "server.name=\n" to "server.name",
            "welcome.support.text=第 {number} 局由 {provider} 支持\n" to "welcome.support.text",
        )
        cases.forEachIndexed { index, (config, expectedKey) ->
            val case = dir.resolve("case-$index")
            Files.createDirectories(case)
            Files.writeString(case.resolve("messages.properties"), config, StandardCharsets.UTF_8)
            val context = TestContext(case)
            val error = assertThrows(IllegalStateException::class.java) { RoomMessagesPlugin().onEnable(context) }
            assertTrue(error.message.orEmpty().contains(expectedKey), "$config -> ${error.message}")
            assertEquals(0, context.bus.subscriptions)
        }
    }

    @Test
    fun `templates expand each variable once and never rescan the nickname`(@TempDir dir: Path) {
        val running = start(dir)

        running.fire(RoomEvent.PlayerJoined(scope(), member("{number}")))

        assertEquals("{number} 加入了房间。", running.outbox.roomMessages.single().text)
        // 昵称里的 {number}/{server} 只是普通文字，不会被后续段落二次展开。
        assertTrue(running.outbox.directMessages.first().second.text.startsWith("欢迎 {number} 加入 TServer。"))
        assertTrue(running.outbox.directMessages.all { !it.second.text.contains("第 1 局") })
        assertTrue(running.outbox.directMessages.all { !it.second.text.contains("秒") })
    }

    @Test
    fun `invalid required or enabled templates fail enable and register nothing`(@TempDir dir: Path) {
        val file = dir.resolve("messages.properties")

        Files.writeString(file, "return.started.text=以后 {second} 秒返回\n", StandardCharsets.UTF_8)
        val unknownVariable = TestContext(dir)
        assertThrows(IllegalStateException::class.java) { RoomMessagesPlugin().onEnable(unknownVariable) }
        assertEquals(0, unknownVariable.bus.subscriptions)

        Files.writeString(file, "return.completed.text=\n", StandardCharsets.UTF_8)
        val blankRequired = TestContext(dir)
        assertThrows(IllegalStateException::class.java) { RoomMessagesPlugin().onEnable(blankRequired) }
        assertEquals(0, blankRequired.bus.subscriptions)

        Files.writeString(file, "return.completed.text=   \n", StandardCharsets.UTF_8)
        val whitespaceRequired = TestContext(dir)
        assertThrows(IllegalStateException::class.java) { RoomMessagesPlugin().onEnable(whitespaceRequired) }
        assertEquals(0, whitespaceRequired.bus.subscriptions)

        // \uD83D 由 Properties 解析成未配对的高位代理字符；必发返厅模板必须直接启用失败。
        Files.writeString(file, "return.started.text=返厅 \\uD83D 秒\n", StandardCharsets.UTF_8)
        val brokenUnicode = TestContext(dir)
        assertThrows(IllegalStateException::class.java) { RoomMessagesPlugin().onEnable(brokenUnicode) }
        assertEquals(0, brokenUnicode.bus.subscriptions)

        Files.writeString(file, "welcome.personal.enabled=true\nwelcome.personal.text=欢迎 {nickname}\n", StandardCharsets.UTF_8)
        val unknownWelcomeVariable = TestContext(dir)
        assertThrows(IllegalStateException::class.java) { RoomMessagesPlugin().onEnable(unknownWelcomeVariable) }
        assertEquals(0, unknownWelcomeVariable.bus.subscriptions)
    }

    @Test
    fun `C1 controls in required templates fail enable before taking over announcements`(@TempDir dir: Path) {
        for (code in listOf("0080", "0085", "009F")) {
            Files.writeString(dir.resolve("messages.properties"),
                "return.started.text=return \\u$code {seconds}\n", StandardCharsets.UTF_8)
            val context = TestContext(dir)
            val error = assertThrows(IllegalStateException::class.java) { RoomMessagesPlugin().onEnable(context) }
            assertTrue(error.message.orEmpty().contains("return.started.text"))
            assertEquals(0, context.bus.subscriptions)
        }
    }

    @Test
    fun `every message carries the scope of the event that produced it`(@TempDir dir: Path) {
        val running = start(dir)
        val lobby = scope(RoomPhase.LOBBY, generation = 7)
        running.fire(RoomEvent.PlayerJoined(lobby, member("小明")))
        assertTrue(running.outbox.all().all { it.scope == lobby })

        val match = scope(RoomPhase.IN_MATCH, generation = 8)
        running.fire(RoomEvent.MatchStarted(match, 3))
        running.fire(RoomEvent.MatchFinished(match, 3, RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT, listOf(participant("甲")), listOf(participant("乙"))))
        running.fire(RoomEvent.ReturnStarted(match, 9, 5))
        running.fire(RoomEvent.ReturnedToLobby(match, 9))
        running.fire(RoomEvent.PlayerLeft(match, member("乙", slot = 1)))

        val matchMessages = running.outbox.all().filter { it.scope != lobby }
        assertEquals(5, matchMessages.size)
        assertTrue(matchMessages.all { it.scope == match })
    }

    @Test
    fun `disable closes the subscription and stops further sends`(@TempDir dir: Path) {
        val running = start(dir)
        val captured = running.context.bus.listener ?: fail("启用后应已订阅")

        running.plugin.onDisable()
        assertTrue(running.context.bus.closed)

        captured.onEvent(RoomEvent.PlayerJoined(scope(), member("小明")))
        assertTrue(running.outbox.roomMessages.isEmpty())
        assertTrue(running.outbox.directMessages.isEmpty())
    }

    @Test
    fun `match events are once per number and results distinguish official from inferred`(@TempDir dir: Path) {
        val running = start(dir)
        val match = scope(RoomPhase.IN_MATCH)

        running.fire(RoomEvent.MatchStarted(match, 4))
        running.fire(RoomEvent.MatchStarted(match, 4))
        assertEquals(listOf("第 4 局已开始。"), running.outbox.roomMessages.map { it.text })

        running.fire(
            RoomEvent.MatchFinished(
                match,
                4,
                RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT,
                listOf(participant("甲")),
                listOf(participant("乙")),
            ),
        )
        running.fire(
            RoomEvent.MatchFinished(
                match,
                5,
                RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                listOf(participant("甲"), participant("丙")),
                emptyList(),
            ),
        )
        running.fire(
            RoomEvent.MatchFinished(
                match,
                6,
                RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT,
                emptyList(),
                listOf(participant("乙")),
            ),
        )

        assertEquals(
            listOf(
                "第 4 局已开始。",
                "官方结果：甲 获胜，乙 落败。",
                "标准淘汰规则推断：甲、丙 获胜，无 落败。",
                "官方结果：本局没有存活队伍。",
            ),
            running.outbox.roomMessages.map { it.text },
        )
        for (message in running.outbox.all()) {
            assertFalse(message.text.contains("OFFICIAL"))
            assertFalse(message.text.contains("INFERRED"))
            assertFalse(message.text.contains("generation"))
        }
    }

    @Test
    fun `over long replacement text is rejected loudly instead of truncated`(@TempDir dir: Path) {
        val running = start(dir)

        running.fire(RoomEvent.PlayerJoined(scope(), member("长".repeat(200))))
        assertTrue(running.outbox.roomMessages.isEmpty(), "超长昵称的全房公告被拒绝")
        // 只有用到昵称的那一段被丢掉，同一消息块里的其余行合成一条照常发出，绝不截断。
        assertEquals(
            listOf(
                listOf(
                    "开始规则：准备就绪后，房主可以开始对局。",
                    "基本规则：公平游戏，请勿刷屏或恶意退出。",
                    "技术支持：此服以 TServer 框架开发，由 TKZH 提供技术支持。",
                ),
            ),
            running.outbox.directMessages.map { it.second.text.lines() },
        )

        running.fire(RoomEvent.PlayerJoined(scope(), member("小明")))
        assertEquals(1, running.outbox.roomMessages.size, "拒绝超长文本后插件仍继续工作")
    }

    @Test
    fun `enable rejects templates that only overflow after worst case substitution`(@TempDir dir: Path) {
        val file = dir.resolve("messages.properties")
        val longLine = "公告".repeat(86)

        Files.writeString(file, "welcome.personal.text=$longLine {name}\n", StandardCharsets.UTF_8)
        val tooLongWelcome = TestContext(dir)
        assertThrows(IllegalStateException::class.java) { RoomMessagesPlugin().onEnable(tooLongWelcome) }
        assertEquals(0, tooLongWelcome.bus.subscriptions)

        Files.writeString(file, "return.started.text=返厅倒计时 {seconds} 秒，请等待。\n", StandardCharsets.UTF_8)
        val validReturn = start(dir)
        validReturn.fire(RoomEvent.ReturnStarted(scope(RoomPhase.IN_MATCH), 1, 3600))
        assertEquals("返厅倒计时 3600 秒，请等待。", validReturn.outbox.roomMessages.single().text)
    }

    @Test
    fun `failure reason is readable and never an internal enum token`(@TempDir dir: Path) {
        val running = start(dir)
        val match = scope(RoomPhase.IN_MATCH)

        running.fire(RoomEvent.ReturnFailed(match, 1, tserver.api.RoomReturnFailure.UNKNOWN))
        running.fire(RoomEvent.ReturnFailed(match, 2, tserver.api.RoomReturnFailure.TIMED_OUT))

        assertEquals(
            listOf("返回战役室失败：原因未提供。", "返回战役室失败：未能在期限内确认返厅，请查看服务端日志。"),
            running.outbox.roomMessages.map { it.text },
        )
    }

    @Test
    fun `unpaired surrogate from a nickname is rejected at send time and never reaches the host`(@TempDir dir: Path) {
        val running = start(dir)

        running.fire(RoomEvent.PlayerJoined(scope(), member("坏\uD83D名字")))
        assertTrue(running.outbox.roomMessages.isEmpty(), "坏文本的公告被拒绝")
        assertEquals(
            listOf(
                listOf(
                    "开始规则：准备就绪后，房主可以开始对局。",
                    "基本规则：公平游戏，请勿刷屏或恶意退出。",
                    "技术支持：此服以 TServer 框架开发，由 TKZH 提供技术支持。",
                ),
            ),
            running.outbox.directMessages.map { it.second.text.lines() },
        )
        assertTrue(running.outbox.all().none { it.text.contains("\uD83D") }, "坏文本没有进入任何已发送文本")

        running.fire(RoomEvent.PlayerJoined(scope(), member("小明")))
        assertEquals(1, running.outbox.roomMessages.size, "拒绝坏文本后插件仍继续工作")
    }

    @Test
    fun `rejected and partially submitted messages are logged without private text`(@TempDir dir: Path) {
        val running = start(dir)
        val records = mutableListOf<String>()
        running.context.logger.useParentHandlers = false
        running.context.logger.addHandler(object : Handler() {
            override fun publish(record: LogRecord) {
                records += record.message
            }

            override fun flush() = Unit
            override fun close() = Unit
        })

        running.outbox.rejectWith = PluginMessageFailure.QUEUE_FULL
        running.fire(RoomEvent.PlayerJoined(scope(), member("小明")))
        assertTrue(records.any { it.contains("QUEUE_FULL") }, "入队拒绝要记录原因")

        running.outbox.rejectWith = null
        running.outbox.partialStatus = PluginMessageStatus.PARTIAL
        running.fire(RoomEvent.PlayerJoined(scope(), member("小红")))
        assertTrue(records.any { it.contains("PARTIAL") }, "异步部分失败要记录状态")
        assertFalse(records.any { it.contains("欢迎") }, "日志不能记录私信全文")
        assertFalse(records.any { it.contains("小红 加入") }, "日志不能记录公告全文")
    }

    private class Running(
        val plugin: RoomMessagesPlugin,
        val context: TestContext,
    ) {
        val outbox get() = context.outbox
        fun fire(event: RoomEvent) = context.bus.fire(event)
    }

    private fun start(dir: Path): Running {
        val context = TestContext(dir)
        val plugin = RoomMessagesPlugin()
        plugin.onEnable(context)
        return Running(plugin, context)
    }

    private fun startWith(dir: Path, config: String): Running {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("messages.properties"), config, StandardCharsets.UTF_8)
        return start(dir)
    }

    private fun scope(phase: RoomPhase = RoomPhase.LOBBY, generation: Long = 1) =
        MessageScope("session-1", "instance-1", generation, phase)

    private fun member(name: String, slot: Int = 0, team: Int? = null) =
        RoomMember(target(name, slot), name, slot, team, false)

    private fun target(name: String, slot: Int = 0) =
        MessageTarget("session-$name-$slot", "instance-1", "player-$name-$slot")

    private fun participant(name: String) = ResultParticipant("participant-$name", name, 0, null)

    private class TestContext(override val dataDirectory: Path) : PluginContext {
        override val logger: Logger = Logger.getLogger("room-messages-test-${System.nanoTime()}")
        override val commands: PluginCommands = object : PluginCommands {
            override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration =
                throw UnsupportedOperationException("房间消息插件不注册命令")
        }
        val outbox = RecordingMessages()
        val bus = RecordingEvents()
        override val messages: PluginMessages get() = outbox
        override val events: PluginEvents get() = bus
        override val announcements = tserver.api.PluginAnnouncements { Registration {} }
    }

    private class RecordingMessages : PluginMessages {
        val roomMessages = mutableListOf<RoomMessage>()
        val directMessages = mutableListOf<Pair<MessageTarget, RoomMessage>>()
        var rejectWith: PluginMessageFailure? = null
        var partialStatus: PluginMessageStatus = PluginMessageStatus.SUBMITTED
        private var nextId = 1L

        fun directTexts(): List<String> = directMessages.map { it.second.text }
        fun all(): List<RoomMessage> = roomMessages + directMessages.map { it.second }

        override fun toPlayer(target: MessageTarget, message: RoomMessage): PluginMessageSubmission =
            record { directMessages += target to message }

        override fun toRoom(message: RoomMessage): PluginMessageSubmission =
            record { roomMessages += message }

        private fun record(store: () -> Unit): PluginMessageSubmission {
            rejectWith?.let { return PluginMessageSubmission.Rejected(it) }
            store()
            val id = nextId++
            val failure = if (partialStatus == PluginMessageStatus.SUBMITTED) null else PluginMessageFailure.QUEUE_FULL
            val report = PluginMessageReport(id, partialStatus, emptyList(), failure)
            return PluginMessageSubmission.Accepted(id, CompletableFuture.completedFuture(report))
        }
    }

    private class RecordingEvents : PluginEvents {
        var listener: RoomEventListener? = null
        var closed = false
        var subscriptions = 0

        override fun subscribe(listener: RoomEventListener): Registration {
            subscriptions++
            this.listener = listener
            return Registration {
                closed = true
                this.listener = null
            }
        }

        fun fire(event: RoomEvent) {
            val current = listener ?: fail("插件没有订阅事件，无法投递 ${event::class.simpleName}")
            current.onEvent(event)
        }
    }

}
