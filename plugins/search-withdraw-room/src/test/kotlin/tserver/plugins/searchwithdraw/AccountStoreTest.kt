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
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AccountStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `guest identity registration login and idempotent match accounting persist`() {
        var now = Instant.parse("2026-10-26T10:00:00Z")
        val pluginData = directory.resolve("plugins").resolve("tserver-search-withdraw")
        val config = config()
        val store = AccountStore(pluginData, config, clock = { now })

        // 首次进服：没有密码时自动建立游民账号，容量只有 3，所以初始金币被容量截断。
        val guest = requireNotNull(store.ensurePlayer("uuid-tester", "Tester"))
        assertEquals("游民", guest.rank)
        assertEquals(3L, guest.coins)
        assertEquals(3L, guest.capacity)
        assertFalse(guest.hasPassword)
        // 同一个客户端指纹再次进服不会新建账号，只更新显示名。
        assertEquals("tester", store.ensurePlayer("uuid-tester", "Tester2")?.username)

        // 设置密码即晋升为士兵，容量从 3 变成 10。
        val created = assertInstanceOf(
            RegisterResult.Created::class.java,
            store.register("uuid-tester", "Tester", "password1"),
        )
        assertEquals("士兵", created.account.rank)
        assertEquals(10L, created.account.capacity)
        assertInstanceOf(RegisterResult.AlreadyExists::class.java, store.register("uuid-tester", "Tester", "other1pass"))
        assertInstanceOf(LoginResult.Invalid::class.java, store.login("uuid-tester", "wrong-password"))
        assertInstanceOf(LoginResult.Success::class.java, store.login("uuid-tester", "password1"))
        assertInstanceOf(LoginResult.Success::class.java, store.loginByUsername("tester", "password1"))
        assertInstanceOf(LoginResult.Invalid::class.java, store.loginByUsername("tester", "wrong-password"))

        assertEquals(3, store.setSpend("tester", 3)?.matchSpend)
        val code = requireNotNull(store.issueBindingCode("tester"))
        val bound = assertInstanceOf(BindResult.Bound::class.java, store.bind(
            code,
            BoundPlayer("session-a", "player-a", "Tester", 2),
        ))
        assertEquals("tester", bound.account.username)
        assertEquals(2, bound.account.boundPlayer?.slot)
        assertInstanceOf(BindResult.InvalidCode::class.java, store.bind(
            code,
            BoundPlayer("session-a", "player-a", "Tester", 2),
        ))

        val match = "session-a:1:1"
        val charged = assertInstanceOf(ChargeResult.Charged::class.java, store.charge("tester", match, 3))
        assertEquals(0L, charged.account.coins)
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, store.charge("tester", match, 3))
        val refunded = assertInstanceOf(RefundResult.Refunded::class.java, store.refund("tester", match))
        assertEquals(3L, refunded.account.coins)
        assertInstanceOf(RefundResult.NotRefundable::class.java, store.refund("tester", match))

        val award = assertInstanceOf(AwardResult.Awarded::class.java, store.award("tester", match, 4))
        assertEquals(7L, award.account.coins)
        assertInstanceOf(AwardResult.AlreadySettled::class.java, store.award("tester", match, 4))

        // 超出容量的收入进滞纳，滞纳有上限 10，再多就丢弃；滞纳不能消费。
        val overflowed = assertInstanceOf(AwardResult.Awarded::class.java, store.award("tester", "m2", 100))
        assertEquals(10L, overflowed.account.coins)
        assertEquals(10L, overflowed.account.overflow)
        val spent = assertInstanceOf(ChargeResult.Charged::class.java, store.charge("tester", "m3", 10))
        assertEquals(0L, spent.account.coins)
        assertEquals(10L, spent.account.overflow)

        // 晋升把滞纳回流到新容量。
        val promoted = assertInstanceOf(
            PromoteResult.Promoted::class.java,
            store.promote("tester", "铁锈元帅"),
        )
        assertEquals("士兵", promoted.previousRank)
        assertEquals("铁锈元帅", promoted.account.rank)
        assertEquals(10L, promoted.account.coins)
        assertEquals(0L, promoted.account.overflow)
        assertInstanceOf(PromoteResult.UnknownRank::class.java, store.promote("tester", "宇宙大将军"))

        // 新实例重新读取同一共享文件，确认绑定和金币没有只留在内存。
        val reopened = AccountStore(pluginData, config, clock = { now })
        val account = requireNotNull(reopened.account("tester"))
        assertEquals(10L, account.coins)
        assertEquals(3, account.matchSpend)
        assertEquals("player-a", account.boundPlayer?.playerId)
        assertEquals("铁锈元帅", account.rank)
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
                        .register("uuid-$index", "user_$index", "password1")
                }
            }
            futures.forEach { assertInstanceOf(RegisterResult.Created::class.java, it.get(10, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(27, first.accountCountForTest())
        assertNotNull(second.account("user_24"))
        assertNull(second.account("missing"))
        assertTrue(first.account("poor_player")!!.coins == 1L)
    }

    private fun config(startingCoins: Long = 10): ExtractionConfig = ExtractionConfig(
        startingCoins = startingCoins,
        maxSpend = 10,
        mineRewardCoins = 1,
        extractorTypes = setOf("extractor", "extractorT2"),
        deployTypeKey = "swDeployPad",
        actionPrefix = "csw",
        bindingCodeMinutes = 10,
        sessionMinutes = 60,
        maxAccounts = 100,
        passwordIterations = 1_000,
    )
}
