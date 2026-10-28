package tserver.plugins.extraction.core

import tserver.api.storage.MutationKey
import tserver.api.storage.RowExpectation
import tserver.api.storage.SqlCommand
import tserver.api.storage.SqlValue
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionStep
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale

internal data class CanonicalAccount(
    val operationKey: String,
    val accountId: String,
    val identityKey: String,
    val alias: String,
    val displayName: String,
    val credentialSalt: ByteArray,
    val credentialHash: ByteArray,
    val credentialIterations: Int,
    val rankIndex: Int,
    val rankCapacity: Long,
    val coins: Long,
    val matchSpend: Int,
)

internal object AccountIdentityPolicy {
    private val USERNAME = Regex("[a-z0-9_]{3,24}")

    fun canonicalize(
        request: AccountEnsureRequest,
        config: CoreEconomyConfig,
    ): CanonicalAccount? = canonicalize(
        operationKey = request.operationKey,
        accountId = request.accountId,
        identityKey = request.identityKey,
        alias = request.alias,
        displayName = request.displayName,
        config = config,
        credentialSalt = byteArrayOf(),
        credentialHash = byteArrayOf(),
        credentialIterations = 0,
    )

    fun canonicalize(
        request: RegisterAccountRequest,
        config: CoreEconomyConfig,
        credentialSalt: ByteArray,
        credentialHash: ByteArray,
    ): CanonicalAccount? = canonicalize(
        operationKey = request.operationKey,
        accountId = request.accountId,
        identityKey = request.identityKey,
        alias = request.alias,
        displayName = request.displayName,
        config = config,
        credentialSalt = credentialSalt,
        credentialHash = credentialHash,
        credentialIterations = config.passwordIterations,
    )

    fun canonicalize(
        request: RegisterAccountRequest,
        config: CoreEconomyConfig,
    ): CanonicalAccount? = canonicalize(
        operationKey = request.operationKey,
        accountId = request.accountId,
        identityKey = request.identityKey,
        alias = request.alias,
        displayName = request.displayName,
        config = config,
        credentialSalt = byteArrayOf(),
        credentialHash = byteArrayOf(),
        credentialIterations = 0,
    )

    private fun canonicalize(
        operationKey: String,
        accountId: String,
        identityKey: String,
        alias: String,
        displayName: String,
        config: CoreEconomyConfig,
        credentialSalt: ByteArray,
        credentialHash: ByteArray,
        credentialIterations: Int,
    ): CanonicalAccount? {
        val normalizedAccountId = accountId.trim().takeIf {
            it.length in 1..128 && it.none(Character::isISOControl)
        } ?: return null
        val normalizedIdentity = identityKey.trim().takeIf {
            it.length in 1..128 && it.none(Character::isISOControl)
        } ?: return null
        val normalizedAlias = alias.trim().lowercase(Locale.ROOT)
            .takeIf { it.matches(USERNAME) } ?: return null
        val normalizedDisplay = buildString {
            displayName.forEach { append(if (Character.isISOControl(it)) ' ' else it) }
        }.replace(Regex("\\s+"), " ").trim().take(32).ifEmpty { "\u672a\u77e5\u73a9\u5bb6" }
        val guestRank = config.copiedRanks[EconomyRules.GUEST_RANK_INDEX]
        val initialCoins = minOf(config.startingCoins, guestRank.capacity)
        val initialSpend = minOf(
            config.defaultSpend,
            config.maxSpend,
            initialCoins.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
        return CanonicalAccount(
            operationKey = operationKey,
            accountId = normalizedAccountId,
            identityKey = normalizedIdentity,
            alias = normalizedAlias,
            displayName = normalizedDisplay,
            credentialSalt = credentialSalt.copyOf(),
            credentialHash = credentialHash.copyOf(),
            credentialIterations = credentialIterations,
            rankIndex = EconomyRules.GUEST_RANK_INDEX,
            rankCapacity = guestRank.capacity,
            coins = initialCoins,
            matchSpend = initialSpend,
        )
    }
}

internal object AccountPlanner {
    fun ensureTransaction(account: CanonicalAccount): TransactionRequest =
        request("account.ensure", account.operationKey, insertCommands(account))

    fun registerTransaction(account: CanonicalAccount): TransactionRequest =
        request("account.register", account.operationKey, insertCommands(account))

    fun updateCredentialTransaction(
        account: CanonicalAccount,
        existingCredentialHash: ByteArray,
        expectedVersion: Long,
    ): TransactionRequest {
        val steps = listOf(
            TransactionStep(
                SqlCommand(
                    """
                    UPDATE accounts
                    SET display_name = ?,
                        credential_salt = ?,
                        credential_hash = ?,
                        credential_iterations = ?,
                        updated_at = unixepoch()
                    WHERE account_id = ? AND identity_key = ? AND alias = ? AND credential_hash = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(account.displayName),
                        SqlValue.Blob(account.credentialSalt),
                        SqlValue.Blob(account.credentialHash),
                        SqlValue.Integer(account.credentialIterations.toLong()),
                        SqlValue.Text(account.accountId),
                        SqlValue.Text(account.identityKey),
                        SqlValue.Text(account.alias),
                        SqlValue.Blob(existingCredentialHash),
                    ),
                ),
                RowExpectation.Exactly(1),
            ),
            TransactionStep(
                SqlCommand(
                    """
                    UPDATE account_state_v2
                    SET version = version + 1, updated_at = unixepoch()
                    WHERE account_id = ? AND version = ?
                    """.trimIndent(),
                    listOf(SqlValue.Text(account.accountId), SqlValue.Integer(expectedVersion)),
                ),
                RowExpectation.Exactly(1),
            ),
        )
        return request("account.register", account.operationKey, steps)
    }

    private fun insertCommands(account: CanonicalAccount): List<TransactionStep> = listOf(
        TransactionStep(
            SqlCommand(
                """
                INSERT INTO accounts(
                    account_id, identity_key, alias, display_name,
                    credential_salt, credential_hash, credential_iterations,
                    rank_index, rank_capacity, coins, pending, pending_cap,
                    wins_in_rank, match_spend, web_auth_until, version,
                    created_at, updated_at
                ) VALUES(?, ?, ?, ?, ?, ?, ?, 0, 3, 0, 0, 0, 0, 0, 0, 0, unixepoch(), unixepoch())
                """.trimIndent(),
                listOf(
                    SqlValue.Text(account.accountId),
                    SqlValue.Text(account.identityKey),
                    SqlValue.Text(account.alias),
                    SqlValue.Text(account.displayName),
                    SqlValue.Blob(account.credentialSalt),
                    SqlValue.Blob(account.credentialHash),
                    SqlValue.Integer(account.credentialIterations.toLong()),
                ),
            ),
            RowExpectation.Exactly(1),
        ),
        TransactionStep(
            SqlCommand(
                """
                INSERT INTO account_state_v2(
                    account_id, rank_index, coins, pending, wins_in_rank,
                    match_spend, version, created_at, updated_at
                ) VALUES(?, ?, ?, 0, 0, ?, 0, unixepoch(), unixepoch())
                """.trimIndent(),
                listOf(
                    SqlValue.Text(account.accountId),
                    SqlValue.Integer(account.rankIndex.toLong()),
                    SqlValue.Integer(account.coins),
                    SqlValue.Integer(account.matchSpend.toLong()),
                ),
            ),
            RowExpectation.Exactly(1),
        ),
    )

    private fun request(prefix: String, operationKey: String, steps: List<TransactionStep>): TransactionRequest =
        TransactionRequest(
            MutationKey("$prefix:${sha256(operationKey.toByteArray(UTF_8))}"),
            steps,
        )
}
