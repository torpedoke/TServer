package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.CommandActor
import tserver.api.CommandCall
import tserver.api.AutomationSnapshot
import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.PluginCommand
import tserver.api.PluginCommandHandler
import tserver.api.PluginCommands
import tserver.api.PluginContext
import tserver.api.PluginEvents
import tserver.api.PluginMessageReport
import tserver.api.PluginMessageStatus
import tserver.api.PluginMessageSubmission
import tserver.api.PluginMessages
import tserver.api.PluginRoomAutomation
import tserver.api.Registration
import tserver.api.ReplyStatus
import tserver.api.ResultParticipant
import tserver.api.RoomActions
import tserver.api.RoomAutomationListener
import tserver.api.RoomEvent
import tserver.api.RoomEventListener
import tserver.api.RoomMember
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.api.RoomResultSource
import tserver.api.RoomReturnFailure
import tserver.api.RoomReturnResult
import tserver.api.RoomStartResult
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetResult
import tserver.api.io.CallbackTargets
import tserver.api.io.PluginIo
import tserver.api.schedule.PluginScheduler
import tserver.api.schedule.ScheduleFailure
import tserver.api.schedule.ScheduleSubmission
import tserver.api.schedule.ScheduledCallback
import tserver.api.schedule.ScheduledFire
import tserver.api.schedule.ScheduledTaskSnapshot
import tserver.api.schedule.ScheduledTaskState
import tserver.api.schedule.ScheduledTicket
import tserver.api.gameplay.GameplayContext
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.PluginUnitOperations
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitCount
import tserver.api.gameplay.UnitCountQuery
import tserver.api.gameplay.UnitCountResult
import tserver.api.gameplay.UnitCountSnapshot
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitRef
import tserver.api.gameplay.UnitSnapshot
import tserver.api.gameplay.UnitSpawnSubmission
import tserver.api.gameplay.UnitView
import tserver.plugins.extraction.room.ExtractionRoomPlugin
import tserver.plugins.extraction.room.SettlementJournal
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.ExtractionConfig
import tserver.plugins.extraction.shared.RegisterResult
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

class ExtractionRoomPluginTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `prepared settlement resumes after restart without repeating prior account award`() {
        val data = data()
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        val journal = SettlementJournal(data.resolve("settlement-journal"))
        val record = SettlementJournal.Record("match-recovery", SettlementJournal.State.PREPARED,
            listOf(SettlementJournal.Member("tester", "participant-1", 1, "Tester", 2, true)))
        journal.put(record)
        store.recordWin("tester", record.key)
        store.award("tester", record.key, 2)
        repeat(2) {
            val plugin = ExtractionRoomPlugin()
            plugin.onEnable(Fixture(data).context)
            plugin.onDisable()
        }
        assertEquals(2L, store.account("tester")?.pending)
        assertEquals(1, store.account("tester")?.winsInRank)
        assertEquals(SettlementJournal.State.COMPLETE, journal.records().single().state)
    }

    @Test
    fun `interrupted round without terminal facts is marked for review`() {
        val data = data()
        val journal = SettlementJournal(data.resolve("settlement-journal"))
        journal.put(SettlementJournal.Record("match-interrupted", SettlementJournal.State.OPEN,
            listOf(SettlementJournal.Member("tester", "p1", 1, "Tester"))))
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(Fixture(data).context)
        plugin.onDisable()
        assertEquals(SettlementJournal.State.REVIEW, journal.records().single().state)
    }

    @Test
    fun `archived completed match still blocks duplicate match start`() {
        val data = data()
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-archived", "Archived"))
        store.setSpend("archived", 1)
        val fixture = Fixture(data)
        val key = "sw:${fixture.scope.sessionId}:${fixture.scope.generation}:9"
        val journal = SettlementJournal(data.resolve("settlement-journal"))
        journal.put(SettlementJournal.Record(key, SettlementJournal.State.OPEN, emptyList()))
        journal.put(SettlementJournal.Record(key, SettlementJournal.State.COMPLETE, emptyList()))

        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                9,
                listOf(member("player-archived", "Archived", "uuid-archived")),
            ))
            assertEquals(10L, store.account("archived")?.coins)
            assertEquals(0, fixture.fakeGameplay.spawnCalls)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `missing account during recovery stays prepared and plugin remains enabled`() {
        val data = data()
        val journal = SettlementJournal(data.resolve("settlement-journal"))
        journal.put(SettlementJournal.Record("missing-account", SettlementJournal.State.PREPARED,
            listOf(SettlementJournal.Member("missing", "p1", 1, "Missing", 1, false))))
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            assertEquals(SettlementJournal.State.PREPARED, journal.records().single().state)
            val status = fixture.command("settlement-status").execute(call(emptyMap(), actor(fixture.scope)))
            assertEquals(ReplyStatus.SUCCESS, status.status, status.text)
            assertTrue("PREPARED=1" in status.text, status.text)
            assertTrue("missing-account" in status.text, status.text)
            fixture.command("spend")
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `offline recovery settles automatically without checking login`() {
        val data = data()
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config.copy(startingCoins = 0))
        assertInstanceOf(
            RegisterResult.Created::class.java,
            store.register("uuid-web", "Web", "secret1"),
        )
        requireNotNull(store.markWebLogin("web"))
        val journal = SettlementJournal(data.resolve("settlement-journal"))
        journal.put(SettlementJournal.Record(
            "match-web-recovery",
            SettlementJournal.State.PREPARED,
            listOf(SettlementJournal.Member("web", "p1", 1, "Web", 5, true)),
        ))

        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(Fixture(data).context)
        try {
            val account = requireNotNull(store.account("web"))
            assertEquals(5L, account.coins, "恢复结算不再依赖离线会话或登录窗口")
            assertEquals(0L, account.pending)
            assertEquals(1, account.winsInRank)
            assertEquals(SettlementJournal.State.COMPLETE, journal.records().single().state)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `corrupt settlement record does not disable plugin or status command`() {
        val data = data()
        val journalDirectory = data.resolve("settlement-journal")
        val journal = SettlementJournal(journalDirectory)
        journal.put(SettlementJournal.Record(
            "match-valid-open",
            SettlementJournal.State.OPEN,
            listOf(SettlementJournal.Member("tester", "p1", 1, "Tester")),
        ))
        Files.writeString(journalDirectory.resolve("bad.properties"), "version=1\n", Charsets.UTF_8)

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            val status = fixture.command("settlement-status").execute(call(emptyMap(), actor(fixture.scope)))
            assertEquals(ReplyStatus.SUCCESS, status.status, status.text)
            assertTrue("CORRUPT=1" in status.text, status.text)
            assertTrue("bad.properties" in status.text, status.text)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `prepared settlement retry resumes partial accounts without double reward`() {
        val data = data()
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-first", "First"))
        val journal = SettlementJournal(data.resolve("settlement-journal"))
        val record = SettlementJournal.Record(
            "match-manual-retry",
            SettlementJournal.State.PREPARED,
            listOf(
                SettlementJournal.Member("first", "p1", 1, "First", 2, true),
                SettlementJournal.Member("second", "p2", 2, "Second", 1, false),
            ),
        )
        journal.put(record)

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            val firstTry = fixture.command("settlement-retry")
                .execute(call(mapOf("matchKey" to record.key), actor(fixture.scope)))
            assertEquals(ReplyStatus.REJECTED, firstTry.status, firstTry.text)
            assertEquals(SettlementJournal.State.PREPARED, journal.records().single().state)
            assertTrue("second" in journal.records().single().reason, journal.records().single().reason)
            assertEquals(2L, store.account("first")?.pending)
            assertEquals(10L, store.account("first")?.coins)

            requireNotNull(store.ensurePlayer("uuid-second", "Second"))
            val secondTry = fixture.command("settlement-retry")
                .execute(call(mapOf("matchKey" to record.key), actor(fixture.scope)))
            assertEquals(ReplyStatus.SUCCESS, secondTry.status, secondTry.text)
            assertEquals(SettlementJournal.State.COMPLETE, journal.records().single().state)
            assertEquals(2L, store.account("first")?.pending)
            assertEquals(10L, store.account("first")?.coins)
            assertEquals(1, store.account("first")?.winsInRank)
            assertEquals(1L, store.account("second")?.pending)
            assertEquals(10L, store.account("second")?.coins)
            assertEquals(0, store.account("second")?.winsInRank)
            assertEquals("", journal.records().single().reason)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `prepared write failure keeps terminal facts and retries after storage recovers`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, matchMinutes = 1, warnMinutes = "", countdownSeconds = 0)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 3)

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        var now = 0L
        var failWrites = false
        plugin.timeSource = { now }
        plugin.settlementJournalFactory = { path ->
            SettlementJournal(path, writeMove = { source, target ->
                if (failWrites) throw IOException("injected")
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            })
        }
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Tester", "uuid-tester")),
            ))

            failWrites = true
            now = TimeUnit.MINUTES.toNanos(1)
            fixture.tick()

            assertEquals(0, fixture.returnCalls)
            assertEquals(0L, store.account("tester")?.pending, "PREPARED 未落盘时不能开始发奖")
            assertTrue(fixture.automaticReturnDeferred, "快照未落盘时必须阻止宿主自动返厅")
            assertTrue(fixture.fakeMessages.roomTexts.any { "本局事实已保留并自动重试" in it })

            failWrites = false
            now += TimeUnit.SECONDS.toNanos(2)
            fixture.tick()
            assertEquals(0L, store.account("tester")?.pending)
            assertEquals(9L, store.account("tester")?.coins)
            assertEquals(0, fixture.returnCalls, "返厅应在结算完成后的下一轮回调提交")
            assertTrue(fixture.automaticReturnDeferred, "保留到自定义延迟返厅被提交")

            fixture.tick()
            assertEquals(1, fixture.returnCalls)
            assertFalse(fixture.automaticReturnDeferred)
            val journal = SettlementJournal(data.resolve("settlement-journal"))
            assertEquals(SettlementJournal.State.COMPLETE, journal.find("sw:session-1:1:1")?.state)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `queued helper that is not observed does not refund the charge`() {
        val data = data()
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 3)
        val fixture = Fixture(data)
        fixture.fakeGameplay.helperMissing = true
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope, 1, listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            assertEquals(7L, store.account("tester")?.coins)
            assertEquals(1, fixture.fakeGameplay.spawnCalls)
            assertTrue(fixture.fakeMessages.playerTexts.any { "生成结果未知" in it })
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `unknown helper spawn keeps the charge and does not submit or resend`() {
        val data = data()
        writeConfig(data, startingCoins = 3)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 3)
        val fixture = Fixture(data)
        fixture.fakeGameplay.helperMissing = true
        fixture.fakeGameplay.spawnSubmission = UnitSpawnSubmission.Unknown
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(
                fixture.scope, member("player-1", "Tester", "uuid-tester"),
            ))
            val match = RoomEvent.MatchStarted(
                fixture.scope, 1, listOf(member("player-1", "Tester", "uuid-tester")),
            )
            fixture.listener.onEvent(match)

            assertEquals(0L, store.account("tester")?.coins, "结果未知时不能退款")
            assertEquals(1, fixture.fakeGameplay.spawnCalls)
            assertTrue(fixture.fakeGameplay.submitted.isEmpty(), "结果未知时不能提交部署 action")
            assertTrue(fixture.fakeMessages.playerTexts.any {
                "生成结果未知" in it && "金币暂不退回" in it
            })
            val info = fixture.command("info").execute(
                call(emptyMap(), actor(fixture.scope, "uuid-tester")),
            )
            assertTrue(info.text.contains("本局投入 3 金币（部署单位生成结果未知）"), info.text)

            fixture.listener.onEvent(match)
            assertEquals(1, fixture.fakeGameplay.spawnCalls, "结果未知时不能自动重发")
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `bind spend deploy and mine settlement update the shared account`() {
        val data = data()
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 3)
        val code = requireNotNull(store.issueBindingCode("tester"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            val bind = fixture.command("bind").execute(call(mapOf("绑定码" to code), actor(fixture.scope)))
            assertEquals(ReplyStatus.ACCEPTED, bind.status, bind.text)
            val spend = fixture.command("spend").execute(call(mapOf("金币" to "3"), actor(fixture.scope)))
            assertEquals(ReplyStatus.SUCCESS, spend.status, spend.text)

            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Tester", null)),
            ))
            assertEquals(listOf("csw3"), fixture.fakeGameplay.submitted.map { it.second })
            assertTrue(fixture.fakeMessages.playerTexts.any { "已请求部署 3 辆小坦克" in it })
            assertEquals(7L, store.account("tester")?.coins)

            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Tester", 1, 1)),
                losers = emptyList(),
            ))
            // 绑定身份不影响结算；奖励自动按容量入账，同时记一场胜利。
            assertEquals(9L, store.account("tester")?.coins)
            assertEquals(0L, store.account("tester")?.pending)
            assertEquals(1, store.account("tester")?.winsInRank)
            assertTrue(fixture.fakeMessages.roomTexts.any { "2 个矿井" in it || "2 座" in it })

            // 重复终局事件不会二次入队或二次发奖。
            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Tester", 1, 1)),
                losers = emptyList(),
            ))
            assertEquals(1, fixture.fakeGameplay.submitted.size)
            assertEquals(9L, store.account("tester")?.coins)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `new fingerprint binding uses the old account through reward and duplicate finish`() {
        val data = data()
        writeConfig(data, startingCoins = 3)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        val veteran = requireNotNull(store.ensurePlayer("uuid-veteran", "Veteran"))
        store.setSpend(veteran.username, 3)
        val code = requireNotNull(store.issueBindingCode(veteran.username))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(
                fixture.scope,
                member("player-1", "Veteran", "uuid-new"),
            ))
            val fingerprintAccount = requireNotNull(store.accountByUuid("uuid-new"))
            assertTrue(fingerprintAccount.username != veteran.username)

            val bind = fixture.command("bind").execute(
                call(mapOf("绑定码" to code), actor(fixture.scope, "uuid-new")),
            )
            assertEquals(ReplyStatus.ACCEPTED, bind.status, bind.text)
            val spend = fixture.command("spend").execute(
                call(mapOf("金币" to "3"), actor(fixture.scope, "uuid-new")),
            )
            assertEquals(ReplyStatus.SUCCESS, spend.status, spend.text)

            val match = RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Veteran", "uuid-new")),
            )
            fixture.listener.onEvent(match)
            assertEquals(0L, store.account(veteran.username)?.coins, "应从旧账号扣款")
            assertEquals(3L, store.account(fingerprintAccount.username)?.coins, "新指纹账号不应被扣款")
            assertEquals(listOf("csw3"), fixture.fakeGameplay.submitted.map { it.second })

            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Veteran", 1, 1)),
                losers = emptyList(),
            ))
            assertEquals(2L, store.account(veteran.username)?.coins, "终局奖励应进入旧账号")
            assertEquals(0L, store.account(veteran.username)?.pending)
            assertEquals(1, store.account(veteran.username)?.winsInRank)
            assertEquals(3L, store.account(fingerprintAccount.username)?.coins, "新指纹账号不应获得奖励")

            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Veteran", 1, 1)),
                losers = emptyList(),
            ))
            assertEquals(1, fixture.fakeGameplay.submitted.size)
            assertEquals(2L, store.account(veteran.username)?.coins, "重复终局不能二次发奖")
            assertEquals(1, store.account(veteran.username)?.winsInRank)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `unlink releases the old account before later commands`() {
        val data = data()
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        val veteran = requireNotNull(store.ensurePlayer("uuid-veteran", "Veteran"))
        store.setSpend(veteran.username, 3)
        val code = requireNotNull(store.issueBindingCode(veteran.username))
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(
                fixture.scope,
                member("player-1", "Veteran", "uuid-new"),
            ))
            val fingerprintAccount = requireNotNull(store.accountByUuid("uuid-new"))
            assertEquals(ReplyStatus.ACCEPTED, fixture.command("bind").execute(
                call(mapOf("绑定码" to code), actor(fixture.scope, "uuid-new")),
            ).status)
            assertEquals(ReplyStatus.SUCCESS, fixture.command("unlink").execute(
                call(emptyMap(), actor(fixture.scope, "uuid-new")),
            ).status)

            val spend = fixture.command("spend").execute(
                call(mapOf("金币" to "2"), actor(fixture.scope, "uuid-new")),
            )
            assertEquals(ReplyStatus.SUCCESS, spend.status, spend.text)
            assertEquals(3, store.account(veteran.username)?.matchSpend, "解绑后不能再修改旧账号")
            assertEquals(2, store.account(fingerprintAccount.username)?.matchSpend, "应回到当前指纹账号")
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `disconnected player binding stays scoped to its original player id`() {
        val data = data()
        writeConfig(data, startingCoins = 3)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        val veteran = requireNotNull(store.ensurePlayer("uuid-veteran", "Veteran"))
        val code = requireNotNull(store.issueBindingCode(veteran.username))
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            val joined = RoomEvent.PlayerJoined(
                fixture.scope,
                member("player-1", "Veteran", "uuid-veteran"),
            )
            fixture.listener.onEvent(joined)
            assertTrue(fixture.command("bind").execute(
                call(mapOf("绑定码" to code), actor(fixture.scope, "uuid-veteran")),
            ).status == ReplyStatus.ACCEPTED)

            fixture.listener.onEvent(RoomEvent.PlayerLeft(fixture.scope, joined.player))
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-2", "LaterPlayer", null, participantId = "participant-2")),
            ))

            assertEquals(3L, store.account(veteran.username)?.coins)
            assertEquals(0, fixture.fakeGameplay.spawnCalls)
            assertEquals(0, fixture.fakeGameplay.submitted.size)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `spend above balance is rejected and a stale spend starts with zero deployment`() {
        val data = data()
        writeConfig(data, startingCoins = 0)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        assertTrue(store.register("uuid-poor", "PoorPlayer", "abc123") is RegisterResult.Created)
        val code = requireNotNull(store.issueBindingCode("poorplayer"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            assertTrue(fixture.command("bind").execute(
                call(mapOf("绑定码" to code), actor(fixture.scope)),
            ).status == ReplyStatus.ACCEPTED)
            val rejectedSpend = fixture.command("spend").execute(
                call(mapOf("金币" to "2"), actor(fixture.scope)),
            )
            assertEquals(ReplyStatus.REJECTED, rejectedSpend.status, rejectedSpend.text)
            assertTrue(rejectedSpend.text.contains("资金不足"), rejectedSpend.text)

            // 资金在「设投入」和「开局」之间被别处花掉时，开局仍要按 0 投入并明确告知。
            store.setSpend("poorplayer", 2)
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Tester", null)),
            ))
            assertTrue(fixture.fakeGameplay.submitted.isEmpty())
            assertTrue(fixture.fakeMessages.playerTexts.any { "资金不足" in it && "按 0 投入" in it })
            assertEquals(0L, store.account("poorplayer")?.coins)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `join greets with the account block and register only sets the password`() {
        val data = data()
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(
                fixture.scope,
                member("player-1", "Tester", "uuid-guest"),
            ))
            val welcome = fixture.fakeMessages.playerTexts.single { it.contains("介入战局") }
            assertTrue(welcome.startsWith("欢迎 游民 Tester 介入战局!"), welcome)
            assertTrue(welcome.contains("| 资金: 10/10, 待结算: 0"), welcome)
            assertTrue(welcome.contains("| 你还有 (0/3) 胜"), welcome)
            assertTrue(welcome.contains(".register <密码>"), welcome)

            val registered = fixture.command("register").execute(
                call(mapOf("密码" to "abc123"), actor(fixture.scope, "uuid-guest")),
            )
            assertEquals(ReplyStatus.ACCEPTED, registered.status, registered.text)
            assertTrue(registered.text.contains("已设置密码"), registered.text)

            val account = requireNotNull(
                AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("t"))).accountByUuid("uuid-guest"),
            )
            assertTrue(account.hasPassword)
            assertEquals("游民", account.rank)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `guest match settlement automatically deposits and preserves overflow`() {
        val data = data()
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        requireNotNull(store.ensurePlayer("uuid-member", "Member"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(
                fixture.scope,
                member("player-1", "Member", "uuid-member"),
            ))
            val welcome = fixture.fakeMessages.playerTexts.single { it.contains("介入战局") }
            assertTrue(welcome.contains("| 资金: 10/10, 待结算: 0"), welcome)
            assertTrue(!welcome.contains("验证 以结算入账"), welcome)

            // 没有密码的游客也能打、设投入，并在终局自动结算。
            val spend = fixture.command("spend").execute(
                call(mapOf("金币" to "3"), actor(fixture.scope, "uuid-member")),
            )
            assertEquals(ReplyStatus.SUCCESS, spend.status, spend.text)
            val context = GameplayContext(fixture.scope.sessionId, fixture.scope.generation, 0)
            fixture.fakeGameplay.units = (40L..51L).map { id ->
                UnitView(UnitRef(context, id), "extractorT1", 1, 1, 10.0, 10.0, 1.0, 1.0, false)
            }

            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Member", "uuid-member")),
            ))
            assertEquals(listOf("csw3"), fixture.fakeGameplay.submitted.map { it.second })
            assertEquals(7L, store.account("member")?.coins)

            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Member", 1, 1)),
                losers = emptyList(),
            ))
            assertEquals(10L, store.account("member")?.coins)
            assertEquals(9L, store.account("member")?.pending)
            assertEquals(1, store.account("member")?.winsInRank)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `match start provisions an account even when the join event never arrived`() {
        // 人满自动开会让「进服」和「开局」几乎同时发生，这里模拟 PlayerJoined 还没到就 MatchStarted。
        val data = data()
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Late", "uuid-late")),
            ))
            val account = requireNotNull(store.accountByUuid("uuid-late"))
            assertEquals("late", account.username)
            assertEquals("游民", account.rank)
            // 新账号默认投入 3（不超过开局资金），所以本局会真的扣款并提交部署。
            assertEquals(3, account.matchSpend)
            assertEquals(listOf(11L to "csw3"), fixture.fakeGameplay.submitted)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `info repeats the account block without the welcome line`() {
        val data = data()
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        assertTrue(store.register("uuid-info", "Info", "abc123") is RegisterResult.Created)
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(
                fixture.scope,
                member("player-1", "Info", "uuid-info"),
            ))
            val info = fixture.command("info").execute(
                call(emptyMap(), actor(fixture.scope, "uuid-info")),
            )
            assertEquals(ReplyStatus.SUCCESS, info.status, info.text)
            assertTrue(info.text.contains("| 资金: 10/10, 待结算: 0"), info.text)
            assertTrue(info.text.contains("| 你还有 (0/3) 胜"), info.text)
            assertTrue(info.text.contains("| 投入: 3/10 资金，预计 3 辆小坦；用 .spend <数量> 改变投入，最多 10"), info.text)
            assertTrue(info.text.contains(".login <密码> 验证 以恢复账号"), info.text)
            assertTrue(!info.text.contains("欢迎"), info.text)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `web login auth is honoured while any player auto settles overflow`() {
        val data = data()
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        assertTrue(store.register("uuid-web", "Webby", "abc123") is RegisterResult.Created)
        assertTrue(store.promote("webby", "士兵") is tserver.plugins.extraction.shared.PromoteResult.Promoted)
        store.award("webby", "previous-match", 5)
        assertEquals(5L, store.account("webby")?.pending)
        // 玩家先在网页登录，再进游戏。
        requireNotNull(store.markWebLogin("webby"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.PlayerJoined(
                fixture.scope,
                member("player-1", "Webby", "uuid-web"),
            ))
            val account = requireNotNull(store.account("webby"))
            assertEquals(3L, account.pending, "自动结算填满容量，剩余溢出继续保留")
            assertEquals(12L, account.coins)
            assertTrue(
                fixture.fakeMessages.playerTexts.any { "已登录（网页）" in it },
                fixture.fakeMessages.playerTexts.toString(),
            )
            assertTrue(
                fixture.fakeMessages.playerTexts.any { "检测到网页登录" in it },
                fixture.fakeMessages.playerTexts.toString(),
            )
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `match timer warns at milestones counts down and settles when time is up`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, matchMinutes = 2, warnMinutes = "1", countdownSeconds = 3)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 3)

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        var now = 0L
        plugin.timeSource = { now }
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            fixture.fireTimer()
            assertTrue(
                fixture.fakeMessages.roomTexts.any { "本局时长 2 分钟" in it },
                fixture.fakeMessages.roomTexts.toString(),
            )

            now = TimeUnit.SECONDS.toNanos(60)
            fixture.fireTimer()
            assertTrue(
                fixture.fakeMessages.roomTexts.any { "对局剩余 1 分钟" in it },
                fixture.fakeMessages.roomTexts.toString(),
            )

            // 最后 3 秒逐秒读秒，同一秒重复回调不会重复播。
            now = TimeUnit.SECONDS.toNanos(117)
            fixture.fireTimer()
            fixture.fireTimer()
            now = TimeUnit.SECONDS.toNanos(118)
            fixture.fireTimer()
            now = TimeUnit.SECONDS.toNanos(119)
            fixture.fireTimer()
            assertEquals(1, fixture.fakeMessages.roomTexts.count { "剩余 3 秒" in it })
            assertTrue(fixture.fakeMessages.roomTexts.any { "剩余 2 秒" in it })
            assertTrue(fixture.fakeMessages.roomTexts.any { "剩余 1 秒" in it })

            now = TimeUnit.SECONDS.toNanos(120)
            fixture.fireTimer()
            fixture.tick()
            assertTrue(
                fixture.fakeMessages.roomTexts.any { "搜打撤时间到（2 分钟）" in it },
                fixture.fakeMessages.roomTexts.toString(),
            )
            assertTrue(fixture.fakeMessages.roomTexts.any { "占据 2 个矿井" in it })
            assertEquals(0L, requireNotNull(store.account("tester")).pending)
            assertEquals(9L, requireNotNull(store.account("tester")).coins)

            // 时间到已经结算过，之后引擎再报终局不能二次发奖。
            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Tester", 1, 1)),
                losers = emptyList(),
            ))
            assertEquals(0L, requireNotNull(store.account("tester")).pending)
            assertEquals(9L, requireNotNull(store.account("tester")).coins)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `timer target expiry falls back to room tick for deadline settlement`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, matchMinutes = 1, warnMinutes = "", countdownSeconds = 0)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 3)

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        var now = 0L
        plugin.timeSource = { now }
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            fixture.fakeScheduler.expire()
            now = TimeUnit.MINUTES.toNanos(1)
            fixture.tick()

            assertTrue(fixture.fakeMessages.roomTexts.any { "搜打撤时间到（1 分钟）" in it })
            assertEquals(0L, store.account("tester")?.pending)
            assertEquals(9L, store.account("tester")?.coins)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `resync recaptures the timer target without extending the original deadline`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, matchMinutes = 1, warnMinutes = "", countdownSeconds = 0)
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        var now = 0L
        plugin.timeSource = { now }
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope, 1, listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            val oldTarget = fixture.fakeScheduler.targets.single()
            now = TimeUnit.SECONDS.toNanos(30)
            fixture.fakeIo.resync()
            fixture.fakeScheduler.expire()
            fixture.tick()
            assertEquals(2, fixture.fakeScheduler.targets.size)
            assertTrue(oldTarget !== fixture.fakeScheduler.targets.last())
            repeat(3) { fixture.tick() }
            assertEquals(2, fixture.fakeScheduler.targets.size, "do not create multiple live periodic tickets")
            now = TimeUnit.MINUTES.toNanos(1)
            fixture.fireTimer()
            fixture.tick()
            assertEquals(0L, store.account("tester")?.pending, "deadline remains relative to the original start")
            assertEquals(9L, store.account("tester")?.coins)
            assertEquals(0, fixture.fakeScheduler.activeTickets)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `failed timer recapture backs off while room ticks retain deadline and disable cancels callbacks`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, matchMinutes = 1, warnMinutes = "", countdownSeconds = 3)
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        val timerWarnings = mutableListOf<String>()
        val logHandler = object : java.util.logging.Handler() {
            override fun publish(record: java.util.logging.LogRecord) {
                if ("计时任务创建被拒绝" in record.message) timerWarnings.add(record.message)
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        fixture.context.logger.addHandler(logHandler)
        var now = 0L
        plugin.timeSource = { now }
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope, 1, listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            now = TimeUnit.SECONDS.toNanos(30)
            fixture.fakeIo.resync()
            fixture.fakeScheduler.expire()
            fixture.fakeScheduler.reject = true
            fixture.tick()
            repeat(10) { fixture.tick() }
            assertEquals(2, fixture.fakeScheduler.attempts, "failed registration must not spin every room tick")
            for (seconds in listOf(32L, 36L)) {
                now = TimeUnit.SECONDS.toNanos(seconds)
                fixture.tick()
            }
            assertEquals(4, fixture.fakeScheduler.attempts)
            assertEquals(1, timerWarnings.size, "persistent failure should log once while recovery keeps retrying")
            now = TimeUnit.SECONDS.toNanos(57)
            fixture.fakeScheduler.reject = false
            fixture.tick()
            assertEquals(1, fixture.fakeScheduler.activeTickets)
            now = TimeUnit.SECONDS.toNanos(58)
            fixture.fakeScheduler.expire()
            fixture.fakeScheduler.reject = true
            fixture.tick()
            assertEquals(2, timerWarnings.size, "a new failure after recovery should be reported again")
            plugin.onDisable()
            val before = fixture.fakeMessages.roomTexts.toList()
            now = TimeUnit.MINUTES.toNanos(1)
            fixture.fireTimer()
            assertEquals(before, fixture.fakeMessages.roomTexts)
            assertEquals(0, fixture.fakeScheduler.activeTickets)
        } finally {
            plugin.onDisable()
            fixture.context.logger.removeHandler(logHandler)
        }
    }

    @Test
    fun `untracked finish cannot reserve the key of a later tracked match`() {
        val data = data()
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        val finished = RoomEvent.MatchFinished(
            fixture.scope, 1, RoomResultSource.INFERRED_STANDARD_ELIMINATION,
            listOf(ResultParticipant("participant-1", "Tester", 1, 1)), emptyList(),
        )
        try {
            fixture.listener.onEvent(finished)
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope, 1, listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            fixture.listener.onEvent(finished)
            fixture.listener.onEvent(finished)
            assertEquals(0L, store.account("tester")?.pending)
            assertEquals(9L, store.account("tester")?.coins)
            assertEquals(1, store.account("tester")?.winsInRank)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `victory first observed in the next step cannot replace a completed time limit`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, matchMinutes = 1, warnMinutes = "", countdownSeconds = 0)
        val store = AccountStore(data, ExtractionConfig.load(data, Logger.getLogger("test")))
        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        var now = 0L
        plugin.timeSource = { now }
        plugin.onEnable(fixture.context)
        try {
            val context = GameplayContext(fixture.scope.sessionId, fixture.scope.generation, 0)
            fixture.fakeGameplay.units = listOf(
                UnitView(UnitRef(context, 31), "extractorT1", 1, 1, 10.0, 10.0, 1.0, 1.0, false),
                UnitView(UnitRef(context, 32), "extractorT1", 2, 2, 10.0, 10.0, 1.0, 1.0, false),
            )
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope, 1, listOf(
                    member("player-1", "Alpha", "uuid-a", slot = 1, participantId = "participant-1"),
                    member("player-2", "Beta", "uuid-b", slot = 2, participantId = "participant-2"),
                ),
            ))
            now = TimeUnit.MINUTES.toNanos(1)
            fixture.fireTimer()
            fixture.tick()
            val lateVictory = RoomEvent.MatchFinished(
                fixture.scope, 1, RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                listOf(ResultParticipant("participant-2", "Beta", 2, 2)),
                listOf(ResultParticipant("participant-1", "Alpha", 1, 1)),
            )
            fixture.listener.onEvent(lateVictory)
            fixture.tick()
            fixture.listener.onEvent(lateVictory)
            fixture.fireTimer()
            fixture.tick()
            for (name in listOf("alpha", "beta")) {
                assertEquals(0L, store.account(name)?.pending)
                assertEquals(8L, store.account(name)?.coins)
                assertEquals(0, store.account(name)?.winsInRank)
            }
            assertEquals(1, fixture.fakeMessages.roomTexts.count { "搜打撤时间到（1 分钟）" in it })
            assertEquals(1, fixture.returnCalls)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `deadline does not override match finished winner in the same room step`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, matchMinutes = 1, warnMinutes = "", countdownSeconds = 0)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-a", "Alpha"))
        requireNotNull(store.ensurePlayer("uuid-b", "Beta"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        var now = 0L
        plugin.timeSource = { now }
        plugin.onEnable(fixture.context)
        try {
            val context = GameplayContext(fixture.scope.sessionId, fixture.scope.generation, 0)
            fun unit(id: Long, typeKey: String, slot: Int) =
                UnitView(UnitRef(context, id), typeKey, slot, 1, 10.0, 10.0, 1.0, 1.0, false)
            fixture.fakeGameplay.units = listOf(
                unit(31, "extractorT1", 1),
                unit(33, "extractorT1", 2),
                unit(34, "extractorT2", 2),
            )

            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(
                    member("player-1", "Alpha", "uuid-a", slot = 1, participantId = "participant-1"),
                    member("player-2", "Beta", "uuid-b", slot = 2, participantId = "participant-2"),
                ),
            ))
            now = TimeUnit.MINUTES.toNanos(1)
            fixture.fireTimer()
            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-2", "Beta", 2, 1)),
                losers = listOf(ResultParticipant("participant-1", "Alpha", 1, 1)),
            ))
            fixture.tick()

            assertEquals(0L, store.account("beta")?.pending)
            assertEquals(9L, store.account("beta")?.coins)
            assertEquals(1, store.account("beta")?.winsInRank)
            assertEquals(0L, store.account("alpha")?.pending)
            assertEquals(7L, store.account("alpha")?.coins)
            assertEquals(0, store.account("alpha")?.winsInRank)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `match finished rewards the winner and voids loser mines`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-a", "Alpha"))
        requireNotNull(store.ensurePlayer("uuid-b", "Beta"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            val context = GameplayContext(fixture.scope.sessionId, fixture.scope.generation, 0)
            fun unit(id: Long, typeKey: String, slot: Int) =
                UnitView(UnitRef(context, id), typeKey, slot, 1, 10.0, 10.0, 1.0, 1.0, false)

            fixture.fakeGameplay.units = listOf(
                unit(31, "extractorT1", 1),
                unit(33, "extractorT1", 2),
                unit(34, "extractorT2", 2),
            )
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(
                    member("player-1", "Alpha", "uuid-a", slot = 1, participantId = "participant-1"),
                    member("player-2", "Beta", "uuid-b", slot = 2, participantId = "participant-2"),
                ),
            ))
            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-2", "Beta", 2, 1)),
                losers = listOf(ResultParticipant("participant-1", "Alpha", 1, 1)),
            ))

            assertTrue(
                fixture.fakeMessages.roomTexts.any { "战败，矿井作废" in it },
                fixture.fakeMessages.roomTexts.toString(),
            )
            assertEquals(0L, requireNotNull(store.account("beta")).pending, "奖励自动入账")
            assertEquals(9L, requireNotNull(store.account("beta")).coins, "胜者只算矿井数量")
            assertEquals(1, requireNotNull(store.account("beta")).winsInRank)
            assertEquals(0L, requireNotNull(store.account("alpha")).pending, "败者矿井作废")
            assertEquals(7L, requireNotNull(store.account("alpha")).coins)
            assertEquals(0, requireNotNull(store.account("alpha")).winsInRank)

            // 最后一人结算后，下一轮房间观察回调提交返厅；延迟取配置默认值。
            fixture.tick()
            assertEquals(1, fixture.returnCalls)
            assertEquals(10, fixture.lastReturnDelay)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `time up settles and asks the host to return to lobby`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, matchMinutes = 1, warnMinutes = "", countdownSeconds = 0)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 1)

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        var now = 0L
        plugin.timeSource = { now }
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            now = TimeUnit.MINUTES.toNanos(1)
            fixture.fireTimer()
            fixture.tick()
            // 截止判断在 MatchFinished 之后的房间回调执行；返厅再晚一轮提交，确保结算消息先入队。
            assertEquals(0, fixture.returnCalls)
            // 跨代次的回调不能触发旧局的返厅。
            fixture.tick(fixture.scope.copy(generation = 2))
            assertEquals(0, fixture.returnCalls)
            fixture.tick()
            assertEquals(1, fixture.returnCalls)
            assertEquals(10, fixture.lastReturnDelay)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `return failure is retried with backoff and then accepted`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10, returnDelaySeconds = 7)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 1)

        val fixture = Fixture(data)
        fixture.returnResults += RoomReturnResult.FAILED
        val plugin = ExtractionRoomPlugin()
        var now = 0L
        plugin.timeSource = { now }
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Tester", 1, 1)),
                losers = emptyList(),
            ))
            fixture.tick()
            assertEquals(1, fixture.returnCalls)
            assertEquals(7, fixture.lastReturnDelay)

            // 退避期内重复 tick 不重发。
            fixture.tick()
            assertEquals(1, fixture.returnCalls)

            now = TimeUnit.SECONDS.toNanos(2)
            fixture.tick()
            assertEquals(2, fixture.returnCalls)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `rejected return event schedules another attempt only for this plugin`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        store.setSpend("tester", 1)

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.timeSource = { 0L }
        plugin.onEnable(fixture.context)
        try {
            fixture.listener.onEvent(RoomEvent.MatchStarted(
                fixture.scope,
                1,
                listOf(member("player-1", "Tester", "uuid-tester")),
            ))
            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Tester", 1, 1)),
                losers = emptyList(),
            ))
            fixture.tick()
            assertEquals(1, fixture.returnCalls)

            fixture.listener.onEvent(RoomEvent.ReturnStarted(fixture.scope, 42, 10))
            fixture.listener.onEvent(RoomEvent.ReturnFailed(
                fixture.scope, 42, RoomReturnFailure.REJECTED,
            ))
            fixture.tick()
            assertEquals(2, fixture.returnCalls)

            // 其他来源的返厅失败不应触发本插件的自动返厅。
            fixture.listener.onEvent(RoomEvent.ReturnFailed(
                fixture.scope, 99, RoomReturnFailure.REJECTED,
            ))
            fixture.tick()
            assertEquals(2, fixture.returnCalls)
        } finally {
            plugin.onDisable()
        }
    }

    @Test
    fun `untracked match finished does not request return`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        writeConfig(data, startingCoins = 10)
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        val store = AccountStore(data, config)
        requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))

        val fixture = Fixture(data)
        val plugin = ExtractionRoomPlugin()
        plugin.onEnable(fixture.context)
        try {
            // 插件启用前已开局的场景：没有 MatchStarted，clock 为空。
            fixture.listener.onEvent(RoomEvent.MatchFinished(
                fixture.scope,
                number = 1,
                source = RoomResultSource.INFERRED_STANDARD_ELIMINATION,
                winners = listOf(ResultParticipant("participant-1", "Tester", 1, 1)),
                losers = emptyList(),
            ))
            fixture.tick()
            assertEquals(0, fixture.returnCalls)
        } finally {
            plugin.onDisable()
        }
    }

    private fun data(): Path = directory.resolve("plugins").resolve("tserver-search-withdraw").also {
        writeConfig(it, startingCoins = 10)
    }

    private fun writeConfig(
        data: Path,
        startingCoins: Int,
        matchMinutes: Int = 30,
        warnMinutes: String = "10,5",
        countdownSeconds: Int = 60,
        returnDelaySeconds: Int = 10,
    ) {
        val shared = ExtractionConfig.sharedDirectory(data)
        Files.createDirectories(shared)
        Files.writeString(shared.resolve("search-withdraw.properties"), """
            startingCoins=$startingCoins
            maxSpend=10
            mineRewardCoins=1
            extractorTypes=extractor,extractorT1,extractorT2
            deployTypeKey=swDeployPad
            actionPrefix=csw
            bindingCodeMinutes=10
            sessionMinutes=60
            maxAccounts=100
            passwordIterations=1000
            matchMinutes=$matchMinutes
            warnMinutes=$warnMinutes
            countdownSeconds=$countdownSeconds
            returnDelaySeconds=$returnDelaySeconds
        """.trimIndent() + "\n", Charsets.UTF_8)
    }

    private fun member(
        playerId: String,
        name: String,
        fingerprint: String?,
        slot: Int = 1,
        participantId: String = "participant-1",
    ): RoomMember = RoomMember(
        target = MessageTarget("session-1", "instance-1", playerId),
        name = name,
        slot = slot,
        team = 1,
        controller = false,
        participantId = participantId,
        clientFingerprint = fingerprint,
    )

    private fun actor(scope: MessageScope, fingerprint: String? = null): CommandActor = CommandActor(
        playerId = "player-1",
        name = "Tester",
        slot = 1,
        team = 1,
        controller = false,
        target = MessageTarget(scope.sessionId, scope.instanceId, "player-1"),
        participantId = "participant-1",
        clientFingerprint = fingerprint,
    )

    private fun call(arguments: Map<String, String>, actor: CommandActor): CommandCall =
        object : CommandCall {
            override fun argument(name: String): String? = arguments[name]
            override val room: RoomActions = object : RoomActions {
                override fun requestReturnToLobby(delaySeconds: Int) =
                    tserver.api.RoomReturnResult.UNAVAILABLE
            }
            override val actor: CommandActor = actor
        }

    private class Fixture(data: Path) {
        val scope = MessageScope("session-1", "instance-1", 1, RoomPhase.IN_MATCH)
        private val handlers = LinkedHashMap<String, PluginCommandHandler>()
        val fakeMessages = FakeMessages()
        val fakeGameplay = FakeGameplay(scope)
        val fakeIo = FakeIo()
        val fakeScheduler = FakeScheduler()
        val fakeUnitOperations = FakeUnitOperations(fakeGameplay, scope)
        var listener: RoomEventListener = RoomEventListener { }
        var automationListener: RoomAutomationListener? = null
        var returnCalls = 0
        var automaticReturnDeferred = false
        var lastReturnDelay: Int? = null
        var returnResult = RoomReturnResult.ACCEPTED
        val returnResults = ArrayDeque<RoomReturnResult>()

        val context: PluginContext = object : PluginContext {
            override val dataDirectory: Path = data
            override val logger: Logger = Logger.getLogger("test.searchwithdraw")
            override val commands: PluginCommands = object : PluginCommands {
                override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                    handlers[command.name] = handler
                    return Registration { handlers.remove(command.name) }
                }
            }
            override val messages: PluginMessages get() = fakeMessages
            override val events: PluginEvents = object : PluginEvents {
                override fun subscribe(listener: RoomEventListener): Registration {
                    this@Fixture.listener = listener
                    return Registration { }
                }
            }
            override val roomAutomation: PluginRoomAutomation = object : PluginRoomAutomation {
                override fun subscribe(listener: RoomAutomationListener): Registration {
                    automationListener = listener
                    return Registration { automationListener = null }
                }

                override fun requestStart(snapshot: AutomationSnapshot): RoomStartResult =
                    RoomStartResult.UNAVAILABLE

                override fun deferAutomaticReturn(snapshot: AutomationSnapshot): Boolean {
                    automaticReturnDeferred = true
                    return true
                }

                override fun requestReturnToLobby(snapshot: AutomationSnapshot, delaySeconds: Int): RoomReturnResult {
                    returnCalls++
                    lastReturnDelay = delaySeconds
                    return returnResults.removeFirstOrNull() ?: returnResult
                }
            }
            override val io: PluginIo get() = fakeIo
            override val scheduler: PluginScheduler get() = fakeScheduler
            override val unitOperations: PluginUnitOperations get() = fakeUnitOperations
            override val gameplay: PluginGameplay get() = fakeGameplay
        }

        fun command(name: String): PluginCommandHandler = requireNotNull(handlers[name])

        /** 模拟宿主房间循环的一轮（真实宿主约每秒 10 轮）。 */
        fun tick(scope: MessageScope = this.scope) {
            automaticReturnDeferred = false
            requireNotNull(automationListener) { "插件没有订阅房间观察" }.observe(
                AutomationSnapshot(scope, emptyList()),
            )
        }

        fun fireTimer() = fakeScheduler.fire()
    }

    private class FakeGameplay(scope: MessageScope) : PluginGameplay {
        private val context = GameplayContext(scope.sessionId, scope.generation, 0)
        val submitted = mutableListOf<Pair<Long, String>>()
        var helperMissing = false
        var spawnCalls = 0
        var spawnSubmission: UnitSpawnSubmission? = null

        /** 当前地图上的单位；测试可直接改写，用来模拟战损与矿井易主。 */
        var units: List<UnitView> = listOf(
            // 原版基础采矿建筑的 [core] name 是 extractorT1，typeKey 按它上报。
            UnitView(UnitRef(context, 20), "extractorT1", 1, 1, 50.0, 50.0, 20.0, 20.0, false),
            UnitView(UnitRef(context, 21), "extractorT2", 1, 1, 50.0, 50.0, 30.0, 30.0, false),
            UnitView(UnitRef(context, 22), "tank", 0, 1, 10.0, 10.0, 5.0, 5.0, false),
        )

        override fun readUnits(query: UnitQuery): UnitQueryResult {
            if (query.typeKey == "swDeployPad") {
                if (helperMissing) return UnitQueryResult.Available(UnitSnapshot(context, 200, emptyList()))
                val slot = query.ownerSlot ?: 1
                val deploy = UnitView(
                    UnitRef(context, 10L + slot),
                    "swDeployPad",
                    slot,
                    1,
                    100.0,
                    100.0,
                    10.0,
                    10.0,
                    false,
                    actionIds = listOf("csw1", "csw2", "csw3"),
                )
                return UnitQueryResult.Available(UnitSnapshot(context, 200, listOf(deploy)))
            }
            return UnitQueryResult.Available(UnitSnapshot(context, 300, units))
        }

        override fun submit(operationId: String, target: UnitRef, actionId: String): UnitActionSubmission {
            submitted += target.id to actionId
            return UnitActionSubmission.Queued(context, 300)
        }

        override fun spawnUnit(ownerSlot: Int, typeKey: String, x: Double, y: Double): UnitSpawnSubmission {
            spawnCalls++
            return spawnSubmission ?: UnitSpawnSubmission.Queued(300)
        }
    }

    private class FakeIo : PluginIo {
        private val matchTargets = object : CallbackTargets() {
            private var matchTarget = issueTarget()
            fun resync() { matchTarget = issueTarget() }
            override fun application() =
                CallbackTargetResult.Rejected(tserver.api.io.CallbackTargetFailure.UNAVAILABLE)
            override fun currentRoom() =
                CallbackTargetResult.Rejected(tserver.api.io.CallbackTargetFailure.UNAVAILABLE)
            override fun currentMatch() = CallbackTargetResult.Captured(matchTarget)
        }

        override val targets: CallbackTargets get() = matchTargets
        fun resync() = matchTargets.resync()

        override fun submit(
            options: tserver.api.io.IoOptions,
            sink: tserver.api.io.CompletionSink<tserver.api.io.IoResult>,
            work: tserver.api.io.IoWork,
        ): tserver.api.io.IoSubmission =
            tserver.api.io.IoSubmission.Rejected(tserver.api.io.IoFailure.UNAVAILABLE)
    }

    private class FakeScheduler : PluginScheduler {
        private class Task(val id: Long, val callback: ScheduledCallback) : ScheduledTicket {
            var state = ScheduledTaskState.SCHEDULED
            override fun snapshot() = ScheduledTaskSnapshot(id, state)
            override fun close() { state = ScheduledTaskState.CANCELLED }
        }
        private val tasks = mutableListOf<Task>()
        val targets = mutableListOf<CallbackTarget>()
        var attempts = 0
        var reject = false
        val activeTickets get() = tasks.count { it.state == ScheduledTaskState.SCHEDULED }

        override fun after(target: CallbackTarget, delayMillis: Long, callback: ScheduledCallback) =
            ScheduleSubmission.Rejected(ScheduleFailure.UNSUPPORTED)

        override fun every(target: CallbackTarget, intervalMillis: Long, callback: ScheduledCallback): ScheduleSubmission {
            attempts++
            if (reject) return ScheduleSubmission.Rejected(ScheduleFailure.QUEUE_FULL)
            targets += target
            return ScheduleSubmission.Accepted(Task(attempts.toLong(), callback).also { tasks += it })
        }

        fun fire() {
            tasks.filter { it.state == ScheduledTaskState.SCHEDULED }.forEach { it.callback.run(ScheduledFire(0, 0, 0)) }
        }
        fun expire() { tasks.last().state = ScheduledTaskState.TARGET_EXPIRED }
    }

    private class FakeUnitOperations(
        private val gameplay: FakeGameplay,
        private val scope: MessageScope,
    ) : PluginUnitOperations {
        override fun count(query: UnitCountQuery): UnitCountResult {
            val context = GameplayContext(scope.sessionId, scope.generation, 0)
            val counts = LinkedHashMap<Pair<Int?, String>, Long>()
            gameplay.units.asSequence()
                .filter { query.includeDead || !it.dead }
                .filter { query.ownerSlots == null || it.ownerSlot in query.ownerSlots!! }
                .filter { it.typeKey in query.typeKeys }
                .forEach { unit ->
                    val key = unit.ownerSlot to unit.typeKey
                    counts[key] = (counts[key] ?: 0) + 1
                }
            val snapshot = UnitCountSnapshot(context, 300, counts.map { (key, count) ->
                UnitCount(key.first, key.second, count)
            })
            return UnitCountResult.Available(snapshot)
        }
    }

    private class FakeMessages : PluginMessages {
        val playerTexts = mutableListOf<String>()
        val roomTexts = mutableListOf<String>()

        override fun toPlayer(target: MessageTarget, message: RoomMessage): PluginMessageSubmission {
            playerTexts += message.text
            return accepted()
        }

        override fun toRoom(message: RoomMessage): PluginMessageSubmission {
            roomTexts += message.text
            return accepted()
        }

        private fun accepted(): PluginMessageSubmission.Accepted =
            PluginMessageSubmission.Accepted(1, CompletableFuture.completedFuture(
                PluginMessageReport(1, PluginMessageStatus.SUBMITTED, emptyList()),
            ))
    }
}
