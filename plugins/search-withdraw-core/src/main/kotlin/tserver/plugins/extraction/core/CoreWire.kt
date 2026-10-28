package tserver.plugins.extraction.core

import tserver.api.io.CallbackTarget
import tserver.api.io.IoValue
import tserver.api.service.PluginServiceCall
import tserver.api.service.PluginServiceCallContext
import tserver.api.service.PluginServiceHandler

internal object CoreMethods {
    const val ENSURE_ACCOUNT = "account.ensure"
    const val GET_ACCOUNT = "account.get"
    const val PREPARE_SETTLEMENT = "settlement.prepare"
    const val SETTLE_SETTLEMENT = "settlement.settle"
    const val INSPECT_ATTEMPT = "settlement.inspectAttempt"
    const val RECOVER_ATTEMPT = "settlement.recoverAttempt"
    const val CONFIGURE_CORE = "core.configure"
    const val REGISTER_ACCOUNT = "account.register"
    const val LOGIN = "account.login"
    const val SETTLE_PENDING = "account.settlePending"
    const val CHARGE_MATCH = "account.charge"
    const val REFUND_MATCH = "account.refund"
}

internal object CoreMethodAuthorization {
    private val roomMethods = setOf(
        CoreMethods.ENSURE_ACCOUNT,
        CoreMethods.GET_ACCOUNT,
        CoreMethods.PREPARE_SETTLEMENT,
        CoreMethods.SETTLE_SETTLEMENT,
        CoreMethods.INSPECT_ATTEMPT,
        CoreMethods.RECOVER_ATTEMPT,
        CoreMethods.CHARGE_MATCH,
        CoreMethods.REFUND_MATCH,
    )
    private val webMethods = setOf(
        CoreMethods.ENSURE_ACCOUNT,
        CoreMethods.GET_ACCOUNT,
        CoreMethods.REGISTER_ACCOUNT,
        CoreMethods.LOGIN,
        CoreMethods.SETTLE_PENDING,
    )
    private val adminMethods = setOf(
        CoreMethods.CONFIGURE_CORE,
        CoreMethods.GET_ACCOUNT,
    )

    fun allows(callerId: String, method: String): Boolean = when (callerId) {
        "tserver-search-withdraw" -> method in roomMethods
        "tserver-search-withdraw-web" -> method in webMethods
        "tserver-search-withdraw-admin" -> method in adminMethods
        else -> false
    }
}

internal object CoreWire {
    fun decodeAccountEnsure(payload: IoValue): AccountEnsureRequest {
        val record = payload.record()
        return AccountEnsureRequest(
            operationKey = record.text("operationKey"),
            accountId = record.text("accountId"),
            identityKey = record.text("identityKey"),
            alias = record.text("alias"),
            displayName = record.text("displayName"),
        )
    }

    fun decodeAccountQuery(payload: IoValue): AccountQuery =
        AccountQuery(payload.record().text("accountId"))

    fun decodePrepareSettlement(payload: IoValue): PrepareSettlementRequest {
        val record = payload.record()
        val members = record.array("members").values.map { value ->
            val member = value.record()
            SettlementMemberFact(
                participantId = member.text("participantId"),
                accountId = member.text("accountId"),
                slot = member.int("slot"),
                won = member.bool("won"),
                mineKey = member.text("mineKey"),
                reward = member.long("reward"),
            )
        }
        return PrepareSettlementRequest(
            matchKey = record.text("matchKey"),
            ruleVersion = record.int("ruleVersion"),
            members = members,
        )
    }

    fun decodeSettleSettlement(payload: IoValue): SettleSettlementRequest {
        val record = payload.record()
        return SettleSettlementRequest(
            matchKey = record.text("matchKey"),
            attemptNo = record.long("attemptNo"),
        )
    }

    fun decodeAttemptQuery(payload: IoValue): AttemptQuery {
        val record = payload.record()
        return AttemptQuery(record.text("matchKey"), record.long("attemptNo"))
    }

    fun decodeConfigureCore(payload: IoValue): ConfigureCoreRequest {
        val record = payload.record()
        val config = record.record("config")
        val ranks = config.array("ranks").values.map { value ->
            val rank = value.record()
            RankPolicy(
                name = rank.text("name"),
                capacity = rank.long("capacity"),
                winsRequired = rank.int("winsRequired"),
            )
        }
        return ConfigureCoreRequest(
            operationKey = record.text("operationKey"),
            config = CoreEconomyConfig(
                ranks = ranks,
                pendingCap = config.long("pendingCap"),
                maxSpend = config.int("maxSpend"),
                startingCoins = config.long("startingCoins"),
                defaultSpend = config.int("defaultSpend"),
                passwordIterations = config.int("passwordIterations"),
            ),
        )
    }

    fun decodeRegisterAccount(payload: IoValue): RegisterAccountRequest {
        val record = payload.record()
        return RegisterAccountRequest(
            operationKey = record.text("operationKey"),
            accountId = record.text("accountId"),
            identityKey = record.text("identityKey"),
            alias = record.text("alias"),
            displayName = record.text("displayName"),
            password = record.text("password"),
        )
    }

    fun decodeLogin(payload: IoValue): LoginRequest {
        val record = payload.record()
        return LoginRequest(
            identityKey = record.text("identityKey"),
            password = record.text("password"),
        )
    }

    fun decodeSettlePending(payload: IoValue): SettlePendingRequest {
        val record = payload.record()
        return SettlePendingRequest(
            operationKey = record.text("operationKey"),
            accountId = record.text("accountId"),
            password = record.text("password"),
        )
    }

    fun decodeChargeMatch(payload: IoValue): ChargeMatchRequest {
        val record = payload.record()
        return ChargeMatchRequest(
            operationKey = record.text("operationKey"),
            accountId = record.text("accountId"),
            matchKey = record.text("matchKey"),
            amount = record.int("amount"),
        )
    }

    fun decodeRefundMatch(payload: IoValue): RefundMatchRequest {
        val record = payload.record()
        return RefundMatchRequest(
            operationKey = record.text("operationKey"),
            accountId = record.text("accountId"),
            matchKey = record.text("matchKey"),
        )
    }

    fun encodeAccountResult(result: CoreResult<AccountSnapshot>): IoValue = encodeResult(result) {
        accountRecord(it)
    }

    fun encodeConfigureResult(result: CoreResult<ConfigureCoreResult>): IoValue = encodeResult(result) {
        record(
            "configVersion" to number(it.configVersion),
            "configDigest" to IoValue.Text(it.configDigest),
            "rankCount" to number(it.rankCount.toLong()),
        )
    }

    fun encodePreparedResult(result: CoreResult<PreparedSettlement>): IoValue = encodeResult(result) {
        record(
            "matchKey" to IoValue.Text(it.matchKey),
            "factDigest" to IoValue.Text(it.factDigest),
            "memberCount" to number(it.memberCount.toLong()),
            "disposition" to IoValue.Text(it.disposition.name),
        )
    }

    fun encodeSettlementResult(result: CoreResult<SettlementOutcome>): IoValue = encodeResult(result) {
        record(
            "matchKey" to IoValue.Text(it.matchKey),
            "attemptNo" to number(it.attemptNo),
            "mutationKey" to (it.mutationKey?.let { value -> IoValue.Text(value) } ?: IoValue.Null),
            "requestFingerprint" to (it.requestFingerprint?.let { value -> IoValue.Text(value) } ?: IoValue.Null),
            "disposition" to IoValue.Text(it.disposition.name),
        )
    }

    fun encodeAttemptResult(result: CoreResult<SettlementAttemptSnapshot>): IoValue = encodeResult(result) {
        record(
            "matchKey" to IoValue.Text(it.matchKey),
            "attemptNo" to number(it.attemptNo),
            "mutationKey" to IoValue.Text(it.mutationKey),
            "requestFingerprint" to IoValue.Text(it.requestFingerprint),
            "requestByteCount" to number(it.requestByteCount.toLong()),
            "state" to IoValue.Text(it.state),
            "updatedAt" to number(it.updatedAt),
        )
    }

    fun encodeAccountMutationResult(result: CoreResult<AccountMutationOutcome>): IoValue = encodeResult(result) {
        record(
            "operationKey" to IoValue.Text(it.operationKey),
            "account" to accountRecord(it.account),
            "amount" to number(it.amount),
            "disposition" to IoValue.Text(it.disposition.name),
            "promotions" to IoValue.Array(it.promotions.map(IoValue::Text)),
        )
    }

    fun encodeSettlePendingResult(result: CoreResult<SettlePendingResult>): IoValue = encodeResult(result) {
        record(
            "operationKey" to IoValue.Text(it.operationKey),
            "account" to accountRecord(it.account),
            "creditedAmount" to number(it.creditedAmount),
            "promotions" to IoValue.Array(it.promotions.map(IoValue::Text)),
            "disposition" to IoValue.Text(it.disposition.name),
        )
    }

    fun encodeRejected(code: CoreErrorCode, detail: String? = null): IoValue =
        encodeResult(CoreResult.Rejected(code, detail)) { IoValue.Null }

    fun decodeResultStatus(value: IoValue): Pair<Boolean, String?> {
        val record = value.record()
        val ok = record.bool("ok")
        val code = if (ok) null else record.text("error")
        return ok to code
    }

    private fun <T> encodeResult(result: CoreResult<T>, success: (T) -> IoValue): IoValue =
        when (result) {
            is CoreResult.Success -> record(
                "ok" to IoValue.Bool(true),
                "productionTakeoverAllowed" to IoValue.Bool(SearchWithdrawCorePrototypePolicy.PRODUCTION_TAKEOVER_ALLOWED),
                "rewardDestination" to IoValue.Text(SearchWithdrawCorePrototypePolicy.REWARD_DESTINATION),
                "value" to success(result.value),
            )
            is CoreResult.Rejected -> record(
                "ok" to IoValue.Bool(false),
                "productionTakeoverAllowed" to IoValue.Bool(SearchWithdrawCorePrototypePolicy.PRODUCTION_TAKEOVER_ALLOWED),
                "rewardDestination" to IoValue.Text(SearchWithdrawCorePrototypePolicy.REWARD_DESTINATION),
                "error" to IoValue.Text(result.code.name),
                "detail" to (result.detail?.let(IoValue::Text) ?: IoValue.Null),
            )
        }

    private fun record(vararg values: Pair<String, IoValue>): IoValue.Record =
        IoValue.Record(linkedMapOf(*values))

    private fun accountRecord(account: AccountSnapshot): IoValue.Record = record(
        "accountId" to IoValue.Text(account.accountId),
        "identityKey" to IoValue.Text(account.identityKey),
        "alias" to IoValue.Text(account.alias),
        "displayName" to IoValue.Text(account.displayName),
        "rankIndex" to number(account.rankIndex.toLong()),
        "coins" to number(account.coins),
        "pending" to number(account.pending),
        "winsInRank" to number(account.winsInRank.toLong()),
        "matchSpend" to number(account.matchSpend.toLong()),
        "capacity" to number(account.capacity),
        "pendingCap" to number(account.pendingCap),
        "webAuthUntil" to number(account.webAuthUntil),
        "version" to number(account.version),
        "updatedAt" to number(account.updatedAt),
    )

    private fun number(value: Long): IoValue = IoValue.Text(value.toString())
}

internal class SearchWithdrawCoreServiceHandler(
    private val api: SearchWithdrawCoreApi,
    private val callbackTarget: CallbackTarget,
) : PluginServiceHandler {
    override fun handle(call: PluginServiceCall, context: PluginServiceCallContext) {
        if (call.service != SEARCH_WITHDRAW_CORE_SERVICE) {
            context.complete(CoreWire.encodeRejected(CoreErrorCode.INVALID_ARGUMENT, "unexpected service id"))
            return
        }
        if (!CoreMethodAuthorization.allows(context.callerId, call.method)) {
            context.complete(
                CoreWire.encodeRejected(
                    CoreErrorCode.NOT_AUTHORIZED,
                    "caller is not authorized for ${call.method}",
                ),
            )
            return
        }
        try {
            when (call.method) {
                CoreMethods.ENSURE_ACCOUNT -> {
                    val request = CoreWire.decodeAccountEnsure(call.payload)
                    api.ensureAccount(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeAccountResult(it)) },
                    )
                }
                CoreMethods.GET_ACCOUNT -> {
                    val request = CoreWire.decodeAccountQuery(call.payload)
                    api.getAccount(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeAccountResult(it)) },
                    )
                }
                CoreMethods.PREPARE_SETTLEMENT -> {
                    val request = CoreWire.decodePrepareSettlement(call.payload)
                    api.prepareSettlement(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodePreparedResult(it)) },
                    )
                }
                CoreMethods.SETTLE_SETTLEMENT -> {
                    val request = CoreWire.decodeSettleSettlement(call.payload)
                    api.settleSettlement(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeSettlementResult(it)) },
                    )
                }
                CoreMethods.INSPECT_ATTEMPT -> {
                    val request = CoreWire.decodeAttemptQuery(call.payload)
                    api.inspectAttempt(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeAttemptResult(it)) },
                    )
                }
                CoreMethods.RECOVER_ATTEMPT -> {
                    val request = CoreWire.decodeAttemptQuery(call.payload)
                    api.recoverAttempt(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeSettlementResult(it)) },
                    )
                }
                CoreMethods.CONFIGURE_CORE -> {
                    val request = CoreWire.decodeConfigureCore(call.payload)
                    api.configureCore(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeConfigureResult(it)) },
                    )
                }
                CoreMethods.REGISTER_ACCOUNT -> {
                    val request = CoreWire.decodeRegisterAccount(call.payload)
                    api.registerAccount(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeAccountResult(it)) },
                    )
                }
                CoreMethods.LOGIN -> {
                    val request = CoreWire.decodeLogin(call.payload)
                    api.login(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeAccountResult(it)) },
                    )
                }
                CoreMethods.SETTLE_PENDING -> {
                    val request = CoreWire.decodeSettlePending(call.payload)
                    api.settlePending(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeSettlePendingResult(it)) },
                    )
                }
                CoreMethods.CHARGE_MATCH -> {
                    val request = CoreWire.decodeChargeMatch(call.payload)
                    api.chargeMatch(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeAccountMutationResult(it)) },
                    )
                }
                CoreMethods.REFUND_MATCH -> {
                    val request = CoreWire.decodeRefundMatch(call.payload)
                    api.refundMatch(
                        request,
                        callbackTarget.sink { context.complete(CoreWire.encodeAccountMutationResult(it)) },
                    )
                }
                else -> context.complete(CoreWire.encodeRejected(CoreErrorCode.INVALID_ARGUMENT, "unknown method"))
            }
        } catch (error: Exception) {
            context.complete(
                CoreWire.encodeRejected(
                    CoreErrorCode.INVALID_ARGUMENT,
                    error.message?.take(256) ?: "invalid request",
                ),
            )
        }
    }
}

private fun IoValue.record(): IoValue.Record =
    this as? IoValue.Record ?: error("expected record")

private fun IoValue.Record.text(key: String): String =
    (values[key] as? IoValue.Text)?.value ?: error("missing text field: $key")

private fun IoValue.Record.bool(key: String): Boolean =
    (values[key] as? IoValue.Bool)?.value ?: error("missing bool field: $key")

private fun IoValue.Record.long(key: String): Long = when (val value = values[key]) {
    is IoValue.Text -> value.value.toLong()
    is IoValue.Number -> {
        require(value.value.isFinite() && value.value % 1.0 == 0.0)
        require(value.value >= Long.MIN_VALUE.toDouble() && value.value <= Long.MAX_VALUE.toDouble())
        value.value.toLong()
    }
    else -> error("missing integer field: $key")
}

private fun IoValue.Record.int(key: String): Int {
    val value = long(key)
    require(value in Int.MIN_VALUE..Int.MAX_VALUE)
    return value.toInt()
}

private fun IoValue.Record.bytes(key: String): ByteArray =
    (values[key] as? IoValue.Bytes)?.value ?: error("missing bytes field: $key")

private fun IoValue.Record.array(key: String): IoValue.Array =
    values[key] as? IoValue.Array ?: error("missing array field: $key")

private fun IoValue.Record.record(key: String): IoValue.Record =
    values[key] as? IoValue.Record ?: error("missing record field: $key")
