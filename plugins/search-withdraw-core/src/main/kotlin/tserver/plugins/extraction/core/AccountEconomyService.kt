package tserver.plugins.extraction.core

import tserver.api.io.CallbackTarget
import tserver.api.io.CompletionSink
import tserver.api.io.IoFailure
import tserver.api.io.IoOptions
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.io.IoWork
import tserver.api.io.PluginIo
import tserver.api.storage.CommitLookup
import tserver.api.storage.CommitState
import tserver.api.storage.PluginStorage
import tserver.api.storage.QuerySpec
import tserver.api.storage.SqlRows
import tserver.api.storage.SqlValue
import tserver.api.storage.StorageReadResult
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionResult
import java.util.Locale

internal class AccountEconomyService(
    private val storage: PluginStorage,
    private val callbackTarget: CallbackTarget,
    private val io: PluginIo,
) {
    fun configure(
        request: ConfigureCoreRequest,
        sink: CompletionSink<CoreResult<ConfigureCoreResult>>,
        options: IoOptions,
    ): IoSubmission {
        val mutationKey = tserver.api.storage.MutationKey(
            "config.apply:${sha256(request.operationKey.toByteArray(Charsets.UTF_8))}",
        )
        return storage.findCommit(
            mutationKey,
            callbackTarget.sink { lookup ->
                when (lookup.state) {
                    CommitState.FOUND -> readConfig(sink, options) {
                        if (it.digest != CoreConfigurationCodec.digest(request.config)) {
                            sink.handle(CoreResult.Rejected(CoreErrorCode.CONFIG_CONFLICT, "configuration commit belongs to different parameters"))
                        } else {
                            sink.handle(
                                CoreResult.Success(
                                    ConfigureCoreResult(it.version, it.digest, it.config.copiedRanks.size),
                                ),
                            )
                        }
                    }
                    CommitState.UNKNOWN -> sink.handle(
                        CoreResult.Rejected(CoreErrorCode.OUTCOME_UNKNOWN, "configuration commit lookup is unknown"),
                    )
                    CommitState.MISSING -> readOptionalConfig(sink, options) { current ->
                        val requestedDigest = CoreConfigurationCodec.digest(request.config)
                        if (current?.digest == requestedDigest) {
                            submitTransaction(
                                CoreConfigurationCodec.bindExistingTransaction(
                                    request.operationKey,
                                    request.config,
                                    current.version,
                                ),
                                sink,
                                options,
                                onCommitted = {
                                    sink.handle(
                                        CoreResult.Success(
                                            ConfigureCoreResult(
                                                current.version,
                                                current.digest,
                                                current.config.copiedRanks.size,
                                            ),
                                        ),
                                    )
                                },
                                onAlreadyCommitted = {
                                    sink.handle(
                                        CoreResult.Success(
                                            ConfigureCoreResult(
                                                current.version,
                                                current.digest,
                                                current.config.copiedRanks.size,
                                            ),
                                        ),
                                    )
                                },
                            )
                            return@readOptionalConfig
                        }
                        val transaction = CoreConfigurationCodec.configureTransaction(
                            request.operationKey,
                            request.config,
                            current?.version ?: 0,
                        )
                        submitTransaction(
                            transaction,
                            sink,
                            options,
                            onCommitted = {
                                readConfig(sink, options) {
                                    sink.handle(
                                        CoreResult.Success(
                                            ConfigureCoreResult(it.version, it.digest, it.config.copiedRanks.size),
                                        ),
                                    )
                                }
                            },
                            onAlreadyCommitted = {
                                readConfig(sink, options) {
                                    sink.handle(
                                        CoreResult.Success(
                                            ConfigureCoreResult(it.version, it.digest, it.config.copiedRanks.size),
                                        ),
                                    )
                                }
                            },
                        )
                    }
                }
            },
            options,
        ).also { rejectSubmission(it, sink) }
    }

    fun ensureAccount(
        request: AccountEnsureRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions,
    ): IoSubmission = readConfig(sink, options) { config ->
        val account = AccountIdentityPolicy.canonicalize(request, config.config)
        if (account == null) {
            sink.handle(CoreResult.Rejected(CoreErrorCode.INVALID_ARGUMENT, "account identity is invalid"))
            return@readConfig
        }
        readStatesForAccountLookup(account.accountId, account.identityKey, account.alias, sink, options) { states ->
            val exact = states.singleOrNull {
                it.identityKey == account.identityKey && it.alias == account.alias
            }
            if (exact != null && states.all { it.accountId == exact.accountId }) {
                sink.handle(CoreResult.Success(exact.snapshot(config.config)))
            } else if (states.isNotEmpty()) {
                sink.handle(
                    CoreResult.Rejected(
                        CoreErrorCode.DUPLICATE_ACCOUNT,
                        "account id, identity, or alias is already bound to a different account",
                    ),
                )
            } else {
                submitTransaction(
                    AccountPlanner.ensureTransaction(account),
                    sink,
                    options,
                    onCommitted = {
                        readStateByAccountId(account.accountId, sink, options) { state ->
                            sink.handle(CoreResult.Success(state.snapshot(config.config)))
                        }
                    },
                    onAlreadyCommitted = {
                        readStateByAccountId(account.accountId, sink, options) { state ->
                            sink.handle(CoreResult.Success(state.snapshot(config.config)))
                        }
                    },
                )
            }
        }
    }

    fun getAccount(
        request: AccountQuery,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions,
    ): IoSubmission = readConfig(sink, options) { config ->
        readStateByAccountId(request.accountId, sink, options) { state ->
            sink.handle(CoreResult.Success(state.snapshot(config.config)))
        }
    }

    fun register(
        request: RegisterAccountRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions,
    ): IoSubmission = readConfig(sink, options) { config ->
        val requested = AccountIdentityPolicy.canonicalize(request, config.config)
        if (requested == null) {
            sink.handle(CoreResult.Rejected(CoreErrorCode.INVALID_ARGUMENT, "account identity is invalid"))
            return@readConfig
        }
        readStatesForAccountLookup(requested.accountId, requested.identityKey, requested.alias, sink, options) { states ->
            val exact = states.singleOrNull {
                it.identityKey == requested.identityKey && it.alias == requested.alias
            }
            val conflicting = states.any {
                val sameExactIdentityAndAlias =
                    it.identityKey == requested.identityKey && it.alias == requested.alias
                !sameExactIdentityAndAlias ||
                    (exact != null && it.accountId != exact.accountId)
            } || (exact != null && states.any { it.accountId == requested.accountId && it.accountId != exact.accountId })
            if (conflicting) {
                sink.handle(
                    CoreResult.Rejected(
                        CoreErrorCode.DUPLICATE_ACCOUNT,
                        "account id, identity, or alias is already bound to a different account",
                    ),
                )
                return@readStatesForAccountLookup
            }
            if (exact != null && exact.credentialHash.isNotEmpty()) {
                sink.handle(CoreResult.Rejected(CoreErrorCode.ALREADY_REGISTERED, "account already has credentials"))
                return@readStatesForAccountLookup
            }
            val salt = CredentialPolicy.saltFor(request.operationKey)
            hashPassword(request.password, salt, config.config.passwordIterations, sink, options) { hash ->
                val built = AccountIdentityPolicy.canonicalize(request, config.config, salt, hash)
                if (built == null) {
                    sink.handle(CoreResult.Rejected(CoreErrorCode.INVALID_ARGUMENT, "account identity is invalid"))
                    return@hashPassword
                }
                val account = exact?.let {
                    built.copy(
                        accountId = it.accountId,
                        identityKey = it.identityKey,
                        alias = it.alias,
                    )
                } ?: built
                val digest = parameterDigest(
                    config.digest,
                    request.operationKey,
                    account.accountId,
                    account.identityKey,
                    account.alias,
                    account.displayName,
                    sha256(salt),
                    sha256(hash),
                    account.credentialIterations.toString(),
                )
                readOperation(request.operationKey, sink, options) { record ->
                    if (record != null) {
                        if (record.parameterDigest != digest) {
                            sink.handle(CoreResult.Rejected(CoreErrorCode.CONFIG_CONFLICT, "operation key was used by different parameters"))
                        } else {
                            recoverOperation(record, config, sink, options) {
                                readStateByAccountId(record.accountId, sink, options) { state ->
                                    sink.handle(CoreResult.Success(state.snapshot(config.config)))
                                }
                            }
                        }
                        return@readOperation
                    }
                    val plan = when {
                        exact == null -> AccountOperationPlanner.registerPlan(account, config.digest)
                        else -> AccountOperationPlanner.existingRegistrationPlan(
                            account,
                            exact.credentialHash,
                            exact.version,
                            config.digest,
                            sha256(salt),
                            sha256(hash),
                            account.credentialIterations,
                        )
                    }
                    runOperation(plan, config, sink, options) {
                        readStateByAccountId(plan.accountId, sink, options) { state ->
                            sink.handle(CoreResult.Success(state.snapshot(config.config)))
                        }
                    }
                }
            }
        }
    }

    fun login(
        request: LoginRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions,
    ): IoSubmission = readConfig(sink, options) { config ->
        readStatesByIdentityOrAlias(request.identityKey.trim(), request.identityKey.trim(), sink, options) { states ->
            val account = states.singleOrNull {
                it.identityKey == request.identityKey.trim() ||
                    it.alias == request.identityKey.trim().lowercase(Locale.ROOT)
            }
            if (account == null || states.size != 1 || account.credentialHash.isEmpty()) {
                sink.handle(CoreResult.Rejected(CoreErrorCode.INVALID_CREDENTIALS, "credentials are invalid"))
                return@readStatesByIdentityOrAlias
            }
            hashPassword(request.password, account.credentialSalt, account.credentialIterations, sink, options) { actual ->
                if (!CredentialPolicy.matches(account.credentialHash, actual)) {
                    sink.handle(CoreResult.Rejected(CoreErrorCode.INVALID_CREDENTIALS, "credentials are invalid"))
                } else {
                    sink.handle(CoreResult.Success(account.snapshot(config.config)))
                }
            }
        }
    }

    fun settlePending(
        request: SettlePendingRequest,
        sink: CompletionSink<CoreResult<SettlePendingResult>>,
        options: IoOptions,
    ): IoSubmission = readConfig(sink, options) { config ->
        readStateByAccountId(request.accountId, sink, options) { state ->
            authenticate(state, request.password, sink, options) {
                val digest = parameterDigest(
                    config.digest,
                    request.operationKey,
                    state.accountId,
                    AccountOperationPlanner.SETTLE_PENDING,
                )
                readOperation(request.operationKey, sink, options) { record ->
                    if (record != null) {
                        recoverOk(record, digest, config, sink, options, ::settleResult)
                        return@readOperation
                    }
                    val (plan, _) = AccountOperationPlanner.settlePendingPlan(
                        request.operationKey,
                        state,
                        config.config,
                        config.digest,
                    )
                    runOperation(plan, config, sink, options, already = false) { applied ->
                        settleResult(plan.operationKey, applied, config, sink, options)
                    }
                }
            }
        }
    }

    fun chargeMatch(
        request: ChargeMatchRequest,
        sink: CompletionSink<CoreResult<AccountMutationOutcome>>,
        options: IoOptions,
    ): IoSubmission = readConfig(sink, options) { config ->
        if (request.amount !in 0..config.config.maxSpend) {
            sink.handle(CoreResult.Rejected(CoreErrorCode.INVALID_ARGUMENT, "charge exceeds configured maxSpend"))
            return@readConfig
        }
        readStateByAccountId(request.accountId, sink, options) { state ->
            val digest = parameterDigest(
                config.digest,
                request.operationKey,
                state.accountId,
                request.matchKey,
                AccountOperationPlanner.CHARGE,
                request.amount.toString(),
            )
            readOperation(request.operationKey, sink, options) { record ->
                if (record != null) {
                    recoverOk(record, digest, config, sink, options, ::mutationResult)
                    return@readOperation
                }
                readCharge(request.accountId, request.matchKey, sink, options) { existingCharge ->
                    if (existingCharge != null) {
                        mutationFromCharge(request.operationKey, existingCharge, state, config, sink)
                        return@readCharge
                    }
                    val plan = AccountOperationPlanner.chargePlan(
                        request.operationKey,
                        state,
                        config.config,
                        config.digest,
                        request.matchKey,
                        request.amount,
                    )
                    runOperation(plan, config, sink, options) {
                        mutationResult(plan.operationKey, false, config, sink, options)
                    }
                }
            }
        }
    }

    fun refundMatch(
        request: RefundMatchRequest,
        sink: CompletionSink<CoreResult<AccountMutationOutcome>>,
        options: IoOptions,
    ): IoSubmission = readConfig(sink, options) { config ->
        readStateByAccountId(request.accountId, sink, options) { state ->
            val digest = parameterDigest(
                config.digest,
                request.operationKey,
                state.accountId,
                request.matchKey,
                AccountOperationPlanner.REFUND,
            )
            readOperation(request.operationKey, sink, options) { record ->
                if (record != null) {
                    recoverOk(record, digest, config, sink, options, ::mutationResult)
                    return@readOperation
                }
                readCharge(request.accountId, request.matchKey, sink, options) { charge ->
                    if (charge == null || charge.state != "CHARGED") {
                        sink.handle(
                            CoreResult.Success(
                                AccountMutationOutcome(
                                    request.operationKey,
                                    state.snapshot(config.config),
                                    0,
                                    AccountMutationDisposition.NOT_REFUNDABLE,
                                ),
                            ),
                        )
                        return@readCharge
                    }
                    if (charge.amount !in 0..config.config.maxSpend) {
                        sink.handle(CoreResult.Rejected(CoreErrorCode.REVIEW_REQUIRED, "charge amount exceeds current config"))
                        return@readCharge
                    }
                    val capacity = config.config.copiedRanks.getOrNull(state.rankIndex)?.capacity
                    if (capacity == null || charge.amount.toLong() > capacity - state.coins) {
                        sink.handle(
                            CoreResult.Rejected(
                                CoreErrorCode.REVIEW_REQUIRED,
                                "refund would exceed the current rank capacity; pending conversion is not automatic",
                            ),
                        )
                        return@readCharge
                    }
                    val plan = AccountOperationPlanner.refundPlan(
                        request.operationKey,
                        state,
                        config.config,
                        config.digest,
                        request.matchKey,
                        charge.amount,
                        charge.parameterDigest,
                    )
                    runOperation(plan, config, sink, options) {
                        mutationResult(plan.operationKey, false, config, sink, options)
                    }
                }
            }
        }
    }

    private fun settleResult(
        operationKey: String,
        already: Boolean,
        config: StoredCoreConfig,
        sink: CompletionSink<CoreResult<SettlePendingResult>>,
        options: IoOptions,
    ) {
        readOperation(operationKey, sink, options) { record ->
            if (record == null || record.state != "APPLIED") {
                sink.handle(CoreResult.Rejected(CoreErrorCode.REVIEW_REQUIRED, "settled operation is not durably applied"))
                return@readOperation
            }
            readStateByAccountId(record.accountId, sink, options) { state ->
                sink.handle(
                    CoreResult.Success(
                        SettlePendingResult(
                            operationKey = operationKey,
                            account = state.snapshot(config.config),
                            creditedAmount = record.resultAmount,
                            promotions = record.resultDetail.takeIf(String::isNotEmpty)?.split('\u0001').orEmpty(),
                            disposition = if (already) AccountMutationDisposition.ALREADY_APPLIED
                            else AccountMutationDisposition.APPLIED,
                        ),
                    ),
                )
            }
        }
    }

    private fun mutationResult(
        operationKey: String,
        already: Boolean,
        config: StoredCoreConfig,
        sink: CompletionSink<CoreResult<AccountMutationOutcome>>,
        options: IoOptions,
    ) {
        readOperation(operationKey, sink, options) { record ->
            if (record == null || record.state != "APPLIED") {
                sink.handle(CoreResult.Rejected(CoreErrorCode.REVIEW_REQUIRED, "account operation is not durably applied"))
                return@readOperation
            }
            readStateByAccountId(record.accountId, sink, options) { state ->
                val disposition = when (record.resultState) {
                    "INSUFFICIENT" -> AccountMutationDisposition.INSUFFICIENT_FUNDS
                    "REFUNDED", "CHARGED" ->
                        if (already) AccountMutationDisposition.ALREADY_APPLIED
                        else AccountMutationDisposition.APPLIED
                    else -> AccountMutationDisposition.ALREADY_APPLIED
                }
                sink.handle(
                    CoreResult.Success(
                        AccountMutationOutcome(
                            operationKey,
                            state.snapshot(config.config),
                            record.resultAmount,
                            disposition,
                        ),
                    ),
                )
            }
        }
    }

    private fun <T : Any> recoverOk(
        record: StoredOperation,
        expectedDigest: String,
        config: StoredCoreConfig,
        sink: CompletionSink<CoreResult<T>>,
        options: IoOptions,
        completion: (String, Boolean, StoredCoreConfig, CompletionSink<CoreResult<T>>, IoOptions) -> Unit,
    ) {
        if (record.parameterDigest != expectedDigest) {
            sink.handle(
                CoreResult.Rejected(CoreErrorCode.CONFIG_CONFLICT, "operation key was used by different parameters"),
            )
            return
        }
        recoverOperation(record, config, sink, options) {
            completion(record.operationKey, true, config, sink, options)
        }
    }

    private fun runOperation(
        plan: AccountOperationPlan,
        config: StoredCoreConfig,
        sink: CompletionSink<*>,
        options: IoOptions,
        already: Boolean = false,
        onApplied: (Boolean) -> Unit,
    ): IoSubmission {
        val intent = AccountOperationPlanner.operationIntentRequest(plan)
        return storage.transact(
            intent,
            callbackTarget.sink { result ->
                when (result) {
                    is TransactionResult.Committed,
                    is TransactionResult.AlreadyCommitted,
                    -> storage.transact(
                        plan.request,
                        callbackTarget.sink { applied ->
                            when (applied) {
                                is TransactionResult.Committed -> {
                                    if (applied.receipt.fingerprint != plan.requestFingerprint) {
                                        handleRejected(
                                            sink,
                                            CoreErrorCode.REVIEW_REQUIRED,
                                            "committed receipt fingerprint does not match the operation plan",
                                        )
                                    } else {
                                        onApplied(already)
                                    }
                                }
                                is TransactionResult.AlreadyCommitted -> {
                                    if (applied.receipt.fingerprint != plan.requestFingerprint) {
                                        handleRejected(
                                            sink,
                                            CoreErrorCode.REVIEW_REQUIRED,
                                            "existing receipt fingerprint does not match the operation plan",
                                        )
                                    } else {
                                        onApplied(true)
                                    }
                                }
                                is TransactionResult.KeyConflict -> handleRejected(
                                    sink,
                                    CoreErrorCode.KEY_CONFLICT,
                                    "account operation key was used by different request",
                                )
                                is TransactionResult.PreconditionFailed -> {
                                    if (plan.operation == AccountOperationPlanner.REFUND) {
                                        handleRejected(
                                            sink,
                                            CoreErrorCode.REVIEW_REQUIRED,
                                            "refund precondition changed; rank capacity was not restored automatically",
                                        )
                                    } else {
                                        handleRejected(
                                            sink,
                                            CoreErrorCode.VERSION_CONFLICT,
                                            "account state changed before the operation could commit",
                                        )
                                    }
                                }
                                is TransactionResult.Failed -> handleRejected(
                                    sink,
                                    CoreErrorCode.STORAGE_FAILED,
                                    applied.reason.name,
                                )
                                TransactionResult.OutcomeUnknown -> handleRejected(
                                    sink,
                                    CoreErrorCode.OUTCOME_UNKNOWN,
                                    "account operation outcome is unknown",
                                )
                            }
                        },
                        options,
                    ).also { rejectSubmission(it, sink) }
                    is TransactionResult.KeyConflict -> handleRejected(
                        sink,
                        CoreErrorCode.KEY_CONFLICT,
                        "operation intent key was used by different request",
                    )
                    is TransactionResult.PreconditionFailed -> handleRejected(
                        sink,
                        CoreErrorCode.STORAGE_FAILED,
                        "operation intent precondition failed",
                    )
                    is TransactionResult.Failed -> handleRejected(
                        sink,
                        CoreErrorCode.STORAGE_FAILED,
                        result.reason.name,
                    )
                    TransactionResult.OutcomeUnknown -> handleRejected(
                        sink,
                        CoreErrorCode.OUTCOME_UNKNOWN,
                        "operation intent outcome is unknown",
                    )
                }
            },
            options,
        ).also { rejectSubmission(it, sink) }
    }

    private fun recoverOperation(
        record: StoredOperation,
        config: StoredCoreConfig,
        sink: CompletionSink<*>,
        options: IoOptions,
        onApplied: () -> Unit,
    ): IoSubmission {
        when (record.state) {
            "APPLIED" -> {
                onApplied()
                return tserver.api.io.IoSubmission.Accepted(NoopTicket)
            }
            "FAILED", "REVIEW" -> {
                handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "account operation requires review")
                return tserver.api.io.IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
            "PREPARED", "UNKNOWN" -> Unit
            else -> {
                handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "account operation state is invalid")
                return tserver.api.io.IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
        }
        return storage.findCommit(
            AccountOperationPlanner.applyKey(record.operationKey),
            callbackTarget.sink { lookup ->
                when (lookup.state) {
                    CommitState.FOUND -> {
                        if (lookup.receipt?.fingerprint != record.requestFingerprint) {
                            handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "commit receipt fingerprint mismatch")
                        } else {
                            readOperation(record.operationKey, sink, options) { confirmed ->
                                if (confirmed?.state == "APPLIED") onApplied()
                                else handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "commit receipt has no applied business state")
                            }
                        }
                    }
                    CommitState.MISSING -> replayStoredOperation(record, sink, options, onApplied)
                    CommitState.UNKNOWN -> handleRejected(
                        sink,
                        CoreErrorCode.OUTCOME_UNKNOWN,
                        "account operation commit lookup is unknown",
                    )
                }
            },
            options,
        ).also { rejectSubmission(it, sink) }
    }

    private fun replayStoredOperation(
        record: StoredOperation,
        sink: CompletionSink<*>,
        options: IoOptions,
        onApplied: () -> Unit,
    ): IoSubmission = storage.transact(
        record.request,
        callbackTarget.sink { result ->
            when (result) {
                is TransactionResult.Committed,
                is TransactionResult.AlreadyCommitted,
                -> {
                    val receipt = when (result) {
                        is TransactionResult.Committed -> result.receipt
                        is TransactionResult.AlreadyCommitted -> result.receipt
                    }
                    if (receipt.fingerprint != record.requestFingerprint) {
                        handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "replayed commit fingerprint mismatch")
                    } else {
                        readOperation(record.operationKey, sink, options) { confirmed ->
                            if (confirmed?.state == "APPLIED") onApplied()
                            else handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "replayed commit has no applied business state")
                        }
                    }
                }
                is TransactionResult.KeyConflict -> handleRejected(
                    sink,
                    CoreErrorCode.KEY_CONFLICT,
                    "stored operation key is bound to a different request",
                )
                is TransactionResult.PreconditionFailed -> handleRejected(
                    sink,
                    if (record.operation == AccountOperationPlanner.REFUND) CoreErrorCode.REVIEW_REQUIRED
                    else CoreErrorCode.VERSION_CONFLICT,
                    "stored operation no longer satisfies its preconditions",
                )
                is TransactionResult.Failed -> handleRejected(
                    sink,
                    CoreErrorCode.STORAGE_FAILED,
                    result.reason.name,
                )
                TransactionResult.OutcomeUnknown -> handleRejected(
                    sink,
                    CoreErrorCode.OUTCOME_UNKNOWN,
                    "replayed operation outcome is unknown",
                )
            }
        },
        options,
    ).also { rejectSubmission(it, sink) }

    private fun authenticate(
        state: AccountStateSnapshot,
        password: String,
        sink: CompletionSink<*>,
        options: IoOptions,
        onAuthenticated: () -> Unit,
    ): IoSubmission {
        if (state.credentialHash.isEmpty()) {
            handleRejected(sink, CoreErrorCode.INVALID_CREDENTIALS, "credentials are invalid")
            return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
        }
        return hashPassword(password, state.credentialSalt, state.credentialIterations, sink, options) { actual ->
            if (CredentialPolicy.matches(state.credentialHash, actual)) onAuthenticated()
            else handleRejected(sink, CoreErrorCode.INVALID_CREDENTIALS, "credentials are invalid")
        }
    }

    private fun hashPassword(
        password: String,
        salt: ByteArray,
        iterations: Int,
        sink: CompletionSink<*>,
        options: IoOptions,
        onHash: (ByteArray) -> Unit,
    ): IoSubmission {
        val workerOptions = options.copy(
            timeoutMillis = minOf(options.timeoutMillis.coerceAtLeast(1), AUTH_TIMEOUT_MILLIS),
            maxResultBytes = minOf(options.maxResultBytes.coerceAtLeast(64), AUTH_MAX_RESULT_BYTES),
        )
        val submission = io.submit(
            workerOptions,
            callbackTarget.sink { result ->
                when (result) {
                    is IoResult.Completed -> {
                        val bytes = (result.value as? IoValue.Bytes)?.value
                        if (bytes == null) handleRejected(sink, CoreErrorCode.STORAGE_FAILED, "password hash result is invalid")
                        else onHash(bytes)
                    }
                    is IoResult.Failed -> handleRejected(sink, CoreErrorCode.STORAGE_FAILED, result.reason.name)
                    IoResult.CancelledBeforeStart -> handleRejected(sink, CoreErrorCode.STORAGE_FAILED, "password hash was cancelled")
                    is IoResult.OutcomeUnknown -> handleRejected(sink, CoreErrorCode.OUTCOME_UNKNOWN, "password hash outcome is unknown")
                }
            },
            IoWork { IoValue.Bytes(CredentialPolicy.hash(password, salt, iterations)) },
        )
        return submission.also { rejectSubmission(it, sink) }
    }

    internal fun readConfig(
        sink: CompletionSink<*>,
        options: IoOptions,
        onConfig: (StoredCoreConfig) -> Unit,
    ): IoSubmission = readOptionalConfig(sink, options) {
        if (it == null) handleRejected(sink, CoreErrorCode.CONFIG_REQUIRED, "core configuration is not installed")
        else onConfig(it)
    }

    private fun readOptionalConfig(
        sink: CompletionSink<*>,
        options: IoOptions,
        onConfig: (StoredCoreConfig?) -> Unit,
    ): IoSubmission = submitRead(
        QuerySpec(
            "SELECT config_version, config_digest, config_payload, config_byte_count FROM core_config WHERE id = 1",
            maxRows = 1,
            maxBytes = 1024 * 1024,
        ),
        sink,
        options,
    ) { rows ->
        val row = rows.rows.singleOrNull()
        if (row == null) {
            onConfig(null)
            return@submitRead
        }
        val config = try {
            require(row.size == 4)
            val payload = requireNotNull((row[2] as? SqlValue.Blob)?.value)
            require(row[3].long() == payload.size.toLong())
            val digest = row[1].text()
            require(sha256(payload) == digest)
            StoredCoreConfig(row[0].long(), digest, payload, CoreConfigurationCodec.decode(payload))
        } catch (_: Exception) {
            handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "core configuration is corrupt")
            return@submitRead
        }
        onConfig(config)
    }

    private fun readStateByAccountId(
        accountId: String,
        sink: CompletionSink<*>,
        options: IoOptions,
        onState: (AccountStateSnapshot) -> Unit,
    ): IoSubmission = readStates(
        "WHERE a.account_id = ?",
        listOf(SqlValue.Text(accountId)),
        sink,
        options,
    ) { states ->
        val state = states.singleOrNull()
        if (state == null) handleRejected(sink, CoreErrorCode.ACCOUNT_NOT_FOUND, accountId)
        else onState(state)
    }

    private fun readStatesByIdentityOrAlias(
        identityKey: String,
        alias: String,
        sink: CompletionSink<*>,
        options: IoOptions,
        onStates: (List<AccountStateSnapshot>) -> Unit,
    ): IoSubmission = readStates(
        "WHERE a.identity_key = ? OR a.alias = ?",
        listOf(SqlValue.Text(identityKey), SqlValue.Text(alias.trim().lowercase(Locale.ROOT))),
        sink,
        options,
    ) { states -> onStates(states) }

    /**
     * Registration and anonymous-account creation look up all three identifiers.
     * A caller cannot attach credentials to an existing identity/alias by merely
     * supplying a different account id.
     */
    private fun readStatesForAccountLookup(
        accountId: String,
        identityKey: String,
        alias: String,
        sink: CompletionSink<*>,
        options: IoOptions,
        onStates: (List<AccountStateSnapshot>) -> Unit,
    ): IoSubmission = readStates(
        "WHERE a.account_id = ? OR a.identity_key = ? OR a.alias = ?",
        listOf(
            SqlValue.Text(accountId),
            SqlValue.Text(identityKey),
            SqlValue.Text(alias.trim().lowercase(Locale.ROOT)),
        ),
        sink,
        options,
    ) { states -> onStates(states) }

    private fun readStates(
        where: String,
        bindings: List<SqlValue>,
        sink: CompletionSink<*>,
        options: IoOptions,
        onStates: (List<AccountStateSnapshot>) -> Unit,
    ): IoSubmission = submitRead(
        QuerySpec(
            """
            SELECT a.account_id, a.identity_key, a.alias, a.display_name,
                   a.credential_salt, a.credential_hash, a.credential_iterations,
                   a.web_auth_until,
                   s.rank_index, s.coins, s.pending, s.wins_in_rank,
                   s.match_spend, s.version, s.updated_at
            FROM accounts a
            LEFT JOIN account_state_v2 s ON s.account_id = a.account_id
            $where
            LIMIT 4
            """.trimIndent(),
            bindings,
            maxRows = 4,
            maxBytes = 128 * 1024,
        ),
        sink,
        options,
    ) { rows ->
        val states = try {
            rows.rows.map(::stateFromRow)
        } catch (_: Exception) {
            handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "account state row is corrupt")
            return@submitRead
        }
        onStates(states)
    }

    private fun stateFromRow(row: List<SqlValue>): AccountStateSnapshot {
        require(row.size == 15)
        require(row[8] !is SqlValue.Null) { "account state v2 is missing" }
        return AccountStateSnapshot(
            accountId = row[0].text(),
            identityKey = row[1].text(),
            alias = row[2].text(),
            displayName = row[3].text(),
            credentialSalt = (row[4] as SqlValue.Blob).value,
            credentialHash = (row[5] as SqlValue.Blob).value,
            credentialIterations = row[6].long().toInt(),
            webAuthUntil = row[7].long(),
            rankIndex = row[8].long().toInt(),
            coins = row[9].long(),
            pending = row[10].long(),
            winsInRank = row[11].long().toInt(),
            matchSpend = row[12].long().toInt(),
            version = row[13].long(),
            updatedAt = row[14].long(),
        )
    }

    private fun readOperation(
        operationKey: String,
        sink: CompletionSink<*>,
        options: IoOptions,
        onOperation: (StoredOperation?) -> Unit,
    ): IoSubmission = submitRead(
        QuerySpec(
            """
            SELECT operation_key, account_id, operation, parameter_digest,
                   request_fingerprint, request_payload, request_byte_count,
                   state, result_amount, result_state, result_detail
            FROM account_operations
            WHERE operation_key = ?
            """.trimIndent(),
            listOf(SqlValue.Text(operationKey)),
            maxRows = 1,
            maxBytes = 2 * 1024 * 1024,
        ),
        sink,
        options,
    ) { rows ->
        val row = rows.rows.singleOrNull()
        if (row == null) {
            onOperation(null)
            return@submitRead
        }
        val operation = try {
            require(row.size == 11)
            val payload = requireNotNull((row[5] as? SqlValue.Blob)?.value)
            require(row[6].long() == payload.size.toLong())
            val request = CanonicalTransactionCodec.decode(payload)
            require(request.key == AccountOperationPlanner.applyKey(row[0].text()))
            require(row[4].text() == CanonicalTransactionCodec.hostTransactionFingerprint(request))
            StoredOperation(
                operationKey = row[0].text(),
                accountId = row[1].text(),
                operation = row[2].text(),
                parameterDigest = row[3].text(),
                requestFingerprint = row[4].text(),
                request = request,
                state = row[7].text(),
                resultAmount = row[8].long(),
                resultState = row[9].text(),
                resultDetail = row[10].text(),
            )
        } catch (_: Exception) {
            handleRejected(sink, CoreErrorCode.REVIEW_REQUIRED, "account operation is corrupt")
            return@submitRead
        }
        onOperation(operation)
    }

    private data class ChargeRecord(val amount: Int, val parameterDigest: String, val state: String)

    private fun readCharge(
        accountId: String,
        matchKey: String,
        sink: CompletionSink<*>,
        options: IoOptions,
        onCharge: (ChargeRecord?) -> Unit,
    ): IoSubmission = submitRead(
        QuerySpec(
            """
            SELECT amount, parameter_digest, state
            FROM account_ledger_v2
            WHERE account_id = ? AND match_key = ? AND operation = ?
            """.trimIndent(),
            listOf(
                SqlValue.Text(accountId),
                SqlValue.Text(matchKey),
                SqlValue.Text(AccountOperationPlanner.CHARGE),
            ),
            maxRows = 1,
            maxBytes = 8192,
        ),
        sink,
        options,
    ) { rows ->
        val row = rows.rows.singleOrNull()
        onCharge(
            row?.let {
                require(it.size == 3)
                ChargeRecord(it[0].long().toInt(), it[1].text(), it[2].text())
            },
        )
    }

    private fun mutationFromCharge(
        operationKey: String,
        charge: ChargeRecord,
        state: AccountStateSnapshot,
        config: StoredCoreConfig,
        sink: CompletionSink<CoreResult<AccountMutationOutcome>>,
    ) {
        val disposition = when (charge.state) {
            "CHARGED" -> AccountMutationDisposition.ALREADY_APPLIED
            "INSUFFICIENT" -> AccountMutationDisposition.INSUFFICIENT_FUNDS
            else -> AccountMutationDisposition.NOT_REFUNDABLE
        }
        sink.handle(
            CoreResult.Success(
                AccountMutationOutcome(
                    operationKey = operationKey,
                    account = state.snapshot(config.config),
                    amount = charge.amount.toLong(),
                    disposition = disposition,
                ),
            ),
        )
    }

    private fun classifyIdentityRows(
        account: CanonicalAccount,
        states: List<AccountStateSnapshot>,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
    ): IoSubmission? {
        val identity = states.firstOrNull { it.identityKey == account.identityKey }
        val alias = states.firstOrNull { it.alias == account.alias }
        return when {
            identity != null && identity.alias == account.alias -> {
                sink.handle(CoreResult.Rejected(CoreErrorCode.DUPLICATE_ACCOUNT, "identity already owns the requested account"))
                IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
            identity != null -> {
                sink.handle(CoreResult.Rejected(CoreErrorCode.DUPLICATE_ACCOUNT, "identity already owns another alias"))
                IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
            alias != null -> {
                sink.handle(CoreResult.Rejected(CoreErrorCode.DUPLICATE_ACCOUNT, "alias already belongs to another identity"))
                IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
            else -> null
        }
    }

    private fun submitRead(
        query: QuerySpec,
        sink: CompletionSink<*>,
        options: IoOptions,
        onRows: (SqlRows) -> Unit,
    ): IoSubmission = storage.read(
        query,
        callbackTarget.sink { result ->
            val rows = result.rows
            if (rows == null) handleRejected(
                sink,
                CoreErrorCode.STORAGE_FAILED,
                result.failure?.name ?: "storage read failed",
            ) else onRows(rows)
        },
        options,
    ).also { rejectSubmission(it, sink) }

    private fun submitTransaction(
        request: TransactionRequest,
        sink: CompletionSink<*>,
        options: IoOptions,
        onCommitted: () -> Unit,
        onAlreadyCommitted: () -> Unit,
    ): IoSubmission = storage.transact(
        request,
        callbackTarget.sink { result ->
            when (result) {
                is TransactionResult.Committed -> onCommitted()
                is TransactionResult.AlreadyCommitted -> onAlreadyCommitted()
                is TransactionResult.KeyConflict -> handleRejected(sink, CoreErrorCode.KEY_CONFLICT, "mutation key conflict")
                is TransactionResult.PreconditionFailed -> handleRejected(sink, CoreErrorCode.VERSION_CONFLICT, "precondition failed")
                is TransactionResult.Failed -> handleRejected(sink, CoreErrorCode.STORAGE_FAILED, result.reason.name)
                TransactionResult.OutcomeUnknown -> handleRejected(sink, CoreErrorCode.OUTCOME_UNKNOWN, "transaction outcome is unknown")
            }
        },
        options,
    ).also { rejectSubmission(it, sink) }

    private fun rejectSubmission(submission: IoSubmission, sink: CompletionSink<*>) {
        if (submission is IoSubmission.Rejected) {
            handleRejected(sink, CoreErrorCode.STORAGE_FAILED, submission.reason.name)
        }
    }

    private fun handleRejected(sink: CompletionSink<*>, code: CoreErrorCode, detail: String) {
        @Suppress("UNCHECKED_CAST")
        (sink as CompletionSink<CoreResult<Any>>).handle(CoreResult.Rejected(code, detail))
    }

    private data class StoredOperation(
        val operationKey: String,
        val accountId: String,
        val operation: String,
        val parameterDigest: String,
        val requestFingerprint: String,
        val request: TransactionRequest,
        val state: String,
        val resultAmount: Long,
        val resultState: String,
        val resultDetail: String,
    )

    private object NoopTicket : tserver.api.io.TaskTicket {
        override fun snapshot() = tserver.api.io.TaskSnapshot(
            0,
            tserver.api.io.TaskExecution.FINISHED,
            tserver.api.io.TaskDelivery.EXECUTED,
            false,
        )
        override fun cancel() = false
    }

    private companion object {
        const val AUTH_TIMEOUT_MILLIS = 5_000L
        const val AUTH_MAX_RESULT_BYTES = 128
    }
}

private fun SqlValue.text(): String = (this as SqlValue.Text).value
private fun SqlValue.long(): Long = when (this) {
    is SqlValue.Integer -> value
    is SqlValue.Real -> value.toLong()
    else -> error("expected integer")
}
