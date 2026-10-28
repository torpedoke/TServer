package tserver.plugins.extraction.core

import tserver.api.storage.MutationKey
import tserver.api.storage.RowExpectation
import tserver.api.storage.SqlCommand
import tserver.api.storage.SqlValue
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionStep

internal data class SettlementMemberSnapshot(
    val fact: SettlementMemberFact,
    val accountAlias: String,
    val accountVersion: Long,
)

internal data class SettlementSnapshot(
    val matchKey: String,
    val state: String,
    val ruleVersion: Int,
    val factDigest: String,
    val memberCount: Int,
    val members: List<SettlementMemberSnapshot>,
)

internal data class SettlementApplyPlan(
    val matchKey: String,
    val attemptNo: Long,
    val request: TransactionRequest,
    val requestBytes: ByteArray,
    val requestFingerprint: String,
    val memberCount: Int,
)

internal sealed interface SettlementPlanResult {
    data class Ready(val plan: SettlementApplyPlan) : SettlementPlanResult
    data class Rejected(val code: CoreErrorCode, val detail: String) : SettlementPlanResult
}

internal object SettlementPlanner {
    fun prepareRequest(request: PrepareSettlementRequest): TransactionRequest {
        val digest = SettlementFactCodec.digest(request)
        val steps = ArrayList<TransactionStep>(request.copiedMembers.size + 2)
        steps += TransactionStep(
            SqlCommand(
                """
                UPDATE core_config
                SET config_version = config_version
                WHERE id = 1 AND config_version = ?
                """.trimIndent(),
                listOf(SqlValue.Integer(request.ruleVersion.toLong())),
            ),
            RowExpectation.Exactly(1),
        )
        steps += TransactionStep(
            SqlCommand(
                """
                INSERT INTO settlements(
                    match_key, state, rule_version, fact_digest, member_count,
                    prepared_at, completed_at, updated_at, reason
                ) VALUES(?, ?, ?, ?, ?, unixepoch(), NULL, unixepoch(), ?)
                """.trimIndent(),
                listOf(
                    SqlValue.Text(request.matchKey),
                    SqlValue.Text("PREPARED"),
                    SqlValue.Integer(request.ruleVersion.toLong()),
                    SqlValue.Text(digest),
                    SqlValue.Integer(request.copiedMembers.size.toLong()),
                    SqlValue.Text(""),
                ),
            ),
            RowExpectation.Exactly(1),
        )
        request.copiedMembers.sortedBy { it.participantId }.forEach { member ->
            steps += TransactionStep(
                SqlCommand(
                    """
                    INSERT INTO settlement_members(
                        match_key, participant_id, account_id, slot, won, mine_key,
                        reward, fact_digest
                    ) VALUES(?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    listOf(
                        SqlValue.Text(request.matchKey),
                        SqlValue.Text(member.participantId),
                        SqlValue.Text(member.accountId),
                        SqlValue.Integer(member.slot.toLong()),
                        SqlValue.Integer(if (member.won) 1 else 0),
                        SqlValue.Text(member.mineKey),
                        SqlValue.Integer(member.reward),
                        SqlValue.Text(digest),
                    ),
                ),
                RowExpectation.Exactly(1),
            )
        }
        return TransactionRequest(
            MutationKey("settlement.prepare:${sha256(request.matchKey.toByteArray(Charsets.UTF_8))}"),
            steps,
        )
    }

    fun planApply(
        snapshot: SettlementSnapshot,
        attemptNo: Long,
        pendingCap: Long,
    ): SettlementPlanResult {
        if (pendingCap !in 0..EconomyRules.MAX_COINS) {
            return SettlementPlanResult.Rejected(CoreErrorCode.INVALID_ARGUMENT, "pendingCap is out of range")
        }
        if (snapshot.state == "COMPLETE") {
            return SettlementPlanResult.Rejected(CoreErrorCode.SETTLEMENT_COMPLETE, "settlement is already complete")
        }
        if (snapshot.state != "PREPARED") {
            return SettlementPlanResult.Rejected(CoreErrorCode.SETTLEMENT_NOT_PREPARED, "settlement state is ${snapshot.state}")
        }
        if (snapshot.members.size != snapshot.memberCount ||
            snapshot.members.size !in 1..MAX_MEMBERS
        ) {
            return SettlementPlanResult.Rejected(CoreErrorCode.FACT_MISMATCH, "member count does not match frozen facts")
        }
        if (snapshot.members.map { it.fact.accountId }.toSet().size != snapshot.members.size) {
            return SettlementPlanResult.Rejected(
                CoreErrorCode.REVIEW_REQUIRED,
                "multiple participants resolve to the same account; aggregate or review first",
            )
        }
        val recomputed = SettlementFactCodec.digest(
            snapshot.matchKey,
            snapshot.ruleVersion,
            snapshot.members.map { it.fact },
        )
        if (recomputed != snapshot.factDigest) {
            return SettlementPlanResult.Rejected(CoreErrorCode.FACT_MISMATCH, "frozen member facts changed")
        }
        if (snapshot.members.size * 3 + 3 > 100) {
            return SettlementPlanResult.Rejected(CoreErrorCode.INVALID_ARGUMENT, "settlement exceeds the transaction step budget")
        }

        val mutationKey = MutationKey("settlement.apply:${sha256(snapshot.matchKey.toByteArray(Charsets.UTF_8))}:$attemptNo")
        if (pendingCap > 0 && snapshot.members.any { it.fact.reward > pendingCap }) {
            return SettlementPlanResult.Rejected(
                CoreErrorCode.PENDING_LIMIT,
                "a reward exceeds the configured pending capacity",
            )
        }
        val effectivePendingCap = if (pendingCap == 0L) Long.MAX_VALUE else pendingCap
        val steps = ArrayList<TransactionStep>(snapshot.members.size * 3 + 3)
        steps += TransactionStep(
            SqlCommand(
                """
                UPDATE core_config
                SET config_version = config_version
                WHERE id = 1 AND config_version = ?
                """.trimIndent(),
                listOf(SqlValue.Integer(snapshot.ruleVersion.toLong())),
            ),
            RowExpectation.Exactly(1),
        )
        snapshot.members.sortedBy { it.fact.participantId }.forEach { member ->
            val fact = member.fact
            steps += TransactionStep(
                SqlCommand(
                    """
                    UPDATE account_state_v2
                    SET pending = pending + ?,
                        wins_in_rank = wins_in_rank + ?,
                        version = version + 1,
                        updated_at = unixepoch()
                    WHERE account_id = ? AND version = ?
                      AND pending <= ? - ?
                    """.trimIndent(),
                    listOf(
                        SqlValue.Integer(fact.reward),
                        SqlValue.Integer(if (fact.won) 1 else 0),
                        SqlValue.Text(fact.accountId),
                        SqlValue.Integer(member.accountVersion),
                        SqlValue.Integer(effectivePendingCap),
                        SqlValue.Integer(fact.reward),
                    ),
                ),
                RowExpectation.Exactly(1),
            )
            steps += ledgerStep(
                operation = "REWARD",
                fact = fact,
                amount = fact.reward,
                matchKey = snapshot.matchKey,
                digest = snapshot.factDigest,
            )
            steps += ledgerStep(
                operation = "WIN",
                fact = fact,
                amount = if (fact.won) 1 else 0,
                matchKey = snapshot.matchKey,
                digest = snapshot.factDigest,
            )
        }
        steps += TransactionStep(
            SqlCommand(
                """
                UPDATE settlements
                SET state = ?, completed_at = unixepoch(), updated_at = unixepoch()
                WHERE match_key = ? AND state = ? AND fact_digest = ?
                """.trimIndent(),
                listOf(
                    SqlValue.Text("COMPLETE"),
                    SqlValue.Text(snapshot.matchKey),
                    SqlValue.Text("PREPARED"),
                    SqlValue.Text(snapshot.factDigest),
                ),
            ),
            RowExpectation.Exactly(1),
        )
        steps += TransactionStep(
            SqlCommand(
                """
                UPDATE settlement_attempts
                SET state = ?, updated_at = unixepoch()
                    WHERE match_key = ? AND attempt_no = ? AND mutation_key = ?
                      AND state IN (?, ?)
                """.trimIndent(),
                listOf(
                    SqlValue.Text("COMMITTED"),
                    SqlValue.Text(snapshot.matchKey),
                    SqlValue.Integer(attemptNo),
                    SqlValue.Text(mutationKey.value),
                    SqlValue.Text("PREPARED"),
                    SqlValue.Text("UNKNOWN"),
                ),
            ),
            RowExpectation.Exactly(1),
        )
        val request = TransactionRequest(mutationKey, steps)
        val bytes = CanonicalTransactionCodec.encode(request)
        return SettlementPlanResult.Ready(
            SettlementApplyPlan(
                matchKey = snapshot.matchKey,
                attemptNo = attemptNo,
                request = request,
                requestBytes = bytes,
                requestFingerprint = CanonicalTransactionCodec.hostTransactionFingerprint(request),
                memberCount = snapshot.members.size,
            ),
        )
    }

    fun attemptInsertRequest(plan: SettlementApplyPlan): TransactionRequest =
        TransactionRequest(
            MutationKey("settlement.attempt:${sha256(plan.matchKey.toByteArray(Charsets.UTF_8))}:${plan.attemptNo}"),
            listOf(
                TransactionStep(
                    SqlCommand(
                        """
                        UPDATE settlements
                        SET state = state
                        WHERE match_key = ? AND state = ?
                        """.trimIndent(),
                        listOf(
                            SqlValue.Text(plan.matchKey),
                            SqlValue.Text("PREPARED"),
                        ),
                    ),
                    RowExpectation.Exactly(1),
                ),
                TransactionStep(
                    SqlCommand(
                        """
                        INSERT INTO settlement_attempts(
                            match_key, attempt_no, mutation_key, request_version,
                            request_fingerprint, request_payload, request_byte_count,
                            state, member_count, created_at, updated_at, last_error
                        ) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, unixepoch(), unixepoch(), ?)
                        """.trimIndent(),
                        listOf(
                            SqlValue.Text(plan.matchKey),
                            SqlValue.Integer(plan.attemptNo),
                            SqlValue.Text(plan.request.key.value),
                            SqlValue.Integer(1),
                            SqlValue.Text(plan.requestFingerprint),
                            SqlValue.Blob(plan.requestBytes),
                            SqlValue.Integer(plan.requestBytes.size.toLong()),
                            SqlValue.Text("PREPARED"),
                            SqlValue.Integer(plan.memberCount.toLong()),
                            SqlValue.Text(""),
                        ),
                    ),
                    RowExpectation.Exactly(1),
                ),
            ),
        )

    private fun ledgerStep(
        operation: String,
        fact: SettlementMemberFact,
        amount: Long,
        matchKey: String,
        digest: String,
    ) = TransactionStep(
        SqlCommand(
            """
            INSERT INTO match_ledger(
                account_id, match_key, operation, participant_id, amount,
                parameter_digest, state, created_at
            ) VALUES(?, ?, ?, ?, ?, ?, ?, unixepoch())
            """.trimIndent(),
            listOf(
                SqlValue.Text(fact.accountId),
                SqlValue.Text(matchKey),
                SqlValue.Text(operation),
                SqlValue.Text(fact.participantId),
                SqlValue.Integer(amount),
                SqlValue.Text(digest),
                SqlValue.Text("APPLIED"),
            ),
        ),
        RowExpectation.Exactly(1),
    )
}
