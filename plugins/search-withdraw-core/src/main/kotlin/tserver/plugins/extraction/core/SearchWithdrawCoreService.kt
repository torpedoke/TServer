package tserver.plugins.extraction.core

import tserver.api.io.CallbackTarget
import tserver.api.io.CompletionSink
import tserver.api.io.IoFailure
import tserver.api.io.IoOptions
import tserver.api.io.PluginIo
import tserver.api.io.IoSubmission
import tserver.api.storage.CommitState
import tserver.api.storage.PluginStorage
import tserver.api.storage.QuerySpec
import tserver.api.storage.SqlRows
import tserver.api.storage.SqlValue
import tserver.api.storage.StorageFailure
import tserver.api.storage.StorageReadResult
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionResult

internal class DefaultSearchWithdrawCoreApi(
    private val storage: PluginStorage,
    private val callbackTarget: CallbackTarget,
    io: PluginIo = PluginIo.Unsupported,
) : SearchWithdrawCoreApi {
    private val economy = AccountEconomyService(storage, callbackTarget, io)

    override fun ensureAccount(
        request: AccountEnsureRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions,
    ): IoSubmission = economy.ensureAccount(request, sink, options)

    override fun getAccount(
        request: AccountQuery,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions,
    ): IoSubmission = economy.getAccount(request, sink, options)

    override fun configureCore(
        request: ConfigureCoreRequest,
        sink: CompletionSink<CoreResult<ConfigureCoreResult>>,
        options: IoOptions,
    ): IoSubmission = economy.configure(request, sink, options)

    override fun registerAccount(
        request: RegisterAccountRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions,
    ): IoSubmission = economy.register(request, sink, options)

    override fun login(
        request: LoginRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions,
    ): IoSubmission = economy.login(request, sink, options)

    override fun settlePending(
        request: SettlePendingRequest,
        sink: CompletionSink<CoreResult<SettlePendingResult>>,
        options: IoOptions,
    ): IoSubmission = economy.settlePending(request, sink, options)

    override fun chargeMatch(
        request: ChargeMatchRequest,
        sink: CompletionSink<CoreResult<AccountMutationOutcome>>,
        options: IoOptions,
    ): IoSubmission = economy.chargeMatch(request, sink, options)

    override fun refundMatch(
        request: RefundMatchRequest,
        sink: CompletionSink<CoreResult<AccountMutationOutcome>>,
        options: IoOptions,
    ): IoSubmission = economy.refundMatch(request, sink, options)

    override fun prepareSettlement(
        request: PrepareSettlementRequest,
        sink: CompletionSink<CoreResult<PreparedSettlement>>,
        options: IoOptions,
    ): IoSubmission {
        if (request.members.map { it.accountId }.toSet().size != request.members.size) {
            sink.handle(
                CoreResult.Rejected(
                    CoreErrorCode.REVIEW_REQUIRED,
                    "multiple participants resolve to the same account; aggregate or review first",
                ),
            )
            return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
        }
        val factDigest = SettlementFactCodec.digest(request)
        return submitRead(
            QuerySpec(
                """
                SELECT state, fact_digest, member_count
                FROM settlements
                WHERE match_key = ?
                """.trimIndent(),
                listOf(SqlValue.Text(request.matchKey)),
                maxRows = 1,
                maxBytes = 8192,
            ),
            sink,
            options,
            onRows = { rows ->
                val row = rows.rows.singleOrNull()
                if (row != null) {
                    val storedDigest = row.getOrNull(1)?.asTextRequired()
                    val storedCount = row.getOrNull(2)?.asLongRequired()?.toInt()
                    if (storedDigest != factDigest || storedCount != request.copiedMembers.size) {
                        sink.handle(
                            CoreResult.Rejected(
                                CoreErrorCode.FACT_MISMATCH,
                                "match key already has different frozen settlement facts",
                            ),
                        )
                    } else {
                        sink.handle(
                            CoreResult.Success(
                                PreparedSettlement(
                                    matchKey = request.matchKey,
                                    factDigest = factDigest,
                                    memberCount = request.copiedMembers.size,
                                    disposition = PrepareDisposition.ALREADY_PREPARED,
                                ),
                            ),
                        )
                    }
                    return@submitRead
                }
                economy.readConfig(sink, options) { config ->
                    if (request.ruleVersion.toLong() != config.version) {
                        sink.handle(
                            CoreResult.Rejected(
                                CoreErrorCode.CONFIG_CONFLICT,
                                "ruleVersion must match the active core configuration version",
                            ),
                        )
                    } else {
                        submitTransaction(
                            SettlementPlanner.prepareRequest(request),
                            sink,
                            options,
                            onAccepted = { accepted ->
                                val disposition =
                                    if (accepted) PrepareDisposition.PREPARED else PrepareDisposition.ALREADY_PREPARED
                                sink.handle(
                                    CoreResult.Success(
                                        PreparedSettlement(
                                            matchKey = request.matchKey,
                                            factDigest = factDigest,
                                            memberCount = request.copiedMembers.size,
                                            disposition = disposition,
                                        ),
                                    ),
                                )
                            },
                        )
                    }
                }
            },
        )
    }

    override fun settleSettlement(
        request: SettleSettlementRequest,
        sink: CompletionSink<CoreResult<SettlementOutcome>>,
        options: IoOptions,
    ): IoSubmission {
        val query = QuerySpec(
            """
            SELECT s.state AS settlement_state,
                   s.rule_version,
                   s.fact_digest,
                   s.member_count,
                   m.participant_id,
                   m.account_id,
                   m.slot,
                   m.won,
                   m.mine_key,
                   m.reward,
                   a.alias AS account_alias,
                   s2.version AS account_version
            FROM settlements s
            JOIN settlement_members m ON m.match_key = s.match_key
            JOIN accounts a ON a.account_id = m.account_id
            JOIN account_state_v2 s2 ON s2.account_id = m.account_id
            WHERE s.match_key = ?
            ORDER BY m.participant_id
            """.trimIndent(),
            listOf(SqlValue.Text(request.matchKey)),
            maxRows = MAX_MEMBERS + 1,
            maxBytes = 256 * 1024,
        )
        return submitRead(
            query,
            sink,
            options,
            onRows = { rows ->
                val snapshot = snapshotOrNull(request.matchKey, rows)
                if (snapshot == null) {
                    sink.handle(CoreResult.Rejected(CoreErrorCode.SETTLEMENT_NOT_FOUND, request.matchKey))
                    return@submitRead
                }
                if (snapshot.state == "COMPLETE") {
                    sink.handle(
                        CoreResult.Success(
                            SettlementOutcome(
                                request.matchKey,
                                request.attemptNo,
                                mutationKey = null,
                                requestFingerprint = null,
                                disposition = SettleDisposition.ALREADY_COMPLETE,
                            ),
                        ),
                    )
                    return@submitRead
                }
                economy.readConfig(sink, options) { storedConfig ->
                    if (storedConfig.version != snapshot.ruleVersion.toLong()) {
                        sink.handle(
                            CoreResult.Rejected(
                                CoreErrorCode.REVIEW_REQUIRED,
                                "active core configuration differs from the version frozen at preparation",
                            ),
                        )
                        return@readConfig
                    }
                    when (
                        val planned = SettlementPlanner.planApply(
                            snapshot,
                            request.attemptNo,
                            storedConfig.config.pendingCap,
                        )
                    ) {
                        is SettlementPlanResult.Rejected -> sink.handle(CoreResult.Rejected(planned.code, planned.detail))
                        is SettlementPlanResult.Ready -> {
                            val attemptRequest = SettlementPlanner.attemptInsertRequest(planned.plan)
                            submitTransaction(
                                attemptRequest,
                                sink,
                                options,
                                onAccepted = {
                                    applyStoredPlan(planned.plan, sink, options)
                                },
                            )
                        }
                    }
                }
            },
        )
    }

    override fun inspectAttempt(
        request: AttemptQuery,
        sink: CompletionSink<CoreResult<SettlementAttemptSnapshot>>,
        options: IoOptions,
    ): IoSubmission = readAttempt(
        request,
        sink,
        options,
        onMissing = {
            sink.handle(CoreResult.Rejected(CoreErrorCode.ATTEMPT_NOT_FOUND, "${request.matchKey}#${request.attemptNo}"))
        },
        onCorrupt = {
            sink.handle(CoreResult.Rejected(CoreErrorCode.ATTEMPT_MISMATCH, "attempt request is invalid"))
        },
    ) { attempt ->
        sink.handle(CoreResult.Success(attempt.snapshot))
    }

    override fun recoverAttempt(
        request: AttemptQuery,
        sink: CompletionSink<CoreResult<SettlementOutcome>>,
        options: IoOptions,
    ): IoSubmission = readAttempt(
        request,
        sink,
        options,
        onMissing = {
            sink.handle(CoreResult.Rejected(CoreErrorCode.ATTEMPT_NOT_FOUND, "${request.matchKey}#${request.attemptNo}"))
        },
        onCorrupt = {
            sink.handle(CoreResult.Rejected(CoreErrorCode.ATTEMPT_MISMATCH, "attempt request is invalid"))
        },
    ) { attempt ->
        when (attempt.snapshot.state) {
            "FAILED", "REVIEW" -> {
                sink.handle(CoreResult.Rejected(CoreErrorCode.REVIEW_REQUIRED, "attempt is not eligible for automatic recovery"))
                IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
            "PREPARED", "COMMITTED", "UNKNOWN" -> storage.findCommit(
                attempt.plan.request.key,
                callbackTarget.sink { lookup ->
                    when (lookup.state) {
                        CommitState.FOUND -> {
                            val receipt = lookup.receipt
                            if (receipt == null || receipt.fingerprint != attempt.snapshot.requestFingerprint) {
                                sink.handle(
                                    CoreResult.Rejected(
                                        CoreErrorCode.REVIEW_REQUIRED,
                                        "commit receipt fingerprint does not match the persisted attempt",
                                    ),
                                )
                            } else {
                                confirmAttemptCommit(attempt, sink, options)
                            }
                        }
                        CommitState.MISSING -> applyStoredPlan(attempt.plan, sink, options)
                        CommitState.UNKNOWN -> sink.handle(
                            CoreResult.Rejected(CoreErrorCode.OUTCOME_UNKNOWN, "commit lookup is unknown; do not create a new attempt"),
                        )
                    }
                },
                options,
            ).also { submission ->
                if (submission is IoSubmission.Rejected) {
                    sink.handle(CoreResult.Rejected(CoreErrorCode.STORAGE_FAILED, submission.reason.name))
                }
            }
            else -> {
                sink.handle(CoreResult.Rejected(CoreErrorCode.ATTEMPT_MISMATCH, "attempt state is invalid"))
                IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
        }
    }

    override fun listRecoverableAttempts(
        sink: CompletionSink<CoreResult<List<AttemptQuery>>>,
        options: IoOptions,
    ): IoSubmission = submitRead(
        QuerySpec(
            """
            SELECT match_key, attempt_no
            FROM settlement_attempts
            WHERE state IN (?, ?)
            ORDER BY updated_at, match_key, attempt_no
            LIMIT 16
            """.trimIndent(),
            listOf(SqlValue.Text("PREPARED"), SqlValue.Text("UNKNOWN")),
            maxRows = 16,
            maxBytes = 32 * 1024,
        ),
        sink,
        options,
        onRows = { rows ->
            val attempts = try {
                rows.rows.map { row ->
                    require(row.size == 2)
                    AttemptQuery(
                        matchKey = row[0].asTextRequired(),
                        attemptNo = row[1].asLongRequired(),
                    )
                }
            } catch (_: Exception) {
                sink.handle(CoreResult.Rejected(CoreErrorCode.ATTEMPT_MISMATCH, "recoverable attempt row is invalid"))
                return@submitRead
            }
            sink.handle(CoreResult.Success(attempts))
        },
    )

    private fun applyStoredPlan(
        plan: SettlementApplyPlan,
        sink: CompletionSink<CoreResult<SettlementOutcome>>,
        options: IoOptions,
    ): IoSubmission = storage.transact(
        plan.request,
        callbackTarget.sink { result ->
            when (result) {
                is TransactionResult.Committed -> {
                    if (result.receipt.fingerprint != plan.requestFingerprint) {
                        sink.handle(
                            CoreResult.Rejected(
                                CoreErrorCode.REVIEW_REQUIRED,
                                "committed receipt fingerprint does not match the persisted attempt",
                            ),
                        )
                    } else {
                        completeSettlementPlan(plan, SettleDisposition.APPLIED, sink)
                    }
                }
                is TransactionResult.AlreadyCommitted -> {
                    if (result.receipt.fingerprint != plan.requestFingerprint) {
                        sink.handle(
                            CoreResult.Rejected(
                                CoreErrorCode.REVIEW_REQUIRED,
                                "existing receipt fingerprint does not match the persisted attempt",
                            ),
                        )
                    } else {
                        completeSettlementPlan(plan, SettleDisposition.ALREADY_APPLIED, sink)
                    }
                }
                is TransactionResult.KeyConflict -> sink.handle(
                    CoreResult.Rejected(
                        CoreErrorCode.ATTEMPT_MISMATCH,
                        "attempt mutation key is bound to a different request",
                    ),
                )
                is TransactionResult.PreconditionFailed -> sink.handle(
                    CoreResult.Rejected(
                        if (result.stepIndex == 0) CoreErrorCode.CONFIG_CONFLICT else CoreErrorCode.VERSION_CONFLICT,
                        "step ${result.stepIndex} expected a different affected-row count (${result.actualRows})",
                    ),
                )
                is TransactionResult.Failed -> sink.handle(
                    CoreResult.Rejected(CoreErrorCode.STORAGE_FAILED, result.reason.name),
                )
                TransactionResult.OutcomeUnknown -> sink.handle(
                    CoreResult.Rejected(CoreErrorCode.OUTCOME_UNKNOWN, "settlement outcome is unknown"),
                )
            }
        },
        options,
    ).also { submission ->
        if (submission is IoSubmission.Rejected) {
            sink.handle(CoreResult.Rejected(CoreErrorCode.STORAGE_FAILED, submission.reason.name))
        }
    }

    private fun completeSettlementPlan(
        plan: SettlementApplyPlan,
        disposition: SettleDisposition,
        sink: CompletionSink<CoreResult<SettlementOutcome>>,
    ) {
        sink.handle(
            CoreResult.Success(
                SettlementOutcome(
                    matchKey = plan.matchKey,
                    attemptNo = plan.attemptNo,
                    mutationKey = plan.request.key.value,
                    requestFingerprint = plan.requestFingerprint,
                    disposition = disposition,
                ),
            ),
        )
    }

    private fun confirmAttemptCommit(
        attempt: StoredAttempt,
        sink: CompletionSink<CoreResult<SettlementOutcome>>,
        options: IoOptions,
    ): IoSubmission = submitRead(
        QuerySpec(
            """
            SELECT s.state, a.state
            FROM settlements s
            JOIN settlement_attempts a ON a.match_key = s.match_key
            WHERE s.match_key = ? AND a.attempt_no = ?
            """.trimIndent(),
            listOf(
                SqlValue.Text(attempt.snapshot.matchKey),
                SqlValue.Integer(attempt.snapshot.attemptNo),
            ),
            maxRows = 1,
            maxBytes = 4096,
        ),
        sink,
        options,
        onRows = { rows ->
            val row = rows.rows.singleOrNull()
            val settlementState = row?.getOrNull(0)?.asText()
            val attemptState = row?.getOrNull(1)?.asText()
            if (settlementState == "COMPLETE" && attemptState == "COMMITTED") {
                sink.handle(
                    CoreResult.Success(
                        SettlementOutcome(
                            matchKey = attempt.snapshot.matchKey,
                            attemptNo = attempt.snapshot.attemptNo,
                            mutationKey = attempt.snapshot.mutationKey,
                            requestFingerprint = attempt.snapshot.requestFingerprint,
                            disposition = SettleDisposition.ALREADY_APPLIED,
                        ),
                    ),
                )
            } else {
                sink.handle(
                    CoreResult.Rejected(
                        CoreErrorCode.REVIEW_REQUIRED,
                        "commit receipt exists but business state is " +
                            "settlement=${settlementState ?: "missing"}, attempt=${attemptState ?: "missing"}",
                    ),
                )
            }
        },
    )

    private fun <T : Any> readAttempt(
        query: AttemptQuery,
        sink: CompletionSink<CoreResult<T>>,
        options: IoOptions,
        onMissing: () -> Unit,
        onCorrupt: () -> Unit,
        onAttempt: (StoredAttempt) -> Unit,
    ): IoSubmission = submitRead(
        QuerySpec(
            """
            SELECT mutation_key, request_fingerprint, request_payload,
                   request_byte_count, state, updated_at
            FROM settlement_attempts
            WHERE match_key = ? AND attempt_no = ?
            """.trimIndent(),
            listOf(SqlValue.Text(query.matchKey), SqlValue.Integer(query.attemptNo)),
            maxRows = 1,
            maxBytes = MAX_ATTEMPT_READ_BYTES,
        ),
        sink,
        options,
        onRows = { rows ->
            val row = rows.rows.singleOrNull()
            if (row == null) {
                onMissing()
            } else {
                val stored = try {
                    require(row.size == ATTEMPT_COLUMNS)
                    val mutationKey = row[0].asTextRequired()
                    val fingerprint = row[1].asTextRequired()
                    val requestBytes = requireNotNull(row[2].asBlobOrNull())
                    require(requestBytes.size <= MAX_ATTEMPT_PAYLOAD_BYTES)
                    require(row[3].asLongRequired() == requestBytes.size.toLong())
                    val state = row[4].asTextRequired()
                    require(state in ATTEMPT_STATES)
                    val updatedAt = row[5].asLongRequired()
                    val request = CanonicalTransactionCodec.decode(requestBytes)
                    require(CanonicalTransactionCodec.hostTransactionFingerprint(request) == fingerprint)
                    require(request.key.value == mutationKey)
                    StoredAttempt(
                        snapshot = SettlementAttemptSnapshot(
                            matchKey = query.matchKey,
                            attemptNo = query.attemptNo,
                            mutationKey = mutationKey,
                            requestFingerprint = fingerprint,
                            requestByteCount = requestBytes.size,
                            state = state,
                            updatedAt = updatedAt,
                        ),
                        mutationKey = mutationKey,
                        fingerprint = fingerprint,
                        requestBytes = requestBytes,
                        plan = SettlementApplyPlan(
                            matchKey = query.matchKey,
                            attemptNo = query.attemptNo,
                            request = request,
                            requestBytes = requestBytes,
                            requestFingerprint = fingerprint,
                            memberCount = 0,
                        ),
                    )
                } catch (_: Exception) {
                    null
                }
                if (stored == null) {
                    onCorrupt()
                } else onAttempt(stored)
            }
        },
    )

    private fun snapshotOrNull(matchKey: String, rows: SqlRows): SettlementSnapshot? {
        val first = rows.rows.firstOrNull() ?: return null
        if (first.size != SNAPSHOT_COLUMNS) return null
        val state = first[0].asTextRequired()
        val ruleVersion = first[1].asLongRequired().toInt()
        val digest = first[2].asTextRequired()
        val memberCount = first[3].asLongRequired().toInt()
        val members = rows.rows.map { row ->
            require(row.size == SNAPSHOT_COLUMNS)
            SettlementMemberSnapshot(
                fact = SettlementMemberFact(
                    participantId = row[4].asTextRequired(),
                    accountId = row[5].asTextRequired(),
                    slot = row[6].asLongRequired().toInt(),
                    won = row[7].asLongRequired() != 0L,
                    mineKey = row[8].asTextRequired(),
                    reward = row[9].asLongRequired(),
                ),
                accountAlias = row[10].asTextRequired(),
                accountVersion = row[11].asLongRequired(),
            )
        }
        return SettlementSnapshot(matchKey, state, ruleVersion, digest, memberCount, members)
    }

    private fun accountFromRow(row: List<SqlValue>): AccountSnapshot {
        require(row.size == ACCOUNT_COLUMNS)
        return AccountSnapshot(
            accountId = row[0].asTextRequired(),
            identityKey = row[1].asTextRequired(),
            alias = row[2].asTextRequired(),
            displayName = row[3].asTextRequired(),
            rankIndex = row[4].asLongRequired().toInt(),
            capacity = row[5].asLongRequired(),
            coins = row[6].asLongRequired(),
            pending = row[7].asLongRequired(),
            pendingCap = row[8].asLongRequired(),
            winsInRank = row[9].asLongRequired().toInt(),
            matchSpend = row[10].asLongRequired().toInt(),
            webAuthUntil = row[11].asLongRequired(),
            version = row[12].asLongRequired(),
            updatedAt = row[13].asLongRequired(),
        )
    }

    private fun <T : Any> submitTransaction(
        request: TransactionRequest,
        sink: CompletionSink<CoreResult<T>>,
        options: IoOptions,
        onAccepted: (Boolean) -> Unit,
    ): IoSubmission {
        val submission = storage.transact(
            request,
            callbackTarget.sink { result ->
                when (result) {
                    is TransactionResult.Committed -> onAccepted(true)
                    is TransactionResult.AlreadyCommitted -> onAccepted(false)
                    is TransactionResult.KeyConflict -> sink.handle(
                        CoreResult.Rejected(CoreErrorCode.KEY_CONFLICT, "mutation key was used by a different request"),
                    )
                    is TransactionResult.PreconditionFailed -> sink.handle(
                        CoreResult.Rejected(
                            CoreErrorCode.VERSION_CONFLICT,
                            "step ${result.stepIndex} expected a different affected-row count (${result.actualRows})",
                        ),
                    )
                    is TransactionResult.Failed -> sink.handle(
                        CoreResult.Rejected(CoreErrorCode.STORAGE_FAILED, result.reason.name),
                    )
                    TransactionResult.OutcomeUnknown -> sink.handle(
                        CoreResult.Rejected(CoreErrorCode.OUTCOME_UNKNOWN, "transaction outcome is unknown"),
                    )
                }
            },
            options,
        )
        if (submission is IoSubmission.Rejected) {
            sink.handle(CoreResult.Rejected(CoreErrorCode.STORAGE_FAILED, submission.reason.name))
        }
        return submission
    }

    private fun <T : Any> submitRead(
        query: QuerySpec,
        sink: CompletionSink<CoreResult<T>>,
        options: IoOptions,
        onRows: (SqlRows) -> Unit,
    ): IoSubmission {
        val submission = storage.read(
            query,
            callbackTarget.sink { result ->
                val rows = result.rows
                if (rows == null) {
                    sink.handle(
                        CoreResult.Rejected(
                            CoreErrorCode.STORAGE_FAILED,
                            result.failure?.name ?: StorageFailure.UNAVAILABLE.name,
                        ),
                    )
                } else {
                    onRows(rows)
                }
            },
            options,
        )
        if (submission is IoSubmission.Rejected) {
            sink.handle(CoreResult.Rejected(CoreErrorCode.STORAGE_FAILED, submission.reason.name))
        }
        return submission
    }

    private data class StoredAttempt(
        val snapshot: SettlementAttemptSnapshot,
        val mutationKey: String,
        val fingerprint: String,
        val requestBytes: ByteArray,
        val plan: SettlementApplyPlan,
    )

    private companion object {
        const val ACCOUNT_COLUMNS = 14
        const val ATTEMPT_COLUMNS = 6
        const val SNAPSHOT_COLUMNS = 12
        const val MAX_ATTEMPT_PAYLOAD_BYTES = 1024 * 1024
        const val MAX_ATTEMPT_READ_BYTES = MAX_ATTEMPT_PAYLOAD_BYTES + 64 * 1024
        val ATTEMPT_STATES = setOf("PREPARED", "COMMITTED", "FAILED", "UNKNOWN", "REVIEW")
    }
}

private fun SqlValue?.asText(): String? = (this as? SqlValue.Text)?.value

private fun SqlValue?.asTextRequired(): String =
    asText() ?: error("expected text")

private fun SqlValue?.asLongRequired(): Long = when (this) {
    is SqlValue.Integer -> value
    is SqlValue.Real -> value.toLong()
    is SqlValue.Text -> value.toLong()
    else -> error("expected integer")
}

private fun SqlValue?.asBlobOrNull(): ByteArray? = (this as? SqlValue.Blob)?.value
