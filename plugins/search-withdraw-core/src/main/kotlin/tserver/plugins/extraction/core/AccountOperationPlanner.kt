package tserver.plugins.extraction.core

import tserver.api.storage.MutationKey
import tserver.api.storage.RowExpectation
import tserver.api.storage.SqlCommand
import tserver.api.storage.SqlValue
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionStep

internal data class AccountStateSnapshot(
    val accountId: String,
    val identityKey: String,
    val alias: String,
    val displayName: String,
    val credentialSalt: ByteArray,
    val credentialHash: ByteArray,
    val credentialIterations: Int,
    val rankIndex: Int,
    val coins: Long,
    val pending: Long,
    val winsInRank: Int,
    val matchSpend: Int,
    val webAuthUntil: Long,
    val version: Long,
    val updatedAt: Long,
) {
    fun snapshot(config: CoreEconomyConfig): AccountSnapshot = AccountSnapshot(
        accountId = accountId,
        identityKey = identityKey,
        alias = alias,
        displayName = displayName,
        rankIndex = rankIndex,
        coins = coins,
        pending = pending,
        winsInRank = winsInRank,
        matchSpend = matchSpend,
        capacity = config.copiedRanks.getOrNull(rankIndex)?.capacity ?: 0,
        pendingCap = config.pendingCap,
        webAuthUntil = webAuthUntil,
        version = version,
        updatedAt = updatedAt,
    )
}

internal data class AccountOperationPlan(
    val operationKey: String,
    val accountId: String,
    val operation: String,
    val parameterDigest: String,
    val request: TransactionRequest,
    val requestBytes: ByteArray,
    val requestFingerprint: String,
    val resultAmount: Long,
    val resultState: String,
    val resultDetail: String,
)

internal data class PendingSettlementValues(
    val rankIndex: Int,
    val coins: Long,
    val pending: Long,
    val winsInRank: Int,
    val creditedAmount: Long,
    val promotions: List<String>,
)

internal object AccountOperationPlanner {
    const val REGISTER = "REGISTER"
    const val SETTLE_PENDING = "SETTLE_PENDING"
    const val CHARGE = "CHARGE"
    const val REFUND = "REFUND"

    fun registerPlan(account: CanonicalAccount, configDigest: String): AccountOperationPlan {
        val base = AccountPlanner.registerTransaction(account)
        return finalize(
            operationKey = account.operationKey,
            accountId = account.accountId,
            operation = REGISTER,
            parameterDigest = registrationParameterDigest(
                configDigest,
                account,
            ),
            steps = base.steps,
            resultAmount = 0,
            resultState = "REGISTERED",
            resultDetail = "",
        )
    }

    fun existingRegistrationPlan(
        account: CanonicalAccount,
        existingCredentialHash: ByteArray,
        expectedVersion: Long,
        configDigest: String,
        saltDigest: String,
        passwordHashDigest: String,
        passwordIterations: Int,
    ): AccountOperationPlan = finalize(
        operationKey = account.operationKey,
        accountId = account.accountId,
        operation = REGISTER,
        parameterDigest = registrationParameterDigest(
            configDigest,
            account,
            saltDigest,
            passwordHashDigest,
            passwordIterations,
        ),
        steps = AccountPlanner.updateCredentialTransaction(
            account,
            existingCredentialHash,
            expectedVersion,
        ).steps,
        resultAmount = 0,
        resultState = "REGISTERED",
        resultDetail = "",
    )

    fun settlePendingPlan(
        operationKey: String,
        state: AccountStateSnapshot,
        config: CoreEconomyConfig,
        configDigest: String,
    ): Pair<AccountOperationPlan, PendingSettlementValues> {
        val values = settleValues(state, config)
        val steps = listOf(
            TransactionStep(
                SqlCommand(
                    """
                    UPDATE account_state_v2
                    SET rank_index = ?, coins = ?, pending = ?, wins_in_rank = ?,
                        version = version + 1, updated_at = unixepoch()
                    WHERE account_id = ? AND version = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Integer(values.rankIndex.toLong()),
                        SqlValue.Integer(values.coins),
                        SqlValue.Integer(values.pending),
                        SqlValue.Integer(values.winsInRank.toLong()),
                        SqlValue.Text(state.accountId),
                        SqlValue.Integer(state.version),
                    ),
                ),
                RowExpectation.Exactly(1),
            ),
        )
        val plan = finalize(
            operationKey = operationKey,
            accountId = state.accountId,
            operation = SETTLE_PENDING,
            parameterDigest = parameterDigest(configDigest, operationKey, state.accountId, SETTLE_PENDING),
            steps = steps,
            resultAmount = values.creditedAmount,
            resultState = "SETTLED",
            resultDetail = values.promotions.joinToString("\u0001"),
        )
        return plan to values
    }

    fun chargePlan(
        operationKey: String,
        state: AccountStateSnapshot,
        config: CoreEconomyConfig,
        configDigest: String,
        matchKey: String,
        amount: Int,
    ): AccountOperationPlan {
        require(amount in 0..config.maxSpend)
        val digest = parameterDigest(configDigest, operationKey, state.accountId, matchKey, CHARGE, amount.toString())
        val steps = if (state.coins < amount) {
            listOf(
                TransactionStep(
                    SqlCommand(
                        """
                        UPDATE account_state_v2
                        SET version = version + 1, updated_at = unixepoch()
                        WHERE account_id = ? AND version = ?
                        """.trimIndent(),
                        listOf(SqlValue.Text(state.accountId), SqlValue.Integer(state.version)),
                    ),
                    RowExpectation.Exactly(1),
                ),
                ledgerStep(operationKey, state.accountId, CHARGE, matchKey, amount, digest, "INSUFFICIENT"),
            )
        } else {
            listOf(
                TransactionStep(
                    SqlCommand(
                        """
                        UPDATE account_state_v2
                        SET coins = coins - ?, version = version + 1, updated_at = unixepoch()
                        WHERE account_id = ? AND version = ? AND coins >= ?
                        """.trimIndent(),
                        listOf(
                            SqlValue.Integer(amount.toLong()),
                            SqlValue.Text(state.accountId),
                            SqlValue.Integer(state.version),
                            SqlValue.Integer(amount.toLong()),
                        ),
                    ),
                    RowExpectation.Exactly(1),
                ),
                ledgerStep(operationKey, state.accountId, CHARGE, matchKey, amount, digest, "CHARGED"),
            )
        }
        return finalize(
            operationKey,
            state.accountId,
            CHARGE,
            digest,
            steps,
            amount.toLong(),
            if (state.coins < amount) "INSUFFICIENT" else "CHARGED",
            "",
        )
    }

    fun refundPlan(
        operationKey: String,
        state: AccountStateSnapshot,
        config: CoreEconomyConfig,
        configDigest: String,
        matchKey: String,
        amount: Int,
        chargeParameterDigest: String,
    ): AccountOperationPlan {
        val capacity = config.copiedRanks.getOrNull(state.rankIndex)?.capacity
            ?: error("rank policy is missing")
        require(amount >= 0)
        val digest = parameterDigest(configDigest, operationKey, state.accountId, matchKey, REFUND)
        val steps = listOf(
            TransactionStep(
                SqlCommand(
                    """
                    UPDATE account_state_v2
                    SET coins = coins + ?, version = version + 1, updated_at = unixepoch()
                    WHERE account_id = ? AND version = ? AND coins <= ? - ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Integer(amount.toLong()),
                        SqlValue.Text(state.accountId),
                        SqlValue.Integer(state.version),
                        SqlValue.Integer(capacity),
                        SqlValue.Integer(amount.toLong()),
                    ),
                ),
                RowExpectation.Exactly(1),
            ),
            TransactionStep(
                SqlCommand(
                    """
                    UPDATE account_ledger_v2
                    SET state = ?
                    WHERE account_id = ? AND match_key = ? AND operation = ? AND state = ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text("REFUNDED"),
                        SqlValue.Text(state.accountId),
                        SqlValue.Text(matchKey),
                        SqlValue.Text(CHARGE),
                        SqlValue.Text("CHARGED"),
                    ),
                ),
                RowExpectation.Exactly(1),
            ),
            ledgerStep(operationKey, state.accountId, REFUND, matchKey, amount, chargeParameterDigest, "REFUNDED"),
        )
        return finalize(
            operationKey,
            state.accountId,
            REFUND,
            digest,
            steps,
            amount.toLong(),
            "REFUNDED",
            chargeParameterDigest,
        )
    }

    fun operationIntentRequest(plan: AccountOperationPlan): TransactionRequest =
        TransactionRequest(
            MutationKey("account.operation.intent:${sha256(plan.operationKey.toByteArray(Charsets.UTF_8))}"),
            listOf(
                TransactionStep(
                    SqlCommand(
                        """
                        INSERT INTO account_operations(
                            operation_key, account_id, operation, parameter_digest,
                            request_fingerprint, request_payload, request_byte_count,
                            state, result_amount, result_state, result_detail,
                            created_at, updated_at
                        ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, unixepoch(), unixepoch())
                        """.trimIndent(),
                        listOf(
                            SqlValue.Text(plan.operationKey),
                            SqlValue.Text(plan.accountId),
                            SqlValue.Text(plan.operation),
                            SqlValue.Text(plan.parameterDigest),
                            SqlValue.Text(plan.requestFingerprint),
                            SqlValue.Blob(plan.requestBytes),
                            SqlValue.Integer(plan.requestBytes.size.toLong()),
                            SqlValue.Text("PREPARED"),
                            SqlValue.Text(plan.resultState),
                            SqlValue.Text(""),
                        ),
                    ),
                    RowExpectation.Exactly(1),
                ),
            ),
        )

    fun applyKey(operationKey: String): MutationKey =
        MutationKey("account.operation.apply:${sha256(operationKey.toByteArray(Charsets.UTF_8))}")

    private fun finalize(
        operationKey: String,
        accountId: String,
        operation: String,
        parameterDigest: String,
        steps: List<TransactionStep>,
        resultAmount: Long,
        resultState: String,
        resultDetail: String,
    ): AccountOperationPlan {
        val key = applyKey(operationKey)
        val request = TransactionRequest(
            key,
            steps + TransactionStep(
                SqlCommand(
                    """
                    UPDATE account_operations
                    SET state = ?, result_amount = ?, result_state = ?, result_detail = ?,
                        updated_at = unixepoch()
                    WHERE operation_key = ? AND account_id = ? AND operation = ? AND state IN (?, ?)
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text("APPLIED"),
                        SqlValue.Integer(resultAmount),
                        SqlValue.Text(resultState),
                        SqlValue.Text(resultDetail),
                        SqlValue.Text(operationKey),
                        SqlValue.Text(accountId),
                        SqlValue.Text(operation),
                        SqlValue.Text("PREPARED"),
                        SqlValue.Text("UNKNOWN"),
                    ),
                ),
                RowExpectation.Exactly(1),
            ),
        )
        val payload = CanonicalTransactionCodec.encode(request)
        val fingerprint = CanonicalTransactionCodec.hostTransactionFingerprint(request)
        return AccountOperationPlan(
            operationKey = operationKey,
            accountId = accountId,
            operation = operation,
            parameterDigest = parameterDigest,
            request = request,
            requestBytes = payload,
            requestFingerprint = fingerprint,
            resultAmount = resultAmount,
            resultState = resultState,
            resultDetail = resultDetail,
        )
    }

    private fun ledgerStep(
        operationKey: String,
        accountId: String,
        operation: String,
        matchKey: String,
        amount: Int,
        parameterDigest: String,
        state: String,
    ): TransactionStep = TransactionStep(
        SqlCommand(
            """
            INSERT INTO account_ledger_v2(
                account_id, operation_key, operation, match_key,
                amount, parameter_digest, state, created_at
            ) VALUES(?, ?, ?, ?, ?, ?, ?, unixepoch())
            """.trimIndent(),
            listOf(
                SqlValue.Text(accountId),
                SqlValue.Text(operationKey),
                SqlValue.Text(operation),
                SqlValue.Text(matchKey),
                SqlValue.Integer(amount.toLong()),
                SqlValue.Text(parameterDigest),
                SqlValue.Text(state),
            ),
        ),
        RowExpectation.Exactly(1),
    )

    private fun settleValues(state: AccountStateSnapshot, config: CoreEconomyConfig): PendingSettlementValues {
        var rankIndex = state.rankIndex
        var coins = state.coins
        var pending = state.pending
        var wins = state.winsInRank
        var credited = 0L
        val promotions = mutableListOf<String>()
        while (true) {
            val rank = config.copiedRanks.getOrNull(rankIndex) ?: break
            val moved = minOf(pending, (rank.capacity - coins).coerceAtLeast(0))
            coins += moved
            pending -= moved
            credited += moved
            if (rank.winsRequired <= 0 || wins < rank.winsRequired) break
            if (rankIndex == config.copiedRanks.lastIndex) break
            promotions += rank.name
            rankIndex += 1
            wins = 0
        }
        return PendingSettlementValues(rankIndex, coins, pending, wins, credited, promotions)
    }

    private fun registrationParameterDigest(
        configDigest: String,
        account: CanonicalAccount,
        saltDigest: String = sha256(account.credentialSalt),
        passwordHashDigest: String = sha256(account.credentialHash),
        passwordIterations: Int = account.credentialIterations,
    ): String = parameterDigest(
        configDigest,
        account.operationKey,
        account.accountId,
        account.identityKey,
        account.alias,
        account.displayName,
        saltDigest,
        passwordHashDigest,
        passwordIterations.toString(),
    )
}
