package tserver.plugins.extraction.core

import tserver.api.io.CompletionSink
import tserver.api.io.IoOptions
import tserver.api.io.IoSubmission
import tserver.api.service.PluginServiceId
import java.util.Collections
import java.util.Locale

val SEARCH_WITHDRAW_CORE_SERVICE = PluginServiceId("tserver-search-withdraw-core", apiVersion = 1)

/**
 * Authentication and pending-to-balance settlement exist in this prototype, but
 * authenticated reward crediting and the old-ledger migration are not complete.
 * Every settlement reward therefore remains pending, and this implementation
 * must not replace the production account store.
 */
object SearchWithdrawCorePrototypePolicy {
    const val PRODUCTION_TAKEOVER_ALLOWED = false
    const val REWARD_DESTINATION = "PENDING_ONLY"
}

enum class CoreErrorCode {
    INVALID_ARGUMENT,
    ACCOUNT_NOT_FOUND,
    USERNAME_CONFLICT,
    IDENTITY_CONFLICT,
    DUPLICATE_ACCOUNT,
    SETTLEMENT_NOT_FOUND,
    SETTLEMENT_NOT_PREPARED,
    SETTLEMENT_COMPLETE,
    FACT_MISMATCH,
    KEY_CONFLICT,
    VERSION_CONFLICT,
    CONFIG_REQUIRED,
    CONFIG_CONFLICT,
    INVALID_CREDENTIALS,
    INSUFFICIENT_FUNDS,
    NOT_REFUNDABLE,
    PENDING_LIMIT,
    NOT_AUTHORIZED,
    ALREADY_REGISTERED,
    ATTEMPT_NOT_FOUND,
    ATTEMPT_MISMATCH,
    REVIEW_REQUIRED,
    STORAGE_FAILED,
    OUTCOME_UNKNOWN,
}

sealed interface CoreResult<out T> {
    data class Success<T>(val value: T) : CoreResult<T>
    data class Rejected(val code: CoreErrorCode, val detail: String? = null) : CoreResult<Nothing>
}

data class AccountEnsureRequest(
    val operationKey: String,
    val accountId: String,
    val identityKey: String,
    val alias: String,
    val displayName: String,
) {
    init {
        require(validOperationKey(operationKey))
        require(accountId.matches(BOUNDED_TEXT) && accountId.length <= 128)
        require(identityKey.matches(BOUNDED_TEXT) && identityKey.length <= 256)
        require(alias.matches(BOUNDED_TEXT) && alias.length <= 128)
        require(displayName.isNotBlank() && displayName.length <= 128)
    }

    private companion object {
        val BOUNDED_TEXT = Regex("[^\\u0000-\\u001f]{1,256}")
    }
}

data class AccountQuery(val accountId: String)

data class AccountSnapshot(
    val accountId: String,
    val identityKey: String,
    val alias: String,
    val displayName: String,
    val rankIndex: Int,
    val coins: Long,
    val pending: Long,
    val winsInRank: Int,
    val matchSpend: Int,
    val capacity: Long,
    val pendingCap: Long,
    val webAuthUntil: Long,
    val version: Long,
    val updatedAt: Long,
)

data class SettlementMemberFact(
    val participantId: String,
    val accountId: String,
    val slot: Int,
    val won: Boolean,
    val mineKey: String,
    val reward: Long,
) {
    init {
        require(participantId.isNotBlank() && participantId.length <= 256)
        require(accountId.isNotBlank() && accountId.length <= 128)
        require(slot in 0..63)
        require(mineKey.length <= 128 && '\u0000' !in mineKey)
        require(reward in 0..EconomyRules.MAX_COINS)
    }
}

data class PrepareSettlementRequest(
    val matchKey: String,
    /** 必须等于准备结算时的 core 配置版本；配置更新后旧事实不能静默换用新规则。 */
    val ruleVersion: Int,
    val members: List<SettlementMemberFact>,
) {
    val copiedMembers: List<SettlementMemberFact> = Collections.unmodifiableList(members.toList())

    init {
        require(matchKey.isNotBlank() && matchKey.length <= 256 && '\u0000' !in matchKey)
        require(ruleVersion in 1..1_000_000)
        require(members.size in 1..MAX_MEMBERS)
        require(members.map { it.participantId }.toSet().size == members.size)
        require(members.map { it.slot }.toSet().size == members.size)
    }
}

enum class PrepareDisposition { PREPARED, ALREADY_PREPARED }

data class PreparedSettlement(
    val matchKey: String,
    val factDigest: String,
    val memberCount: Int,
    val disposition: PrepareDisposition,
)

data class SettleSettlementRequest(
    val matchKey: String,
    val attemptNo: Long,
) {
    init {
        require(matchKey.isNotBlank() && matchKey.length <= 256 && '\u0000' !in matchKey)
        require(attemptNo in 1..1_000_000)
    }
}

enum class SettleDisposition {
    APPLIED,
    ALREADY_APPLIED,
    ALREADY_COMPLETE,
}

data class SettlementOutcome(
    val matchKey: String,
    val attemptNo: Long,
    val mutationKey: String?,
    val requestFingerprint: String?,
    val disposition: SettleDisposition,
)

data class AttemptQuery(
    val matchKey: String,
    val attemptNo: Long,
)

data class SettlementAttemptSnapshot(
    val matchKey: String,
    val attemptNo: Long,
    val mutationKey: String,
    val requestFingerprint: String,
    val requestByteCount: Int,
    val state: String,
    val updatedAt: Long,
)

data class SettlementReviewRequest(
    val matchKey: String,
    val code: CoreErrorCode,
    val detail: String,
) {
    init {
        require(matchKey.isNotBlank() && matchKey.length <= 256 && '\u0000' !in matchKey)
        require(detail.length <= 1024 && '\u0000' !in detail)
    }
}

data class RecoveryAttemptCursor(
    val updatedAt: Long,
    val matchKey: String,
    val attemptNo: Long,
)

data class RecoverableAttempt(
    val query: AttemptQuery,
    val updatedAt: Long,
)

data class SettlementRecoveryCursor(
    val preparedAt: Long,
    val matchKey: String,
)

data class RecoverableSettlement(
    val matchKey: String,
    val preparedAt: Long,
)

data class RankPolicy(
    val name: String,
    val capacity: Long,
    val winsRequired: Int,
) {
    init {
        require(name.matches(Regex("[^,:\\s]{1,16}")))
        require(capacity in 0..EconomyRules.MAX_COINS)
        require(winsRequired in 0..1000)
    }
}

data class CoreEconomyConfig(
    val ranks: List<RankPolicy>,
    val pendingCap: Long,
    val maxSpend: Int,
    val startingCoins: Long,
    val defaultSpend: Int,
    val passwordIterations: Int,
) {
    val copiedRanks: List<RankPolicy> = Collections.unmodifiableList(ranks.toList())

    init {
        require(ranks.size in 2..16)
        require(ranks.zipWithNext().all { (low, high) -> high.capacity >= low.capacity })
        require(ranks.dropLast(1).all { it.winsRequired > 0 })
        require(ranks.map { it.name.lowercase(Locale.ROOT) }.toSet().size == ranks.size)
        require(pendingCap in 0..EconomyRules.MAX_COINS)
        require(maxSpend in 0..EconomyRules.MAX_SPEND)
        require(startingCoins in 0..EconomyRules.MAX_COINS)
        require(defaultSpend in 0..maxSpend)
        require(passwordIterations in 1_000..2_000_000)
    }
}

data class ConfigureCoreRequest(
    val operationKey: String,
    val config: CoreEconomyConfig,
) {
    init {
        require(validOperationKey(operationKey))
    }
}

data class ConfigureCoreResult(
    val configVersion: Long,
    val configDigest: String,
    val rankCount: Int,
)

data class RegisterAccountRequest(
    val operationKey: String,
    val accountId: String,
    val identityKey: String,
    val alias: String,
    val displayName: String,
    val password: String,
) {
    init {
        require(validOperationKey(operationKey))
        require(accountId.isNotBlank() && accountId.length <= 128)
        require(identityKey.isNotBlank() && identityKey.length <= 256)
        require(alias.isNotBlank() && alias.length <= 128)
        require(displayName.isNotBlank() && displayName.length <= 128)
        PasswordPolicy.validate(password)
    }
}

data class LoginRequest(
    val identityKey: String,
    val password: String,
)

data class SettlePendingRequest(
    val operationKey: String,
    val accountId: String,
    val password: String,
) {
    init {
        require(validOperationKey(operationKey))
        require(accountId.isNotBlank() && accountId.length <= 128)
        PasswordPolicy.validate(password)
    }
}

data class ChargeMatchRequest(
    val operationKey: String,
    val accountId: String,
    val matchKey: String,
    val amount: Int,
) {
    init {
        require(validOperationKey(operationKey))
        require(accountId.isNotBlank() && accountId.length <= 128)
        require(matchKey.isNotBlank() && matchKey.length <= 256 && '\u0000' !in matchKey)
        require(amount in 0..EconomyRules.MAX_SPEND)
    }
}

data class RefundMatchRequest(
    val operationKey: String,
    val accountId: String,
    val matchKey: String,
) {
    init {
        require(validOperationKey(operationKey))
        require(accountId.isNotBlank() && accountId.length <= 128)
        require(matchKey.isNotBlank() && matchKey.length <= 256 && '\u0000' !in matchKey)
    }
}

enum class AccountMutationDisposition {
    APPLIED,
    ALREADY_APPLIED,
    INSUFFICIENT_FUNDS,
    NOT_REFUNDABLE,
}

data class AccountMutationOutcome(
    val operationKey: String,
    val account: AccountSnapshot,
    val amount: Long,
    val disposition: AccountMutationDisposition,
    val promotions: List<String> = emptyList(),
)

data class SettlePendingResult(
    val operationKey: String,
    val account: AccountSnapshot,
    val creditedAmount: Long,
    val promotions: List<String>,
    val disposition: AccountMutationDisposition,
)

/**
 * Typed in-process core contract. Cross-plugin callers use the generic
 * PluginServiceCall contract and IoValue DTO records; they never receive this object.
 */
interface SearchWithdrawCoreApi {
    fun ensureAccount(
        request: AccountEnsureRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun getAccount(
        request: AccountQuery,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun prepareSettlement(
        request: PrepareSettlementRequest,
        sink: CompletionSink<CoreResult<PreparedSettlement>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun settleSettlement(
        request: SettleSettlementRequest,
        sink: CompletionSink<CoreResult<SettlementOutcome>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun inspectAttempt(
        request: AttemptQuery,
        sink: CompletionSink<CoreResult<SettlementAttemptSnapshot>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun recoverAttempt(
        request: AttemptQuery,
        sink: CompletionSink<CoreResult<SettlementOutcome>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun listRecoverableAttempts(
        after: RecoveryAttemptCursor? = null,
        limit: Int = 16,
        sink: CompletionSink<CoreResult<List<RecoverableAttempt>>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun listPreparedSettlementsWithoutAttempts(
        after: SettlementRecoveryCursor? = null,
        limit: Int = 16,
        sink: CompletionSink<CoreResult<List<RecoverableSettlement>>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun markAttemptReview(
        request: AttemptQuery,
        code: CoreErrorCode,
        detail: String,
        sink: CompletionSink<CoreResult<Unit>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun markSettlementReview(
        request: SettlementReviewRequest,
        sink: CompletionSink<CoreResult<Unit>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun configureCore(
        request: ConfigureCoreRequest,
        sink: CompletionSink<CoreResult<ConfigureCoreResult>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun registerAccount(
        request: RegisterAccountRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun login(
        request: LoginRequest,
        sink: CompletionSink<CoreResult<AccountSnapshot>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun settlePending(
        request: SettlePendingRequest,
        sink: CompletionSink<CoreResult<SettlePendingResult>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun chargeMatch(
        request: ChargeMatchRequest,
        sink: CompletionSink<CoreResult<AccountMutationOutcome>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission

    fun refundMatch(
        request: RefundMatchRequest,
        sink: CompletionSink<CoreResult<AccountMutationOutcome>>,
        options: IoOptions = IoOptions(),
    ): IoSubmission
}

internal fun <T : Any> CompletionSink<T>.handle(value: T) {
    handler.handle(value)
}

internal object EconomyRules {
    const val MAX_COINS = 1_000_000_000_000L
    const val MAX_SPEND = 10
    const val GUEST_RANK_INDEX = 0
    const val DEFAULT_PENDING_CAP = 0L
}

internal const val MAX_MEMBERS = 32

internal fun validOperationKey(value: String): Boolean =
    value.length in 16..128 && value.matches(Regex("[A-Za-z0-9_.:-]+"))

internal object PasswordPolicy {
    fun validate(password: String) {
        require(password.length in 6..256)
        require(password.none(Character::isISOControl))
        require(password.none(Char::isWhitespace))
    }
}
