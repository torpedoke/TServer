package tserver.plugins.extraction.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.storage.SqlValue

class AccountOperationPlannerTest {
    @Test
    fun `pending settlement applies rank capacity and carries remainder forward`() {
        val config = config()
        val state = state(coins = 2, pending = 15, wins = 3)

        val (plan, values) = AccountOperationPlanner.settlePendingPlan(
            operationKey = "settle-operation-0001",
            state = state,
            config = config,
            configDigest = CoreConfigurationCodec.digest(config),
        )

        assertEquals(8, values.creditedAmount)
        assertEquals(7, values.pending)
        assertEquals(10, values.coins)
        assertEquals(1, values.rankIndex)
        assertEquals(listOf("rank0"), values.promotions)
        assertTrue(plan.request.steps.first().command.sql.contains("UPDATE account_state_v2"))
    }

    @Test
    fun `charge records an insufficient attempt without moving coins`() {
        val config = config()
        val state = state(coins = 2)
        val plan = AccountOperationPlanner.chargePlan(
            "charge-operation-0001",
            state,
            config,
            CoreConfigurationCodec.digest(config),
            "match-1",
            5,
        )

        assertEquals("INSUFFICIENT", plan.resultState)
        assertTrue(plan.request.steps[0].command.sql.contains("SET version = version + 1"))
        assertEquals(SqlValue.Text("INSUFFICIENT"), plan.request.steps[1].command.bindings[6])
    }

    @Test
    fun `refund restores exactly the charge and marks the charge refunded`() {
        val config = config()
        val state = state(coins = 2)
        val plan = AccountOperationPlanner.refundPlan(
            "refund-operation-0001",
            state,
            config,
            CoreConfigurationCodec.digest(config),
            "match-1",
            5,
            "charge-digest",
        )

        assertEquals(4, plan.request.steps.size)
        assertTrue(plan.request.steps[1].command.sql.contains("UPDATE account_ledger_v2"))
        assertEquals(SqlValue.Text("REFUNDED"), plan.request.steps[1].command.bindings[0])
        assertEquals(SqlValue.Text("CHARGE"), plan.request.steps[1].command.bindings[3])
        assertEquals(SqlValue.Integer(5), plan.request.steps[0].command.bindings[0])
    }

    @Test
    fun `configured max spend is enforced by the planner`() {
        val config = config(maxSpend = 4)
        assertThrows(IllegalArgumentException::class.java) {
            AccountOperationPlanner.chargePlan(
                "charge-operation-0002",
                state(),
                config,
                CoreConfigurationCodec.digest(config),
                "match-1",
                5,
            )
        }
    }

    @Test
    fun `configuration supports two through sixteen ranks and preserves limits`() {
        val two = config(rankCount = 2, pendingCap = 77)
        val sixteen = config(rankCount = 16, pendingCap = 88, maxSpend = 7)
        assertEquals(2, CoreConfigurationCodec.decode(CoreConfigurationCodec.encode(two)).copiedRanks.size)
        assertEquals(16, CoreConfigurationCodec.decode(CoreConfigurationCodec.encode(sixteen)).copiedRanks.size)
        assertEquals(88, CoreConfigurationCodec.decode(CoreConfigurationCodec.encode(sixteen)).pendingCap)
        assertEquals(7, CoreConfigurationCodec.decode(CoreConfigurationCodec.encode(sixteen)).maxSpend)
        assertThrows(IllegalArgumentException::class.java) { config(rankCount = 17) }
    }

    @Test
    fun `configuration transactions use version compare and swap`() {
        val initial = CoreConfigurationCodec.configureTransaction("config-operation-0001", config(), expectedVersion = 0)
        assertTrue(initial.steps.first().command.sql.contains("ON CONFLICT(id) DO NOTHING"))

        val update = CoreConfigurationCodec.configureTransaction("config-operation-0002", config(), expectedVersion = 7)
        assertTrue(update.steps.first().command.sql.contains("WHERE id = 1 AND config_version = ?"))
        assertEquals(SqlValue.Integer(7), update.steps.first().command.bindings.single())
        assertTrue(update.steps.last().command.sql.contains("WHERE id = 1 AND config_version = ?"))
        assertEquals(SqlValue.Integer(7), update.steps.last().command.bindings.last())
    }

    @Test
    fun `registration requests remain byte stable and do not contain the password`() {
        val config = config()
        val request = AccountEnsureRequest(
            operationKey = "ensure-operation-0003",
            accountId = "account-a",
            identityKey = "identity-a",
            alias = "Alpha_User",
            displayName = "Alpha User",
        )
        val account = requireNotNull(AccountIdentityPolicy.canonicalize(request, config))
        val first = AccountPlanner.ensureTransaction(account)
        val second = AccountPlanner.ensureTransaction(account)

        assertArrayEquals(
            CanonicalTransactionCodec.encode(first),
            CanonicalTransactionCodec.encode(second),
        )
        assertEquals("alpha_user", account.alias)
        assertTrue(first.steps.first().command.sql.contains("unixepoch()"))
    }

    @Test
    fun `credential persistence payload contains derived hash not plaintext password`() {
        val config = config()
        val password = "Secret123"
        val salt = CredentialPolicy.saltFor("register-operation-0002")
        val hash = CredentialPolicy.hash(password, salt, config.passwordIterations)
        val request = RegisterAccountRequest(
            operationKey = "register-operation-0002",
            accountId = "account-a",
            identityKey = "identity-a",
            alias = "alpha_user",
            displayName = "Alpha User",
            password = password,
        )
        val account = requireNotNull(AccountIdentityPolicy.canonicalize(request, config, salt, hash))
        val bytes = CanonicalTransactionCodec.encode(AccountOperationPlanner.registerPlan(account, configDigest = "a".repeat(64)).request)

        assertTrue(hash.contentEquals(CredentialPolicy.hash(password, salt, config.passwordIterations)))
        assertTrue(!String(bytes, Charsets.UTF_8).contains(password))
    }

    private fun state(
        coins: Long = 3,
        pending: Long = 0,
        wins: Int = 0,
    ) = AccountStateSnapshot(
        accountId = "account-a",
        identityKey = "identity-a",
        alias = "alpha_user",
        displayName = "Alpha User",
        credentialSalt = byteArrayOf(),
        credentialHash = byteArrayOf(),
        credentialIterations = 0,
        rankIndex = 0,
        coins = coins,
        pending = pending,
        winsInRank = wins,
        matchSpend = 0,
        webAuthUntil = 0,
        version = 4,
        updatedAt = 10,
    )

    private fun config(
        rankCount: Int = 3,
        pendingCap: Long = 50,
        maxSpend: Int = 10,
    ): CoreEconomyConfig {
        val ranks = (0 until rankCount).map { index ->
            RankPolicy(
                name = "rank$index",
                capacity = if (index == 0) 3 else index * 10L,
                winsRequired = if (index == rankCount - 1) 0 else index + 1,
            )
        }
        return CoreEconomyConfig(
            ranks = ranks,
            pendingCap = pendingCap,
            maxSpend = maxSpend,
            startingCoins = 10,
            defaultSpend = minOf(10, maxSpend),
            passwordIterations = 1_000,
        )
    }
}
