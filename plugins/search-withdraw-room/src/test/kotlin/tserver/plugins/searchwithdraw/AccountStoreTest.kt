package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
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
    fun `registration login spend binding and idempotent match accounting persist`() {
        var now = Instant.parse("2026-10-26T10:00:00Z")
        val pluginData = directory.resolve("plugins").resolve("tserver-search-withdraw")
        val config = config()
        val store = AccountStore(pluginData, config, clock = { now })

        val created = assertInstanceOf(RegisterResult.Created::class.java, store.register("tester_1", "password1"))
        assertEquals(10L, created.account.coins)
        assertInstanceOf(LoginResult.Invalid::class.java, store.login("tester_1", "wrong-password"))
        assertInstanceOf(LoginResult.Success::class.java, store.login("tester_1", "password1"))

        assertEquals(3, store.setSpend("tester_1", 3)?.matchSpend)
        val code = requireNotNull(store.issueBindingCode("tester_1"))
        val bound = assertInstanceOf(BindResult.Bound::class.java, store.bind(
            code,
            BoundPlayer("session-a", "player-a", "Tester", 2),
        ))
        assertEquals("tester_1", bound.account.username)
        assertEquals(2, bound.account.boundPlayer?.slot)
        assertInstanceOf(BindResult.InvalidCode::class.java, store.bind(
            code,
            BoundPlayer("session-a", "player-a", "Tester", 2),
        ))

        val match = "session-a:1:1"
        val charged = assertInstanceOf(ChargeResult.Charged::class.java, store.charge("tester_1", match, 3))
        assertEquals(7L, charged.account.coins)
        assertInstanceOf(ChargeResult.AlreadyCharged::class.java, store.charge("tester_1", match, 3))
        val refunded = assertInstanceOf(RefundResult.Refunded::class.java, store.refund("tester_1", match))
        assertEquals(10L, refunded.account.coins)
        assertInstanceOf(RefundResult.NotRefundable::class.java, store.refund("tester_1", match))

        val award = assertInstanceOf(AwardResult.Awarded::class.java, store.award("tester_1", match, 4))
        assertEquals(14L, award.account.coins)
        assertInstanceOf(AwardResult.AlreadySettled::class.java, store.award("tester_1", match, 4))

        // 新实例重新读取同一共享文件，确认绑定和金币没有只留在内存。
        val reopened = AccountStore(pluginData, config, clock = { now })
        val account = requireNotNull(reopened.account("tester_1"))
        assertEquals(14L, account.coins)
        assertEquals(3, account.matchSpend)
        assertEquals("player-a", account.boundPlayer?.playerId)

        now = now.plusSeconds(601)
        val expired = requireNotNull(store.issueBindingCode("tester_1"))
        now = now.plusSeconds(601)
        assertInstanceOf(BindResult.ExpiredCode::class.java, store.bind(
            expired,
            BoundPlayer("session-b", "player-b", "Other", 3),
        ))
    }

    @Test
    fun `insufficient charge does not spend coins and concurrent writers do not lose records`() {
        val pluginData = directory.resolve("concurrent").resolve("plugin")
        val config = config(startingCoins = 1)
        val first = AccountStore(pluginData, config)
        assertInstanceOf(RegisterResult.Created::class.java, first.register("poor_player", "password1"))
        val insufficient = assertInstanceOf(
            ChargeResult.Insufficient::class.java,
            first.charge("poor_player", "m1", 2),
        )
        assertEquals(1L, insufficient.account.coins)

        val second = AccountStore(pluginData, config)
        val pool = Executors.newFixedThreadPool(6)
        try {
            val futures = (1..24).map { index ->
                pool.submit<RegisterResult> {
                    (if (index % 2 == 0) first else second).register("user_$index", "password1")
                }
            }
            futures.forEach { assertInstanceOf(RegisterResult.Created::class.java, it.get(10, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(25, first.accountCountForTest())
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
