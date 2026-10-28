package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.plugins.extraction.shared.AccountLedgerFullException
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.AwardResult
import tserver.plugins.extraction.shared.BoundPlayer
import tserver.plugins.extraction.shared.ChargeResult
import tserver.plugins.extraction.shared.ExtractionConfig
import tserver.plugins.extraction.shared.MatchOutcomeResult
import tserver.plugins.extraction.shared.RefundResult
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.time.Instant

class AccountStoreLedgerTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `pending limit rejects the whole outcome instead of discarding reward`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        val store = AccountStore(data, config().copy(pendingCap = 2))
        requireNotNull(store.ensurePlayer("uuid-limit", "Limit"))
        assertThrows(IllegalStateException::class.java) { store.recordWinAndAward("limit", "match", true, 3) }
        assertEquals(0L, store.account("limit")?.pending)
        assertEquals(0, store.account("limit")?.winsInRank)
        val result = store.recordWinAndAward("limit", "match", true, 2)
        assertInstanceOf(MatchOutcomeResult.Applied::class.java, result)
        assertEquals(2L, store.account("limit")?.pending)
        assertEquals(1, store.account("limit")?.winsInRank)
    }

    @Test
    fun `old match keys stay idempotent after newer keys and process restart`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        val store = AccountStore(data, config())
        val account = requireNotNull(store.ensurePlayer("uuid-ledger", "Ledger"))
        // 游民容量只有 3，开局资金会被容量截断；每局投入 1，便于验证多局交错。
        assertEquals(3L, account.coins)

        // A、B、A：旧实现只记住 B，重放 A 会再次扣款。
        assertInstanceOf(ChargeResult.Charged::class.java, store.charge("ledger", "match-a", 1))
        assertInstanceOf(ChargeResult.Charged::class.java, store.charge("ledger", "match-b", 1))
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, store.charge("ledger", "match-a", 1))
        assertEquals(1L, store.account("ledger")?.coins)

        // 旧键退款仍能找到原始金额，且重复退款不会二次入账。
        val refund = assertInstanceOf(RefundResult.Refunded::class.java, store.refund("ledger", "match-a"))
        assertEquals(1, refund.amount)
        assertEquals(2L, store.account("ledger")?.coins)
        assertInstanceOf(RefundResult.NotRefundable::class.java, store.refund("ledger", "match-a"))
        assertInstanceOf(ChargeResult.AlreadyRefunded::class.java, store.charge("ledger", "match-a", 1))

        // 奖励与胜场同样不能靠“再来一个更新的键”洗掉旧键。
        assertInstanceOf(AwardResult.Awarded::class.java, store.award("ledger", "match-a", 5))
        assertInstanceOf(AwardResult.Awarded::class.java, store.award("ledger", "match-b", 7))
        assertInstanceOf(AwardResult.AlreadySettled::class.java, store.award("ledger", "match-a", 5))
        assertEquals(12L, store.account("ledger")?.pending)

        store.recordWin("ledger", "match-a")
        store.recordWin("ledger", "match-b")
        store.recordWin("ledger", "match-a")
        assertEquals(2, store.account("ledger")?.winsInRank)

        // 新实例必须从磁盘恢复账本，而不是只靠进程内对象。
        val reopened = AccountStore(data, config())
        assertInstanceOf(ChargeResult.AlreadyRefunded::class.java, reopened.charge("ledger", "match-a", 1))
        assertInstanceOf(AwardResult.AlreadySettled::class.java, reopened.award("ledger", "match-a", 5))
        reopened.recordWin("ledger", "match-a")
        assertEquals(2, reopened.account("ledger")?.winsInRank)
        assertEquals(2L, reopened.account("ledger")?.coins)
        assertEquals(12L, reopened.account("ledger")?.pending)
    }

    @Test
    fun `recordWinAndAward commits both marks once and tolerates split legacy calls`() {
        val data = directory.resolve("atomic").resolve("tserver-search-withdraw")
        val store = AccountStore(data, config())
        requireNotNull(store.ensurePlayer("uuid-atomic", "Atomic"))

        val first = assertInstanceOf(
            MatchOutcomeResult.Applied::class.java,
            store.recordWinAndAward("atomic", "match-a", won = true, reward = 5),
        )
        assertTrue(first.winRecorded)
        assertTrue(first.awardRecorded)
        assertEquals(5L, first.awardedAmount)
        assertEquals(1, first.account.winsInRank)
        assertEquals(5L, first.account.pending)

        // 终局快照重放：胜场、奖励都不能再加。
        val replay = assertInstanceOf(
            MatchOutcomeResult.Applied::class.java,
            store.recordWinAndAward("atomic", "match-a", won = true, reward = 5),
        )
        assertFalse(replay.winRecorded)
        assertFalse(replay.awardRecorded)
        assertEquals(0L, replay.awardedAmount)
        assertEquals(1, replay.account.winsInRank)
        assertEquals(5L, replay.account.pending)

        // 失败方只发奖，不记胜场。
        val loss = assertInstanceOf(
            MatchOutcomeResult.Applied::class.java,
            store.recordWinAndAward("atomic", "match-b", won = false, reward = 2),
        )
        assertFalse(loss.winRecorded)
        assertTrue(loss.awardRecorded)
        assertEquals(2L, loss.awardedAmount)
        assertEquals(7L, loss.account.pending)

        // 兼容旧调用：先记录了一半时，原子入口只补另一半。
        store.recordWin("atomic", "match-win-first")
        val awardHalf = assertInstanceOf(
            MatchOutcomeResult.Applied::class.java,
            store.recordWinAndAward("atomic", "match-win-first", won = true, reward = 2),
        )
        assertFalse(awardHalf.winRecorded)
        assertTrue(awardHalf.awardRecorded)
        assertEquals(2, awardHalf.account.winsInRank)
        assertEquals(9L, awardHalf.account.pending)

        assertInstanceOf(AwardResult.Awarded::class.java, store.award("atomic", "match-award-first", 3))
        val winHalf = assertInstanceOf(
            MatchOutcomeResult.Applied::class.java,
            store.recordWinAndAward("atomic", "match-award-first", won = true, reward = 3),
        )
        assertTrue(winHalf.winRecorded)
        assertFalse(winHalf.awardRecorded)
        assertEquals(3, winHalf.account.winsInRank)
        assertEquals(12L, winHalf.account.pending)

        assertEquals(MatchOutcomeResult.Missing, store.recordWinAndAward("missing", "match-a", true, 1))

        val reopened = AccountStore(data, config())
        val durable = assertInstanceOf(
            MatchOutcomeResult.Applied::class.java,
            reopened.recordWinAndAward("atomic", "match-a", won = true, reward = 5),
        )
        assertFalse(durable.winRecorded)
        assertFalse(durable.awardRecorded)
        assertEquals(3, durable.account.winsInRank)
        assertEquals(12L, durable.account.pending)
    }

    @Test
    fun `TSW4 single-key fields migrate into the durable ledger`() {
        val data = directory.resolve("legacy4").resolve("tserver-search-withdraw")
        writeState(
            data,
            "TSW4",
            listOf(
                encode("uuid-legacy"),
                encode("legacy_user"),
                encode("Legacy"),
                "0",
                "7",
                "0",
                "2",
                "3",
                "",
                "",
                "",
                "",
                "",
                "",
                "",
                "-1",
                encode("match-a"),
                "3",
                encode("CHARGED"),
                encode("match-a"),
                encode("match-b"),
                "0",
            ),
        )

        val store = AccountStore(data, config())
        val account = requireNotNull(store.account("legacy_user"))
        assertEquals(7L, account.coins)
        assertEquals(2, account.winsInRank)

        // 迁移后的旧扣款仍可退款，且旧键不能被“新键之后的重放”绕过。
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, store.charge("legacy_user", "match-a", 3))
        val refund = assertInstanceOf(RefundResult.Refunded::class.java, store.refund("legacy_user", "match-a"))
        assertEquals(3, refund.amount)
        assertInstanceOf(AwardResult.AlreadySettled::class.java, store.award("legacy_user", "match-a", 4))
        store.recordWin("legacy_user", "match-b")
        assertEquals(2, store.account("legacy_user")?.winsInRank)

        assertInstanceOf(ChargeResult.Charged::class.java, store.charge("legacy_user", "match-c", 2))
        assertInstanceOf(ChargeResult.AlreadyRefunded::class.java, store.charge("legacy_user", "match-a", 3))

        // 第一次写回即升级为 TSW6；新格式仍保留全部旧键。
        val lines = Files.readAllLines(sharedDirectory(data).resolve("accounts.state"), StandardCharsets.UTF_8)
        assertEquals("TSW6", lines.first())
        assertEquals(23, lines[1].split('\t').size)
        val reopened = AccountStore(data, config())
        assertInstanceOf(ChargeResult.AlreadyRefunded::class.java, reopened.charge("legacy_user", "match-a", 3))
        assertInstanceOf(AwardResult.AlreadySettled::class.java, reopened.award("legacy_user", "match-a", 4))
        assertEquals(2, reopened.account("legacy_user")?.winsInRank)
    }

    @Test
    fun `TSW1 to TSW3 files remain readable and seed old keys`() {
        val tsw3 = directory.resolve("legacy3").resolve("tserver-search-withdraw")
        writeState(
            tsw3,
            "TSW3",
            listOf(
                encode("uuid-tsw3"), encode("tsw3_user"), encode("TSW3"), "0", "7", "0", "1", "3",
                "", "", "", "", "", "", "", "-1",
                encode("m3"), "2", encode("CHARGED"), encode("m3"), encode("w3"),
            ),
        )
        val store3 = AccountStore(tsw3, config())
        assertEquals(1, store3.account("tsw3_user")?.winsInRank)
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, store3.charge("tsw3_user", "m3", 2))
        assertInstanceOf(AwardResult.AlreadySettled::class.java, store3.award("tsw3_user", "m3", 1))
        store3.recordWin("tsw3_user", "w3")
        assertEquals(1, store3.account("tsw3_user")?.winsInRank)

        val tsw2 = directory.resolve("legacy2").resolve("tserver-search-withdraw")
        writeState(
            tsw2,
            "TSW2",
            listOf(
                encode("uuid-tsw2"), encode("tsw2_user"), encode("TSW2"), "0", "7", "0", "3",
                "",
                "", "", "", "", "", "", "-1",
                encode("m2"), "2", encode("CHARGED"), encode("m2"),
            ),
        )
        val store2 = AccountStore(tsw2, config())
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, store2.charge("tsw2_user", "m2", 2))
        assertInstanceOf(AwardResult.AlreadySettled::class.java, store2.award("tsw2_user", "m2", 1))

        val tsw1 = directory.resolve("legacy1").resolve("tserver-search-withdraw")
        writeState(
            tsw1,
            "TSW1",
            listOf(
                encode("tsw1_user"), "7", "2", encode("m1"), encode("m1"),
                "", "", "", "", "", "", "", "-1", "2", encode("CHARGED"),
            ),
        )
        val store1 = AccountStore(tsw1, config())
        assertNotNull(store1.account("tsw1_user"))
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, store1.charge("tsw1_user", "m1", 2))
        assertInstanceOf(AwardResult.AlreadySettled::class.java, store1.award("tsw1_user", "m1", 1))
    }

    @Test
    fun `ledger full rejects new keys without evicting old keys`() {
        val data = directory.resolve("quota").resolve("tserver-search-withdraw")
        val store = AccountStore(data, config())
        requireNotNull(store.ensurePlayer("uuid-quota", "Quota"))
        repeat(128) { index -> store.recordWin("quota", "key-$index") }

        val full = requireNotNull(store.ledgerStatus("quota"))
        assertEquals(128, full.used)
        assertEquals(0, full.remaining)
        assertTrue(full.full)
        assertEquals(128, store.account("quota")?.winsInRank)

        // 最早的键仍在账本里：重放不记胜，也不会被静默挤出。
        store.recordWin("quota", "key-0")
        assertEquals(128, store.account("quota")?.winsInRank)

        // 新键必须显式失败，且失败前不能改动资金/待结算/胜场。
        assertThrows(AccountLedgerFullException::class.java) {
            store.recordWin("quota", "key-overflow")
        }
        assertThrows(AccountLedgerFullException::class.java) {
            store.charge("quota", "key-overflow", 1)
        }
        assertThrows(AccountLedgerFullException::class.java) {
            store.award("quota", "key-overflow", 5)
        }
        assertInstanceOf(
            MatchOutcomeResult.LedgerFull::class.java,
            store.recordWinAndAward("quota", "key-overflow", won = true, reward = 5),
        )
        assertEquals(128, store.account("quota")?.winsInRank)
        assertEquals(3L, store.account("quota")?.coins)
        assertEquals(0L, store.account("quota")?.pending)

        // 已有键即使账本满，仍可补齐缺失的奖励/扣款。
        assertInstanceOf(AwardResult.Awarded::class.java, store.award("quota", "key-0", 5))
        assertInstanceOf(ChargeResult.Charged::class.java, store.charge("quota", "key-0", 1))
        assertEquals(5L, store.account("quota")?.pending)
        assertEquals(2L, store.account("quota")?.coins)

        // 重启后仍是满额状态，最早的键继续受保护，新键继续被拒。
        val reopened = AccountStore(data, config())
        assertEquals(128, reopened.ledgerStatus("quota")?.used)
        reopened.recordWin("quota", "key-0")
        assertEquals(128, reopened.account("quota")?.winsInRank)
        assertThrows(AccountLedgerFullException::class.java) {
            reopened.award("quota", "key-overflow", 5)
        }
    }

    @Test
    fun `state commit fails closed when atomic replacement is unavailable`() {
        val data = directory.resolve("atomic-failure").resolve("tserver-search-withdraw")
        val store = AccountStore(data, config())
        requireNotNull(store.ensurePlayer("uuid-before", "Before"))
        val stateFile = sharedDirectory(data).resolve("accounts.state")
        val before = Files.readAllBytes(stateFile)

        val failing = AccountStore(
            data,
            config(),
            atomicMove = { source, target ->
                throw AtomicMoveNotSupportedException(source.toString(), target.toString(), "injected")
            },
        )
        assertThrows(AtomicMoveNotSupportedException::class.java) {
            failing.ensurePlayer("uuid-after", "After")
        }

        assertTrue(before.contentEquals(Files.readAllBytes(stateFile)))
        val reopened = AccountStore(data, config())
        assertNotNull(reopened.accountByUuid("uuid-before"))
        assertEquals(null, reopened.accountByUuid("uuid-after"))
    }

    @Test
    fun `TSW6 snapshot exports a TSW3 rollback file without changing live state`() {
        val data = directory.resolve("rollback").resolve("tserver-search-withdraw")
        val store = AccountStore(data, config(defaultSpend = 2), clock = { Instant.ofEpochSecond(1_700_000_000) })
        requireNotNull(store.ensurePlayer("uuid-rollback", "Rollback"))
        assertInstanceOf(
            tserver.plugins.extraction.shared.RegisterResult.Created::class.java,
            store.register("uuid-rollback", "Rollback", "secret1"),
        )
        assertInstanceOf(ChargeResult.Charged::class.java, store.charge("rollback", "match-a", 1))
        assertInstanceOf(AwardResult.Awarded::class.java, store.award("rollback", "match-pending", 4))
        store.recordWin("rollback", "match-a")
        val bindingCode = requireNotNull(store.issueBindingCode("rollback"))
        assertInstanceOf(
            tserver.plugins.extraction.shared.BindResult.Bound::class.java,
            store.bind(bindingCode, BoundPlayer("session-1", "player-1", "Rollback", 1)),
        )

        val liveState = sharedDirectory(data).resolve("accounts.state")
        val liveBefore = Files.readAllBytes(liveState)
        val exported = store.exportTsw3Snapshot()

        assertTrue(exported.startsWith(sharedDirectory(data).resolve("exports")))
        assertTrue(liveBefore.contentEquals(Files.readAllBytes(liveState)))
        val lines = Files.readAllLines(exported, StandardCharsets.UTF_8)
        assertEquals("TSW3", lines.first())
        val exportedFields = lines[1].split('\t')
        assertEquals(21, exportedFields.size)
        assertEquals("rollback", decode(exportedFields[1]))
        assertEquals("2", exportedFields[4])
        assertEquals("4", exportedFields[5])
        assertTrue(exportedFields[9].isNotEmpty(), "TSW3 必须保留密码摘要")
        assertEquals("session-1", decode(exportedFields[12]))
        assertEquals("player-1", decode(exportedFields[13]))
        assertEquals("1", exportedFields[15])

        val downgraded = directory.resolve("downgraded").resolve("tserver-search-withdraw")
        Files.createDirectories(sharedDirectory(downgraded))
        Files.copy(exported, sharedDirectory(downgraded).resolve("accounts.state"))
        val reopened = AccountStore(downgraded, config())
        val account = requireNotNull(reopened.account("rollback"))
        assertEquals(2L, account.coins)
        assertEquals(4L, account.pending)
        assertEquals(1, account.winsInRank)
        assertTrue(account.hasPassword)
        assertEquals(BoundPlayer("session-1", "player-1", "Rollback", 1), account.boundPlayer)
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, reopened.charge("rollback", "match-a", 1))
    }

    private fun writeState(data: Path, header: String, fields: List<String>) {
        val directory = sharedDirectory(data)
        Files.createDirectories(directory)
        Files.writeString(
            directory.resolve("accounts.state"),
            header + "\n" + fields.joinToString("\t") + "\n",
            StandardCharsets.UTF_8,
        )
    }

    private fun sharedDirectory(data: Path): Path = ExtractionConfig.sharedDirectory(data)

    private fun encode(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decode(value: String): String =
        String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8)

    private fun config(startingCoins: Long = 10, defaultSpend: Int = 0): ExtractionConfig = ExtractionConfig(
        startingCoins = startingCoins,
        maxSpend = 10,
        mineRewardCoins = 1,
        defaultSpend = defaultSpend,
        extractorTypes = setOf("extractor", "extractorT2"),
        deployTypeKey = "swDeployPad",
        actionPrefix = "csw",
        bindingCodeMinutes = 10,
        sessionMinutes = 60,
        maxAccounts = 100,
        passwordIterations = 1_000,
    )
}
