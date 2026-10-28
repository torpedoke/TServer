package tserver.plugins.extraction.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.io.CallbackTargetFailure
import tserver.api.io.CallbackTargetResult
import tserver.api.io.CallbackTargets
import tserver.api.io.CancellationSignal
import tserver.api.io.CompletionSink
import tserver.api.io.IoOptions
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.io.IoWork
import tserver.api.io.PluginIo
import tserver.api.io.TaskDelivery
import tserver.api.io.TaskExecution
import tserver.api.io.TaskSnapshot
import tserver.api.io.TaskTicket
import tserver.api.storage.CommitLookup
import tserver.api.storage.CommitReceipt
import tserver.api.storage.CommitState
import tserver.api.storage.MutationKey
import tserver.api.storage.PluginStorage
import tserver.api.storage.QuerySpec
import tserver.api.storage.SqlCommand
import tserver.api.storage.SqlRows
import tserver.api.storage.SqlValue
import tserver.api.storage.StorageReadResult
import tserver.api.storage.StorageWriteResult
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionResult
import java.util.ArrayDeque

class CoreServiceAsyncTest {
    @Test
    fun `prepare settlement completes only after storage callback`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<PreparedSettlement>? = null

        api.prepareSettlement(prepareRequest(), target.sink { result = it })
        storage.reads.removeFirst().complete(StorageReadResult(SqlRows(emptyList(), emptyList())))
        storage.reads.removeFirst().complete(StorageReadResult(configRows(defaultConfig(), version = 2)))
        assertNull(result)

        val transaction = storage.transactions.removeFirst()
        assertEquals(3, transaction.request.steps.size)
        transaction.complete(TransactionResult.Committed(CommitReceipt(transaction.request.key.value, "fp", 3)))

        val prepared = assertInstanceOf(CoreResult.Success::class.java, result).value as PreparedSettlement
        assertEquals(PrepareDisposition.PREPARED, prepared.disposition)
    }

    @Test
    fun `prepare settlement requires the requested configuration version`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<PreparedSettlement>? = null

        api.prepareSettlement(prepareRequest(), target.sink { result = it })
        storage.reads.removeFirst().complete(StorageReadResult(SqlRows(emptyList(), emptyList())))
        storage.reads.removeFirst().complete(StorageReadResult(configRows(defaultConfig(), version = 1)))

        val rejected = assertInstanceOf(CoreResult.Rejected::class.java, result)
        assertEquals(CoreErrorCode.CONFIG_CONFLICT, rejected.code)
        assertTrue(storage.transactions.isEmpty())
    }

    @Test
    fun `settle persists an attempt before one atomic business transaction`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<SettlementOutcome>? = null

        api.settleSettlement(SettleSettlementRequest("match-1", 4), target.sink { result = it })
        storage.reads.removeFirst().complete(StorageReadResult(snapshotRows()))
        storage.reads.removeFirst().complete(StorageReadResult(configRows(defaultConfig(), version = 2)))

        val attempt = storage.transactions.removeFirst()
        assertTrue(attempt.request.steps.single().command.sql.contains("INSERT INTO settlement_attempts"))
        attempt.complete(TransactionResult.Committed(CommitReceipt(attempt.request.key.value, "attempt-fp", 1)))

        val apply = storage.transactions.removeFirst()
        assertEquals(9, apply.request.steps.size)
        assertTrue(apply.request.steps.first().command.sql.contains("UPDATE core_config"))
        assertTrue(apply.request.steps[1].command.sql.contains("UPDATE account_state_v2"))
        val expectedFingerprint = plan(4, defaultConfig().pendingCap).requestFingerprint
        apply.complete(TransactionResult.Committed(CommitReceipt(apply.request.key.value, expectedFingerprint, 9)))

        val outcome = assertInstanceOf(CoreResult.Success::class.java, result).value as SettlementOutcome
        assertEquals(SettleDisposition.APPLIED, outcome.disposition)
    }

    @Test
    fun `settle requires the configuration version frozen at preparation`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<SettlementOutcome>? = null

        api.settleSettlement(SettleSettlementRequest("match-1", 4), target.sink { result = it })
        storage.reads.removeFirst().complete(StorageReadResult(snapshotRows()))
        storage.reads.removeFirst().complete(StorageReadResult(configRows(defaultConfig(), version = 3)))

        val rejected = assertInstanceOf(CoreResult.Rejected::class.java, result)
        assertEquals(CoreErrorCode.REVIEW_REQUIRED, rejected.code)
        assertTrue(storage.transactions.isEmpty())
    }

    @Test
    fun `recoverable attempt scan is bounded and returns only persisted attempts`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<List<AttemptQuery>>? = null

        api.listRecoverableAttempts(target.sink { result = it })
        val read = storage.reads.removeFirst()
        assertEquals(listOf(SqlValue.Text("PREPARED"), SqlValue.Text("UNKNOWN")), read.request.bindings)
        read.complete(
            StorageReadResult(
                SqlRows(
                    listOf("match_key", "attempt_no"),
                    listOf(listOf(SqlValue.Text("match-1"), SqlValue.Integer(2))),
                ),
            ),
        )

        val attempts = assertInstanceOf(CoreResult.Success::class.java, result).value as List<*>
        assertEquals(listOf(AttemptQuery("match-1", 2)), attempts)
    }

    @Test
    fun `unknown attempt confirms only with matching commit fingerprint and business state`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<SettlementOutcome>? = null
        val rows = attemptRows(9, state = "UNKNOWN", pendingCap = 0)
        val plan = plan(9, 0)

        api.recoverAttempt(AttemptQuery("match-1", 9), target.sink { result = it })
        storage.reads.removeFirst().complete(StorageReadResult(rows))
        storage.commits.removeFirst().complete(
            CommitLookup(CommitState.FOUND, CommitReceipt(plan.request.key.value, plan.requestFingerprint, 8)),
        )
        storage.reads.removeFirst().complete(
            StorageReadResult(
                SqlRows(
                    listOf("settlement_state", "attempt_state"),
                    listOf(listOf(SqlValue.Text("COMPLETE"), SqlValue.Text("COMMITTED"))),
                ),
            ),
        )

        val outcome = assertInstanceOf(CoreResult.Success::class.java, result).value as SettlementOutcome
        assertEquals(SettleDisposition.ALREADY_APPLIED, outcome.disposition)
        assertTrue(storage.transactions.isEmpty())
    }

    @Test
    fun `unknown attempt with missing commit replays the persisted request`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<SettlementOutcome>? = null
        val plan = plan(9, 0)

        api.recoverAttempt(AttemptQuery("match-1", 9), target.sink { result = it })
        storage.reads.removeFirst().complete(StorageReadResult(attemptRows(9, state = "UNKNOWN", pendingCap = 0)))
        storage.commits.removeFirst().complete(CommitLookup(CommitState.MISSING))
        val retry = storage.transactions.removeFirst()
        assertEquals(plan.request, retry.request)
        retry.complete(TransactionResult.Committed(CommitReceipt(retry.request.key.value, plan.requestFingerprint, 8)))

        val outcome = assertInstanceOf(CoreResult.Success::class.java, result).value as SettlementOutcome
        assertEquals(SettleDisposition.APPLIED, outcome.disposition)
    }

    @Test
    fun `mismatched receipt fingerprint never reads business state`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<SettlementOutcome>? = null
        val plan = plan(9, 0)

        api.recoverAttempt(AttemptQuery("match-1", 9), target.sink { result = it })
        storage.reads.removeFirst().complete(StorageReadResult(attemptRows(9, pendingCap = 0)))
        storage.commits.removeFirst().complete(
            CommitLookup(CommitState.FOUND, CommitReceipt(plan.request.key.value, "wrong", 8)),
        )

        val rejected = assertInstanceOf(CoreResult.Rejected::class.java, result)
        assertEquals(CoreErrorCode.REVIEW_REQUIRED, rejected.code)
        assertTrue(storage.reads.isEmpty())
    }

    @Test
    fun `corrupt attempt is mismatch and read budget includes field overhead`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<SettlementAttemptSnapshot>? = null

        api.inspectAttempt(AttemptQuery("match-1", 9), target.sink { result = it })
        val read = storage.reads.removeFirst()
        assertTrue(read.request.maxBytes > 1024 * 1024)
        read.complete(StorageReadResult(attemptRows(9, byteCountDelta = 1, pendingCap = 0)))

        val rejected = assertInstanceOf(CoreResult.Rejected::class.java, result)
        assertEquals(CoreErrorCode.ATTEMPT_MISMATCH, rejected.code)
    }

    @Test
    fun `same account id with different identity maps to duplicate account`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<AccountSnapshot>? = null

        api.ensureAccount(
            AccountEnsureRequest(
                operationKey = "ensure-operation-0001",
                accountId = "account-existing",
                identityKey = "identity-new",
                alias = "new_name",
                displayName = "Player",
            ),
            target.sink { result = it },
        )
        storage.reads.removeFirst().complete(StorageReadResult(configRows(defaultConfig())))
        storage.reads.removeFirst().complete(
            StorageReadResult(
                SqlRows(
                    accountStateColumns(),
                    listOf(accountStateRow("identity-other", "other_name")),
                ),
            ),
        )

        val rejected = assertInstanceOf(CoreResult.Rejected::class.java, result)
        assertEquals(CoreErrorCode.DUPLICATE_ACCOUNT, rejected.code)
        assertTrue(storage.transactions.isEmpty())
    }

    @Test
    fun `existing identity and alias use the stored account id`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        var result: CoreResult<AccountSnapshot>? = null

        api.ensureAccount(
            AccountEnsureRequest(
                operationKey = "ensure-operation-0002",
                accountId = "requested-account",
                identityKey = "identity-existing",
                alias = "stored_name",
                displayName = "Player",
            ),
            target.sink { result = it },
        )
        storage.reads.removeFirst().complete(StorageReadResult(configRows(defaultConfig())))
        storage.reads.removeFirst().complete(
            StorageReadResult(
                SqlRows(
                    accountStateColumns(),
                    listOf(accountStateRow("identity-existing", "stored_name")),
                ),
            ),
        )

        val account = assertInstanceOf(CoreResult.Success::class.java, result).value as AccountSnapshot
        assertEquals("account-existing", account.accountId)
        assertTrue(storage.transactions.isEmpty())
    }

    @Test
    fun `registration runs PBKDF2 through bounded PluginIo`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val io = QueuedIo()
        val api = DefaultSearchWithdrawCoreApi(storage, target, io)
        var result: CoreResult<AccountSnapshot>? = null

        api.registerAccount(
            RegisterAccountRequest(
                operationKey = "register-operation-0001",
                accountId = "account-new",
                identityKey = "identity-new",
                alias = "New_Player",
                displayName = "New Player",
                password = "Secret123",
            ),
            target.sink { result = it },
        )
        storage.reads.removeFirst().complete(StorageReadResult(configRows(defaultConfig())))
        storage.reads.removeFirst().complete(StorageReadResult(SqlRows(emptyList(), emptyList())))

        assertEquals(1, io.work.size)
        assertNull(result)
        assertTrue((io.lastOptions?.timeoutMillis ?: Long.MAX_VALUE) <= 5_000)
        assertTrue((io.lastOptions?.maxResultBytes ?: Int.MAX_VALUE) <= 128)
        assertEquals(32, io.completeNext().size)
        assertTrue(storage.transactions.isEmpty())
    }

    @Test
    fun `same configuration still binds the operation key`() {
        val storage = QueueingStorage()
        val target = TestTargets().target
        val api = DefaultSearchWithdrawCoreApi(storage, target)
        val config = defaultConfig()
        var result: CoreResult<ConfigureCoreResult>? = null

        api.configureCore(ConfigureCoreRequest("config-operation-0001", config), target.sink { result = it })
        storage.commits.removeFirst().complete(CommitLookup(CommitState.MISSING))
        storage.reads.removeFirst().complete(StorageReadResult(configRows(config, version = 7)))
        val binding = storage.transactions.removeFirst()
        assertTrue(binding.request.steps.single().command.sql.contains("SET updated_at = updated_at"))
        binding.complete(TransactionResult.Committed(CommitReceipt(binding.request.key.value, "binding-fp", 1)))

        val configured = assertInstanceOf(CoreResult.Success::class.java, result).value as ConfigureCoreResult
        assertEquals(7L, configured.configVersion)
    }

    private fun prepareRequest() = PrepareSettlementRequest("match-1", 2, facts())

    private fun facts() = listOf(
        SettlementMemberFact("p-a", "account-a", 0, true, "mine-a", 20),
        SettlementMemberFact("p-b", "account-b", 1, false, "mine-b", 5),
    )

    private fun snapshotRows(): SqlRows {
        val digest = SettlementFactCodec.digest("match-1", 2, facts())
        return SqlRows(
            listOf(
                "settlement_state", "rule_version", "fact_digest", "member_count",
                "participant_id", "account_id", "slot", "won", "mine_key", "reward",
                "account_alias", "account_version",
            ),
            facts().mapIndexed { index, fact ->
                listOf(
                    SqlValue.Text("PREPARED"),
                    SqlValue.Integer(2),
                    SqlValue.Text(digest),
                    SqlValue.Integer(2),
                    SqlValue.Text(fact.participantId),
                    SqlValue.Text(fact.accountId),
                    SqlValue.Integer(fact.slot.toLong()),
                    SqlValue.Integer(if (fact.won) 1 else 0),
                    SqlValue.Text(fact.mineKey),
                    SqlValue.Integer(fact.reward),
                    SqlValue.Text(if (index == 0) "alpha" else "beta"),
                    SqlValue.Integer(if (index == 0) 12 else 8),
                )
            },
        )
    }

    private fun attemptRows(
        attemptNo: Long,
        byteCountDelta: Long = 0,
        state: String = "PREPARED",
        pendingCap: Long,
    ): SqlRows {
        val plan = plan(attemptNo, pendingCap)
        return SqlRows(
            listOf(
                "mutation_key", "request_fingerprint", "request_payload",
                "request_byte_count", "state", "updated_at",
            ),
            listOf(
                listOf(
                    SqlValue.Text(plan.request.key.value),
                    SqlValue.Text(plan.requestFingerprint),
                    SqlValue.Blob(plan.requestBytes),
                    SqlValue.Integer(plan.requestBytes.size.toLong() + byteCountDelta),
                    SqlValue.Text(state),
                    SqlValue.Integer(500),
                ),
            ),
        )
    }

    private fun plan(attemptNo: Long, pendingCap: Long): SettlementApplyPlan =
        assertInstanceOf(
            SettlementPlanResult.Ready::class.java,
            SettlementPlanner.planApply(snapshot(), attemptNo, pendingCap),
        ).plan

    private fun snapshot(): SettlementSnapshot {
        val facts = facts()
        return SettlementSnapshot(
            matchKey = "match-1",
            state = "PREPARED",
            ruleVersion = 2,
            factDigest = SettlementFactCodec.digest("match-1", 2, facts),
            memberCount = 2,
            members = listOf(
                SettlementMemberSnapshot(facts[0], "alpha", 12),
                SettlementMemberSnapshot(facts[1], "beta", 8),
            ),
        )
    }

    private fun defaultConfig() = CoreEconomyConfig(
        ranks = listOf(
            RankPolicy("guest", 3, 3),
            RankPolicy("member", 10, 5),
            RankPolicy("veteran", 100, 0),
        ),
        pendingCap = 50,
        maxSpend = 10,
        startingCoins = 10,
        defaultSpend = 10,
        passwordIterations = 1_000,
    )

    private fun configRows(config: CoreEconomyConfig, version: Long = 1): SqlRows {
        val bytes = CoreConfigurationCodec.encode(config)
        return SqlRows(
            listOf("config_version", "config_digest", "config_payload", "config_byte_count"),
            listOf(
                listOf(
                    SqlValue.Integer(version),
                    SqlValue.Text(CoreConfigurationCodec.digest(config)),
                    SqlValue.Blob(bytes),
                    SqlValue.Integer(bytes.size.toLong()),
                ),
            ),
        )
    }

    private fun accountStateColumns() = listOf(
        "account_id", "identity_key", "alias", "display_name",
        "credential_salt", "credential_hash", "credential_iterations",
        "web_auth_until",
        "rank_index", "coins", "pending", "wins_in_rank",
        "match_spend", "version", "updated_at",
    )

    private fun accountStateRow(identity: String, alias: String) = listOf(
        SqlValue.Text("account-existing"),
        SqlValue.Text(identity),
        SqlValue.Text(alias),
        SqlValue.Text("Existing"),
        SqlValue.Blob(byteArrayOf(1)),
        SqlValue.Blob(byteArrayOf(2)),
        SqlValue.Integer(1_000),
        SqlValue.Integer(123),
        SqlValue.Integer(0),
        SqlValue.Integer(3),
        SqlValue.Integer(0),
        SqlValue.Integer(0),
        SqlValue.Integer(3),
        SqlValue.Integer(1),
        SqlValue.Integer(100),
    )

    private class TestTargets : CallbackTargets() {
        val target = issueTarget()
        override fun application() = CallbackTargetResult.Captured(target)
        override fun currentRoom() = CallbackTargetResult.Rejected(CallbackTargetFailure.NO_ROOM)
        override fun currentMatch() = CallbackTargetResult.Rejected(CallbackTargetFailure.NO_MATCH)
    }

    private class QueueingStorage : PluginStorage {
        val reads = ArrayDeque<PendingRead>()
        val transactions = ArrayDeque<PendingTransaction>()
        val commits = ArrayDeque<PendingCommit>()

        override fun read(
            query: QuerySpec,
            sink: CompletionSink<StorageReadResult>,
            options: IoOptions,
        ): IoSubmission {
            reads += PendingRead(query, sink)
            return accepted()
        }

        override fun write(
            key: MutationKey,
            commands: List<SqlCommand>,
            sink: CompletionSink<StorageWriteResult>,
            options: IoOptions,
        ): IoSubmission = accepted()

        override fun findCommit(
            key: MutationKey,
            sink: CompletionSink<CommitLookup>,
            options: IoOptions,
        ): IoSubmission {
            commits += PendingCommit(key, sink)
            return accepted()
        }

        override fun transact(
            request: TransactionRequest,
            sink: CompletionSink<TransactionResult>,
            options: IoOptions,
        ): IoSubmission {
            transactions += PendingTransaction(request, sink)
            return accepted()
        }

        private fun accepted() = IoSubmission.Accepted(NoopTicket)
    }

    private class QueuedIo : PluginIo {
        val work = ArrayDeque<IoWork>()
        var lastOptions: IoOptions? = null
        private var pendingSink: CompletionSink<IoResult>? = null
        override val targets = TestTargets()

        override fun submit(options: IoOptions, sink: CompletionSink<IoResult>, work: IoWork): IoSubmission {
            lastOptions = options
            this.work += work
            pendingSink = sink
            return IoSubmission.Accepted(NoopTicket)
        }

        fun completeNext(): ByteArray {
            val value = work.removeFirst().run(object : CancellationSignal {
                override fun isCancellationRequested() = false
            })
            pendingSink?.handle(IoResult.Completed(value))
            return (value as IoValue.Bytes).value
        }
    }

    private data class PendingRead(
        val request: QuerySpec,
        val sink: CompletionSink<StorageReadResult>,
    ) {
        fun complete(result: StorageReadResult) = sink.handle(result)
    }

    private data class PendingTransaction(
        val request: TransactionRequest,
        val sink: CompletionSink<TransactionResult>,
    ) {
        fun complete(result: TransactionResult) = sink.handle(result)
    }

    private data class PendingCommit(
        val key: MutationKey,
        val sink: CompletionSink<CommitLookup>,
    ) {
        fun complete(result: CommitLookup) = sink.handle(result)
    }

    private object NoopTicket : TaskTicket {
        override fun snapshot() = TaskSnapshot(1, TaskExecution.FINISHED, TaskDelivery.EXECUTED, false)
        override fun cancel() = false
    }
}
