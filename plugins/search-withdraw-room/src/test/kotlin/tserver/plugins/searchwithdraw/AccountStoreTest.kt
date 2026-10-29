package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.AwardResult
import tserver.plugins.extraction.shared.BindResult
import tserver.plugins.extraction.shared.BoundPlayer
import tserver.plugins.extraction.shared.ChargeResult
import tserver.plugins.extraction.shared.ExtractionConfig
import tserver.plugins.extraction.shared.LoginResult
import tserver.plugins.extraction.shared.PromoteResult
import tserver.plugins.extraction.shared.RefundResult
import tserver.plugins.extraction.shared.RegisterResult
import tserver.plugins.extraction.shared.SettleResult
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AccountStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `guest plays immediately and promotion absorbs the overflow pool`() {
        var now = Instant.parse("2026-10-26T10:00:00Z")
        val pluginData = directory.resolve("plugins").resolve("tserver-search-withdraw")
        val config = config()
        val store = AccountStore(pluginData, config, clock = { now })

        // 进服即建档：游民容量 10，初始资金 10，没有任何门槛。
        val guest = requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        assertEquals("游民", guest.rank)
        assertEquals(10L, guest.coins)
        assertEquals(10L, guest.capacity)
        assertEquals(0L, guest.pending)
        assertEquals(3, guest.winsNeeded)
        assertEquals("士兵", guest.nextRank)
        assertFalse(guest.hasPassword)
        // 同一个客户端指纹再次进服不新建账号，只更新显示名。
        assertEquals("tester", requireNotNull(store.ensurePlayer("uuid-tester", "Tester2")).username)

        // 设密码只建立凭证，不直接晋级：晋级要看胜场。
        val registered = assertInstanceOf(
            RegisterResult.Created::class.java,
            store.register("uuid-tester", "Tester", "abc123"),
        )
        assertTrue(registered.account.hasPassword)
        assertEquals("游民", registered.account.rank)
        assertInstanceOf(RegisterResult.AlreadyExists::class.java, store.register("uuid-tester", "Tester", "other1"))
        assertInstanceOf(LoginResult.Invalid::class.java, store.login("uuid-tester", "wrong1"))
        assertInstanceOf(LoginResult.Success::class.java, store.login("uuid-tester", "abc123"))
        assertInstanceOf(LoginResult.Success::class.java, store.loginByUsername("tester", "abc123"))

        // 密码太短会被拒绝（下限 6 位）。
        assertInstanceOf(
            RegisterResult.Invalid::class.java,
            store.register("uuid-short", "Short", "12345"),
        )

        // 打一局：先扣资金，奖励进待结算而不是直接进钱包。
        assertEquals(3, store.setSpend("tester", 3)?.matchSpend)
        val match = "session-a:1:1"
        val charged = assertInstanceOf(ChargeResult.Charged::class.java, store.charge("tester", match, 3))
        assertEquals(7L, charged.account.coins)
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, store.charge("tester", match, 3))
        val refunded = assertInstanceOf(RefundResult.Refunded::class.java, store.refund("tester", match))
        assertEquals(10L, refunded.account.coins)
        assertInstanceOf(RefundResult.NotRefundable::class.java, store.refund("tester", match))

        val award = assertInstanceOf(AwardResult.Awarded::class.java, store.award("tester", match, 4))
        assertEquals(10L, award.account.coins)
        assertEquals(4L, award.account.pending)
        assertInstanceOf(AwardResult.AlreadySettled::class.java, store.award("tester", match, 4))

        // 资金已满容量，此时自动结算只能把收益留在溢出池。
        val stuck = assertInstanceOf(SettleResult.Settled::class.java, store.settle("tester"))
        assertEquals(0L, stuck.amount)
        assertEquals(4L, stuck.account.pending)

        // 胜场记录幂等，攒够 3 场后结算即可晋级，容量变大后溢出自动入账。
        store.recordWin("tester", "m1")
        store.recordWin("tester", "m1")
        assertEquals(1, store.account("tester")?.winsInRank)
        store.recordWin("tester", "m2")
        store.recordWin("tester", "m3")
        assertEquals(3, store.account("tester")?.winsInRank)
        assertTrue(store.account("tester")!!.canPromote)

        val settled = assertInstanceOf(SettleResult.Settled::class.java, store.settle("tester"))
        assertEquals(listOf("游民"), settled.promotions)
        assertEquals("士兵", settled.account.rank)
        assertEquals(12L, settled.account.capacity)
        assertEquals(12L, settled.account.coins)
        assertEquals(2L, settled.account.pending)
        assertEquals(0, settled.account.winsInRank)

        // 绑定码仍可用于换机。
        val code = requireNotNull(store.issueBindingCode("tester"))
        val bound = assertInstanceOf(BindResult.Bound::class.java, store.bind(
            code,
            BoundPlayer("session-a", "player-a", "Tester", 2),
        ))
        assertEquals(2, bound.account.boundPlayer?.slot)
        assertInstanceOf(BindResult.InvalidCode::class.java, store.bind(
            code,
            BoundPlayer("session-a", "player-a", "Tester", 2),
        ))

        // 控制台强制改档会清空当前档位胜场并立刻结算。
        val promoted = assertInstanceOf(PromoteResult.Promoted::class.java, store.promote("tester", "铁锈元帅"))
        assertEquals("士兵", promoted.previousRank)
        assertEquals(44L, promoted.account.capacity)
        assertInstanceOf(PromoteResult.UnknownRank::class.java, store.promote("tester", "宇宙大将军"))

        // 新实例重新读取同一共享文件，确认状态没有只留在内存。
        val reopened = AccountStore(pluginData, config, clock = { now })
        val account = requireNotNull(reopened.account("tester"))
        assertEquals("铁锈元帅", account.rank)
        assertEquals(14L, account.coins)
        assertEquals(3, account.matchSpend)
        assertEquals("player-a", account.boundPlayer?.playerId)
        assertEquals("Tester", account.displayName)

        now = now.plusSeconds(601)
        val expired = requireNotNull(store.issueBindingCode("tester"))
        now = now.plusSeconds(601)
        assertInstanceOf(BindResult.ExpiredCode::class.java, store.bind(
            expired,
            BoundPlayer("session-b", "player-b", "Other", 3),
        ))
    }

    @Test
    fun `duplicate display names get unique slugs and concurrent writers do not lose records`() {
        val pluginData = directory.resolve("concurrent").resolve("plugin")
        val config = config(startingCoins = 1)
        val first = AccountStore(pluginData, config)
        val poor = requireNotNull(first.ensurePlayer("uuid-poor", "Poor Player"))
        assertEquals("poor_player", poor.username)
        assertEquals(1L, poor.coins)
        val insufficient = assertInstanceOf(
            ChargeResult.Insufficient::class.java,
            first.charge("poor_player", "m1", 2),
        )
        assertEquals(1L, insufficient.account.coins)

        // 同名但不同客户端身份：别名自动加后缀，不会串号。
        assertEquals("tester", requireNotNull(first.ensurePlayer("uuid-a", "Tester")).username)
        assertEquals("tester_2", requireNotNull(first.ensurePlayer("uuid-b", "Tester")).username)

        val second = AccountStore(pluginData, config)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val futures = (1..24).map { index ->
                pool.submit<RegisterResult> {
                    (if (index % 2 == 0) first else second)
                        .register("uuid-$index", "user_$index", "abc123")
                }
            }
            futures.forEach { assertInstanceOf(RegisterResult.Created::class.java, it.get(10, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(27, first.accountCountForTest())
        assertNotNull(second.account("user_24"))
        assertNull(second.account("missing"))
        assertEquals(1L, first.account("poor_player")?.coins)
    }

    @Test
    fun `new account starts with default spend capped by coins`() {
        val data = directory.resolve("plugins").resolve("tserver-search-withdraw")
        val store = AccountStore(data, config(defaultSpend = 3))
        val account = requireNotNull(store.ensurePlayer("uuid-default-spend", "新人"))
        assertEquals(3, account.matchSpend)

        val poorData = directory.resolve("poor").resolve("tserver-search-withdraw")
        val poor = AccountStore(poorData, config(startingCoins = 2, defaultSpend = 3))
        assertEquals(2, requireNotNull(poor.ensurePlayer("uuid-poor", "新人")).matchSpend)
    }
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
