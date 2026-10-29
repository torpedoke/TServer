package tserver.plugins.extraction.shared

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class BoundPlayer(
    val sessionId: String,
    val playerId: String,
    val name: String,
    val slot: Int,
)

/**
 * 账号对外视图。
 *
 * [username] 是由玩家名派生的稳定小写别名（管理员与网页用它定位账号），
 * [displayName] 是最近一次进服时玩家实际使用的名字。
 */
data class AccountView(
    val username: String,
    val displayName: String,
    val rank: String,
    val rankIndex: Int,
    val capacity: Long,
    /** 可消费的资金。 */
    val coins: Long,
    /** 已结算但暂时无法放入资金容量的溢出；扩容或后续结算时自动吸收。 */
    val pending: Long,
    /** 当前军衔内累计的胜场。 */
    val winsInRank: Int,
    /** 晋升到下一军衔还需要多少胜场；已经是最高档时为 0。 */
    val winsNeeded: Int,
    /** 下一档军衔名；已是最高档时等于当前军衔。 */
    val nextRank: String,
    val matchSpend: Int,
    val hasPassword: Boolean,
    /** 网页登录过的有效截止时刻（epoch 秒，0 表示没有）；有效期内视同已登录。 */
    val webAuthUntil: Long,
    val boundPlayer: BoundPlayer?,
) {
    val canPromote: Boolean get() = winsNeeded > 0 && winsInRank >= winsNeeded

    fun webAuthenticated(nowEpochSecond: Long): Boolean = webAuthUntil > nowEpochSecond
}

sealed interface RegisterResult {
    data class Created(val account: AccountView) : RegisterResult
    data object AlreadyExists : RegisterResult
    data object Full : RegisterResult
    data class Invalid(val message: String) : RegisterResult
}

sealed interface LoginResult {
    data class Success(val account: AccountView) : LoginResult
    data object Invalid : LoginResult
}

sealed interface PromoteResult {
    data class Promoted(val account: AccountView, val previousRank: String) : PromoteResult
    data object NotEligible : PromoteResult
    data object UnknownRank : PromoteResult
    data object Missing : PromoteResult
}

sealed interface SettleResult {
    data class Settled(
        val account: AccountView,
        val amount: Long,
        val promotions: List<String>,
    ) : SettleResult
    data object Missing : SettleResult
}

sealed interface ChargeResult {
    data class Charged(val account: AccountView, val amount: Int) : ChargeResult
    data class Insufficient(val account: AccountView) : ChargeResult
    data class AlreadyCharged(val account: AccountView) : ChargeResult
    data class AlreadyRefunded(val account: AccountView) : ChargeResult
    data object Missing : ChargeResult
}

sealed interface RefundResult {
    data class Refunded(val account: AccountView, val amount: Int) : RefundResult
    data class NotRefundable(val account: AccountView?) : RefundResult
}

sealed interface AwardResult {
    data class Awarded(val account: AccountView, val amount: Long) : AwardResult
    data class AlreadySettled(val account: AccountView) : AwardResult
    data object Missing : AwardResult
}

/**
 * 终局快照里「胜场 + 奖励」的原子写入结果。
 *
 * 两个 *Recorded 字段表示**本次调用实际写入**了什么；重放时都为 false。
 * 这样调用方既能安全重放，也能区分「首次结算」与「已结算」。
 */
sealed interface MatchOutcomeResult {
    data class Applied(
        val account: AccountView,
        val won: Boolean,
        val winRecorded: Boolean,
        val awardRecorded: Boolean,
        val awardedAmount: Long,
    ) : MatchOutcomeResult

    /** 账号账本已满，且这是账本里没有的新 matchKey；本次胜场和奖励都没有写入。 */
    data class LedgerFull(val account: AccountView) : MatchOutcomeResult

    data object Missing : MatchOutcomeResult
}

/**
 * 账号账本达到配额后，对**新** matchKey 的扣款/发奖/记胜会抛这个异常。
 *
 * 已有键仍可正常重放（返回 Already*）或在缺项时补齐，不会因为账本满而拒绝。
 * 不自动淘汰旧键：宁可显式失败，也不能让旧对局恢复后重新发奖。
 */
class AccountLedgerFullException(
    val username: String,
    val capacity: Int,
) : IllegalStateException("账号 $username 的对局账本已满（$capacity 个不同对局键），拒绝新的 matchKey")

/** 账号账本配额用量；用于运维监控，不会因为查询而修改数据。 */
data class LedgerStatus(
    val used: Int,
    val capacity: Int,
) {
    val remaining: Int get() = (capacity - used).coerceAtLeast(0)
    val full: Boolean get() = used >= capacity
}

sealed interface BindResult {
    data class Bound(val account: AccountView, val previousAccount: String?) : BindResult
    data object InvalidCode : BindResult
    data object ExpiredCode : BindResult
}

/** `accounts.state` 每行的列数；两个类（AccountStore / StoredAccount）共用。 */
private const val ACCOUNT_FIELD_COUNT = 23
/** 单账号账本最多保留的不同对局键数；满后拒绝新键，绝不淘汰旧键。 */
private const val LEDGER_MAX_ENTRIES = 128
/** 胜场是 Int，且每档晋升都会清零；这个上限只防异常数据溢出。 */
private const val MAX_WINS_IN_RANK = 1_000_000
private const val CHARGE_CHARGED = "CHARGED"
private const val CHARGE_REFUNDED = "REFUNDED"
private const val CHARGE_INSUFFICIENT = "INSUFFICIENT"

/**
 * 两个插件进程内实例共享的小型账号文件。
 *
 * 账号主键是客户端指纹（packet 110 的 networkClientId）：服务器「按 uuid 记住玩家」，
 * 进服即建档、随时可玩，不需要先注册。指纹只用来定位账号，不是凭据；
 * 密码用于网页登录、换机恢复和身份验证；资金结算与晋级不依赖密码。
 *
 * 每次事务都在 `.lock` 上加 OS 文件锁，重新读取完整状态并以临时文件 + 原子替换提交。
 * 这样 Web 线程和房间事件线程即使来自不同类加载器，也不会互相覆盖金币。
 * TSW6 尾部绑定记录数、原始字节长度和 SHA-256；已有文件校验失败时拒绝读写。
 * 旧格式首次写回前保存原始字节备份；备份失败时不覆盖旧文件，不自动回滚陈旧备份。
 *
 * 幂等不再只依赖「上一局」的一个键：每个账号带一份有界持久账本，按 matchKey 记录
 * 最多 [LEDGER_MAX_ENTRIES] 个不同对局的扣款、奖励和胜场标记。扣款/退款、发奖、胜场
 * 以及终局「胜场+奖励」都在同一份状态文件的单次事务中提交，重放旧键不会重复记账。
 * 账本满后拒绝新键，不淘汰旧键（见 [AccountLedgerFullException]）。
 * 这是测试插件存储，不是未来正式数据库 SPI；账号规模、事务大小均有硬上限。
 */
class AccountStore(
    dataDirectory: Path,
    private val config: ExtractionConfig,
    private val clock: () -> Instant = Instant::now,
    private val random: SecureRandom = SecureRandom(),
    private val atomicMove: (Path, Path) -> Unit = { source, target ->
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
) {
    private val directory = ExtractionConfig.sharedDirectory(dataDirectory)
    private val stateFile = directory.resolve("accounts.state")
    private val lockFile = directory.resolve("accounts.lock")
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    init {
        Files.createDirectories(directory)
    }

    /**
     * 玩家进服时按客户端指纹取账号；没有就建一个「游民」匿名账号。
     *
     * 这是唯一会自动创建账号的入口。服务器按 uuid 记住玩家：一局可能最后几个人进服 10 秒内就开，
     * 所以进服不能拦着玩家去注册，先记账、后认证。
     */
    fun ensurePlayer(uuid: String, displayName: String): AccountView? {
        val identity = normalizeUuid(uuid) ?: return null
        val name = sanitizeDisplayName(displayName)
        return update { accounts ->
            val existing = accounts[identity]
            if (existing != null) {
                existing.displayName = name
                existing.view(config)
            } else {
                if (accounts.size >= config.maxAccounts) return@update null
                val account = StoredAccount(
                    uuid = identity,
                    username = uniqueSlug(accounts, name, identity),
                    displayName = name,
                    rankIndex = Ranks.GUEST_INDEX,
                    coins = minOf(config.startingCoins, config.capacityOf(Ranks.GUEST_INDEX)),
                    salt = ByteArray(0),
                    passwordHash = ByteArray(0),
                    matchSpend = defaultSpendFor(config),
                )
                accounts[identity] = account
                account.view(config)
            }
        }
    }

    /** 设置密码。这里只建档，不晋级也不入账——晋级要胜场，入账要登录。 */
    fun register(uuid: String, displayName: String, password: String): RegisterResult {
        val identity = normalizeUuid(uuid)
            ?: return RegisterResult.Invalid("服务器无法识别该客户端身份，暂时不能设置密码。")
        try {
            PasswordPolicy.validate(password)
        } catch (error: IllegalArgumentException) {
            return RegisterResult.Invalid(error.message ?: "密码无效")
        }
        val name = sanitizeDisplayName(displayName)
        return update { accounts ->
            val account = accounts[identity] ?: run {
                if (accounts.size >= config.maxAccounts) return@update RegisterResult.Full
                StoredAccount(
                    uuid = identity,
                    username = uniqueSlug(accounts, name, identity),
                    displayName = name,
                    rankIndex = Ranks.GUEST_INDEX,
                    coins = minOf(config.startingCoins, config.capacityOf(Ranks.GUEST_INDEX)),
                    salt = ByteArray(0),
                    passwordHash = ByteArray(0),
                    matchSpend = defaultSpendFor(config),
                ).also { accounts[identity] = it }
            }
            if (account.passwordHash.isNotEmpty()) return@update RegisterResult.AlreadyExists
            val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
            account.salt = salt
            account.passwordHash = passwordHash(password, salt, config.passwordIterations)
            account.displayName = name
            RegisterResult.Created(account.view(config))
        }
    }

    fun login(uuid: String, password: String): LoginResult {
        val identity = normalizeUuid(uuid) ?: return LoginResult.Invalid
        return verify(identity, password)
    }

    /** 网页只能拿到玩家自己记下的账号别名，没有客户端指纹，所以按别名登录。 */
    fun loginByUsername(username: String, password: String): LoginResult {
        val normalized = normalizeUsername(username) ?: return LoginResult.Invalid
        return verify(normalized, password)
    }

    fun hasPassword(uuid: String): Boolean {
        val identity = normalizeUuid(uuid) ?: return false
        return read { accounts -> accounts[identity]?.passwordHash?.isNotEmpty() == true }
    }

    /**
     * 网页登录成功也算一次凭证验证：在 `sessionMinutes` 内进游戏视同已登录，
     * 这样玩家可以先在网页登录、再直接进服，不必在游戏里再敲一次 `.login`。
     */
    fun markWebLogin(username: String): AccountView? {
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            accounts.values.firstOrNull { it.username == normalized && it.passwordHash.isNotEmpty() }?.let {
                it.webAuthUntil =
                    clock().epochSecond + config.sessionMinutes.toLong() * 60L
                it.view(config)
            }
        }
    }

    /** 游戏内 `.logout` 同时让网页登录失效，避免「登出后仍是已登录」。 */
    fun clearWebLogin(username: String): AccountView? {
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            accounts.values.firstOrNull { it.username == normalized }?.let {
                it.webAuthUntil = 0
                it.view(config)
            }
        }
    }

    /**
     * 把溢出池按当前容量搬进资金；胜场足够时连续晋级，再用新容量继续吸收。
     *
     * 是否调用由房间插件决定；当前测试规则会在进服、终局结算和恢复时自动调用，
     * 不需要玩家登录。
     */
    fun settle(username: String): SettleResult {
        val normalized = normalizeUsername(username) ?: return SettleResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update SettleResult.Missing
            var amount = 0L
            val promotions = mutableListOf<String>()
            while (true) {
                amount += absorbPending(account)
                val current = config.rankAt(account.rankIndex)
                if (current.wins <= 0 || account.winsInRank < current.wins) break
                account.rankIndex = (account.rankIndex + 1).coerceAtMost(config.ranks.lastIndex)
                account.winsInRank = 0
                promotions += current.name
            }
            SettleResult.Settled(account.view(config), amount, promotions)
        }
    }

    /**
     * 记录一场胜利；同一 matchKey 在账号账本保留期内只记一次。
     *
     * 旧版本只记住「上一局」的键，A、B、A 会重复记胜；现在每个账号保留最近
     * [LEDGER_MAX_ENTRIES] 个不同对局键，重放旧键同样会被拒绝。账本满时不淘汰
     * 旧键，而是对新键抛 [AccountLedgerFullException]。
     */
    fun recordWin(username: String, matchKey: String): AccountView? {
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized } ?: return@update null
            requireLedgerRoom(account, matchKey, normalized)
            val entry = account.ledger.find(matchKey)
            if (entry?.winRecorded == true) return@update account.view(config)
            account.ledger.recordWin(matchKey)
            account.lastWinMatch = matchKey
            account.winsInRank = (account.winsInRank + 1).coerceAtMost(MAX_WINS_IN_RANK)
            account.view(config)
        }
    }

    /**
     * 终局快照的原子入口：对**同一账号**在同一个文件事务里记录胜场和奖励。
     *
     * - 胜场、奖励分别按 [matchKey] 去重；二者要么一起提交，要么都不提交。
     * - 兼容旧调用顺序：如果此前已经单独调用过 [recordWin] 或 [award]，这里只补未记录的一半。
     * - 奖励先进入溢出池，由调用方随后执行 [settle] 自动按容量入账。
     *
     * [won] 为 false 时只写奖励，不会隐式记胜。重放同一 key 不会重复加胜场或奖励。
     * 账本满且 key 不在账本里时返回 [MatchOutcomeResult.LedgerFull]，不写入任何一部分。
     */
    fun recordWinAndAward(
        username: String,
        matchKey: String,
        won: Boolean,
        reward: Long,
    ): MatchOutcomeResult {
        require(reward in 0..ExtractionConfig.MAX_COINS) { "奖励金额越界" }
        val normalized = normalizeUsername(username) ?: return MatchOutcomeResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update MatchOutcomeResult.Missing
            if (account.ledger.needsNewRecord(matchKey) && account.ledger.isFull()) {
                return@update MatchOutcomeResult.LedgerFull(account.view(config))
            }
            val entry = account.ledger.find(matchKey)
            var winRecorded = false
            var awardRecorded = false

            if (entry?.awardRecorded != true) ensureRewardFits(account, reward)

            if (won && entry?.winRecorded != true) {
                account.ledger.recordWin(matchKey)
                account.lastWinMatch = matchKey
                account.winsInRank = (account.winsInRank + 1).coerceAtMost(MAX_WINS_IN_RANK)
                winRecorded = true
            }
            if (entry?.awardRecorded != true) {
                creditPending(account, reward)
                account.ledger.recordAward(matchKey)
                account.lastSettledMatch = matchKey
                awardRecorded = true
            }
            MatchOutcomeResult.Applied(
                account = account.view(config),
                won = won,
                winRecorded = winRecorded,
                awardRecorded = awardRecorded,
                awardedAmount = if (awardRecorded) reward else 0,
            )
        }
    }

    /** 控制台强制改军衔。 */
    fun promote(username: String, rankName: String): PromoteResult {
        val rank = config.rankNamed(rankName) ?: return PromoteResult.UnknownRank
        val index = config.indexOf(rank)
        val normalized = normalizeUsername(username) ?: return PromoteResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update PromoteResult.Missing
            val previous = config.rankAt(account.rankIndex).name
            account.rankIndex = index
            account.winsInRank = 0
            absorbPending(account)
            PromoteResult.Promoted(account.view(config), previous)
        }
    }

    fun accountByUuid(uuid: String): AccountView? {
        val identity = normalizeUuid(uuid) ?: return null
        return read { accounts -> accounts[identity]?.view(config) }
    }

    fun account(username: String): AccountView? {
        val normalized = normalizeUsername(username) ?: return null
        return read { accounts ->
            accounts.values.firstOrNull { it.username == normalized }?.view(config)
        }
    }

    fun accountForPlayer(sessionId: String, playerId: String): AccountView? =
        read { accounts ->
            accounts.values.firstOrNull {
                it.boundSessionId == sessionId && it.boundPlayerId == playerId
            }?.view(config)
        }

    fun boundAccounts(sessionId: String): List<AccountView> =
        read { accounts ->
            accounts.values.filter { it.boundSessionId == sessionId }
                .sortedBy { it.username }
                .map { it.view(config) }
        }

    internal fun accountCountForTest(): Int = read { it.size }

    /** 当前账号账本用量；不存在的账号返回 null。 */
    fun ledgerStatus(username: String): LedgerStatus? {
        val normalized = normalizeUsername(username) ?: return null
        return read { accounts ->
            accounts.values.firstOrNull { it.username == normalized }?.let {
                LedgerStatus(it.ledger.size(), LEDGER_MAX_ENTRIES)
            }
        }
    }

    /**
     * 导出一份可由主线旧插件读取的 TSW3 回滚快照。
     *
     * TSW3 只能表达旧版单键幂等字段，既没有网页登录有效期，也不能表达
     * [LEDGER_MAX_ENTRIES] 个历史键。导出因此保留账号资金、待结算、胜场、密码、绑定和
     * 最近一次旧键；回滚后旧版本不再具备完整历史重放保护。文件写入插件自己的 `exports`
     * 目录，不覆盖线上状态。
     */
    fun exportTsw3Snapshot(): Path {
        val destination = directory.resolve("exports")
            .resolve("accounts-TSW3-${clock().epochSecond}-${UUID.randomUUID()}.state")
        locked(false) { accounts ->
            Files.createDirectories(destination.parent)
            writeStateFile(
                accounts = accounts,
                destination = destination,
                header = OLD_PREVIOUS_HEADER,
                serialize = { account -> account.serialize(::encode).dropLast(2) },
            )
        }
        return destination
    }

    fun setSpend(username: String, coins: Int): AccountView? {
        require(coins in 0..config.maxSpend) { "投入金币必须在 0..${config.maxSpend}" }
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            accounts.values.firstOrNull { it.username == normalized }?.let {
                it.matchSpend = coins
                it.view(config)
            }
        }
    }

    /** 控制台补币：先进资金，超过容量进待结算。 */
    fun grant(username: String, coins: Long): AccountView? {
        require(coins in 0..ExtractionConfig.MAX_COINS) { "发放金币越界" }
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            accounts.values.firstOrNull { it.username == normalized }?.let {
                creditBalance(it, coins)
                it.view(config)
            }
        }
    }

    fun issueBindingCode(username: String): String? {
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized } ?: return@update null
            val code = newBindingCode()
            account.bindingCodeHash = codeHash(code)
            account.bindingExpiresEpochSecond =
                clock().plus(Duration.ofMinutes(config.bindingCodeMinutes.toLong())).epochSecond
            code
        }
    }

    fun bind(code: String, player: BoundPlayer): BindResult {
        val normalizedCode = code.trim().uppercase(Locale.ROOT)
        if (!normalizedCode.matches(BIND_CODE_PATTERN)) return BindResult.InvalidCode
        val hash = codeHash(normalizedCode)
        return update { accounts ->
            val account = accounts.values.firstOrNull {
                it.bindingCodeHash != null && MessageDigest.isEqual(it.bindingCodeHash, hash)
            } ?: return@update BindResult.InvalidCode
            val expires = account.bindingExpiresEpochSecond ?: 0
            account.bindingCodeHash = null
            account.bindingExpiresEpochSecond = null
            if (expires < clock().epochSecond) return@update BindResult.ExpiredCode

            var previous: String? = null
            accounts.values.filter {
                it !== account && it.boundSessionId == player.sessionId && it.boundPlayerId == player.playerId
            }.forEach {
                previous = it.username
                it.clearBinding()
            }
            if (account.boundPlayerId != null && account.boundPlayerId != player.playerId) {
                previous = previous ?: account.username
            }
            account.boundSessionId = player.sessionId
            account.boundPlayerId = player.playerId
            account.boundPlayerName = player.name
            account.boundSlot = player.slot
            BindResult.Bound(account.view(config), previous)
        }
    }

    fun unlink(username: String): AccountView? {
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            accounts.values.firstOrNull { it.username == normalized }?.let {
                it.clearBinding()
                it.view(config)
            }
        }
    }

    /**
     * 同一 matchKey 在账号账本保留期内只扣一次；不足、已扣和已退款各有明确结果。只扣资金，不动待结算。
     *
     * 账本已满且 matchKey 不在账本里时抛 [AccountLedgerFullException]；已有键仍可重放或补齐扣款。
     */
    fun charge(username: String, matchKey: String, amount: Int): ChargeResult {
        require(amount in 0..config.maxSpend) { "扣款金额越界" }
        val normalized = normalizeUsername(username) ?: return ChargeResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update ChargeResult.Missing
            requireLedgerRoom(account, matchKey, normalized)
            val existing = account.ledger.find(matchKey)?.charge
            if (existing != null) {
                return@update when (existing.state) {
                    CHARGE_CHARGED -> ChargeResult.AlreadyCharged(account.view(config))
                    CHARGE_REFUNDED -> ChargeResult.AlreadyRefunded(account.view(config))
                    else -> ChargeResult.Insufficient(account.view(config))
                }
            }
            account.lastChargeMatch = matchKey
            account.lastChargeAmount = amount
            val state = if (account.coins < amount) {
                CHARGE_INSUFFICIENT
            } else {
                account.coins -= amount
                CHARGE_CHARGED
            }
            account.ledger.recordCharge(matchKey, amount, state)
            account.lastChargeState = state
            when (state) {
                CHARGE_CHARGED -> ChargeResult.Charged(account.view(config), amount)
                else -> ChargeResult.Insufficient(account.view(config))
            }
        }
    }

    fun refund(username: String, matchKey: String): RefundResult {
        val normalized = normalizeUsername(username) ?: return RefundResult.NotRefundable(null)
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update RefundResult.NotRefundable(null)
            val charge = account.ledger.find(matchKey)?.charge
            if (charge?.state != CHARGE_CHARGED) {
                return@update RefundResult.NotRefundable(account.view(config))
            }
            val amount = charge.amount
            account.coins += amount
            account.ledger.recordCharge(matchKey, amount, CHARGE_REFUNDED)
            account.lastChargeMatch = matchKey
            account.lastChargeAmount = amount
            account.lastChargeState = CHARGE_REFUNDED
            RefundResult.Refunded(account.view(config), amount)
        }
    }

    /**
     * 结算奖励一律先进入溢出池，由房间流程随后按容量自动入账；
     * 同一 matchKey 在账号账本保留期内只记一次。
     *
     * 账本已满且 matchKey 不在账本里时抛 [AccountLedgerFullException]；已有键仍可重放或补发。
     */
    fun award(username: String, matchKey: String, amount: Long): AwardResult {
        require(amount in 0..ExtractionConfig.MAX_COINS) { "奖励金额越界" }
        val normalized = normalizeUsername(username) ?: return AwardResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update AwardResult.Missing
            requireLedgerRoom(account, matchKey, normalized)
            if (account.ledger.find(matchKey)?.awardRecorded == true) {
                return@update AwardResult.AlreadySettled(account.view(config))
            }
            ensureRewardFits(account, amount)
            creditPending(account, amount)
            account.ledger.recordAward(matchKey)
            account.lastSettledMatch = matchKey
            AwardResult.Awarded(account.view(config), amount)
        }
    }

    /** 资金入账：超出军衔容量的部分转入待结算。 */
    private fun creditBalance(account: StoredAccount, amount: Long) {
        val capacity = config.capacityOf(account.rankIndex)
        val total = account.coins + amount
        if (total <= capacity) {
            account.coins = total
            return
        }
        account.coins = capacity
        creditPending(account, total - capacity)
    }

    private fun creditPending(account: StoredAccount, amount: Long) {
        if (amount <= 0) return
        account.pending += amount
        if (config.pendingCap > 0) account.pending = account.pending.coerceAtMost(config.pendingCap)
    }

    private fun ensureRewardFits(account: StoredAccount, amount: Long) {
        check(account.pending >= 0 && amount <= Long.MAX_VALUE - account.pending) { "待结算金额溢出" }
        check(config.pendingCap == 0L || account.pending + amount <= config.pendingCap) {
            "待结算达到配置上限，拒绝部分发奖"
        }
    }

    private fun requireLedgerRoom(account: StoredAccount, matchKey: String, username: String) {
        if (account.ledger.needsNewRecord(matchKey) && account.ledger.isFull()) {
            throw AccountLedgerFullException(username, LEDGER_MAX_ENTRIES)
        }
    }

    /** 把待结算搬进资金，返回实际入账数量。 */
    private fun absorbPending(account: StoredAccount): Long {
        if (account.pending <= 0) return 0
        val capacity = config.capacityOf(account.rankIndex)
        if (account.coins >= capacity) return 0
        val moved = minOf(account.pending, capacity - account.coins)
        account.coins += moved
        account.pending -= moved
        return moved
    }

    private fun verify(key: String, password: String): LoginResult {
        val digest = read { accounts ->
            accounts[key]?.takeIf { it.passwordHash.isNotEmpty() }
                ?.let { it.salt.copyOf() to it.passwordHash.copyOf() }
                ?: accounts.values.firstOrNull { it.username == key && it.passwordHash.isNotEmpty() }
                    ?.let { it.salt.copyOf() to it.passwordHash.copyOf() }
        } ?: return LoginResult.Invalid
        val candidate = passwordHash(password, digest.first, config.passwordIterations)
        if (!MessageDigest.isEqual(candidate, digest.second)) return LoginResult.Invalid
        val view = read { accounts ->
            (accounts[key] ?: accounts.values.firstOrNull { it.username == key })
                ?.takeIf { it.passwordHash.isNotEmpty() }?.view(config)
        } ?: return LoginResult.Invalid
        return LoginResult.Success(view)
    }

    private fun <T> read(block: (Map<String, StoredAccount>) -> T): T = locked(false, block)

    private fun <T> update(block: (MutableMap<String, StoredAccount>) -> T): T = locked(true, block)

    private fun <T> locked(write: Boolean, block: (MutableMap<String, StoredAccount>) -> T): T {
        Files.createDirectories(directory)
        FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = acquire(channel)
            try {
                val loaded = readState()
                val result = block(loaded.accounts)
                if (write) {
                    loaded.legacyBytes?.let(::backupLegacyState)
                    writeState(loaded.accounts)
                }
                return result
            } finally {
                lock.release()
            }
        }
    }

    private fun acquire(channel: FileChannel): java.nio.channels.FileLock {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (true) {
            try {
                return channel.lock()
            } catch (_: OverlappingFileLockException) {
                if (System.nanoTime() >= deadline) error("账号文件锁等待超时")
                try {
                    Thread.sleep(2)
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IllegalStateException("等待账号文件锁时被中断", error)
                }
            }
        }
    }

    private data class LoadedState(
        val accounts: MutableMap<String, StoredAccount>,
        val legacyBytes: ByteArray? = null,
    )

    private fun readBounded(path: Path): ByteArray = Files.newInputStream(path).use { input ->
        input.readNBytes(MAX_STATE_BYTES + 1).also {
            require(it.size <= MAX_STATE_BYTES) { "账号文件超过大小上限" }
        }
    }

    private fun decodeUtf8(bytes: ByteArray): String = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()

    private fun readState(): LoadedState {
        if (Files.notExists(stateFile)) return LoadedState(LinkedHashMap())
        val bytes = readBounded(stateFile)
        require(bytes.isNotEmpty()) { "账号文件为空，拒绝按新存档覆盖" }
        val text = decodeUtf8(bytes)
        var header = text.substringBefore('\n').removeSuffix("\r")
        val rows: List<String>
        if (header == STATE_HEADER) {
            require(text.endsWith('\n') && '\r' !in text) { "账号文件换行或结束标记无效" }
            // 除字节数外也限制对象数量；损坏文件不能靠数百万分隔符耗尽 worker 内存。
            val lines = text.dropLast(1).split('\n', limit = MAX_STATE_ACCOUNTS + 3)
            require(lines.size in 2..MAX_STATE_ACCOUNTS + 2) { "账号文件缺少完整性尾部或记录过多" }
            val trailer = lines.last().split('\t', limit = 5)
            require(trailer.size == 4 && trailer[0] == "END") { "账号文件缺少完整性尾部" }
            rows = lines.subList(1, lines.lastIndex)
            val payload = (lines.dropLast(1).joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
            require(trailer[1] == rows.size.toString() && trailer[2] == payload.size.toString()) {
                "账号文件数量或字节长度不符"
            }
            val metadata = trailer.take(3).joinToString("\t")
            require(trailer[3] == stateDigest(payload, metadata)) { "账号文件摘要不符" }
        } else {
            // 旧文件没有摘要，不能证明是否丢失整行；禁止把只有头部的文件当作合法空库。
            val normalized = text.replace("\r\n", "\n")
            require('\r' !in normalized) { "旧账号文件换行无效" }
            // 保留旧读入器忽略空白行的兼容行为，但不得由此绕过 TSW6 的原始字节校验。
            val lines = normalized.lineSequence().filter(String::isNotBlank)
                .take(MAX_STATE_ACCOUNTS + 2).toList()
            require(lines.size in 2..MAX_STATE_ACCOUNTS + 1) { "旧账号文件缺少账号记录或记录过多" }
            header = lines.first()
            require(header != STATE_HEADER) { "TSW6 头部位置或换行无效" }
            rows = lines.drop(1)
        }
        require(rows.size <= MAX_STATE_ACCOUNTS && rows.none(String::isBlank)) { "账号文件记录数或空行无效" }
        val fieldCount = when (header) {
            STATE_HEADER, LEDGER_HEADER -> ACCOUNT_FIELD_COUNT
            PREVIOUS_HEADER -> PREVIOUS_FIELD_COUNT
            OLD_PREVIOUS_HEADER -> OLD_PREVIOUS_FIELD_COUNT
            OLD_HEADER -> OLD_FIELD_COUNT
            LEGACY_HEADER -> LEGACY_FIELD_COUNT
            else -> error("账号文件版本不受支持：$header")
        }
        val accounts = LinkedHashMap<String, StoredAccount>()
        val usernames = HashSet<String>()
        rows.forEach { line ->
            val fields = line.split('\t', limit = fieldCount + 1)
            require(fields.size == fieldCount) { "账号文件列数无效" }
            val account = when (header) {
                OLD_HEADER -> StoredAccount.restoreOld(fields, ::decode)
                LEGACY_HEADER -> StoredAccount.restoreLegacy(fields, ::decode)
                else -> StoredAccount.restore(fields, ::decode)
            }
            require(normalizeUuid(account.uuid) == account.uuid) { "账号文件含无效客户端身份" }
            require(account.username.matches(USERNAME_PATTERN)) { "账号文件含无效用户名" }
            require(account.rankIndex in config.ranks.indices) { "账号文件含无效军衔" }
            require(account.coins in 0..ExtractionConfig.MAX_COINS && account.pending >= 0) { "账号文件含无效资金" }
            require(account.winsInRank in 0..MAX_WINS_IN_RANK) { "账号文件含无效胜场" }
            require(account.matchSpend in 0..ExtractionConfig.HARD_MAX_SPEND &&
                account.lastChargeAmount in 0..ExtractionConfig.HARD_MAX_SPEND) { "账号文件含无效投入" }
            require(usernames.add(account.username)) { "账号文件含重复用户名" }
            require(accounts.put(account.uuid, account) == null) { "账号文件含重复客户端身份" }
            account.importLegacyLedger()
        }
        return LoadedState(accounts, bytes.takeUnless { header == STATE_HEADER })
    }

    private fun stateDigest(payload: ByteArray, metadata: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(payload)
        return digest.digest(metadata.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    /** 升级前在同一文件锁内保存原始字节，失败时不得替换旧存档。备份不自动回滚。 */
    private fun backupLegacyState(bytes: ByteArray) {
        val backups = directory.resolve("backups")
        Files.createDirectories(backups)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val backup = backups.resolve("accounts-pre-tsw6-$digest.state")
        if (Files.exists(backup)) {
            require(readBounded(backup).contentEquals(bytes)) { "账号升级备份内容不符" }
        } else {
            writeAtomically(backup, bytes)
        }
    }

    private fun writeState(accounts: Map<String, StoredAccount>) {
        writeStateFile(
            accounts = accounts,
            destination = stateFile,
            header = STATE_HEADER,
            serialize = { account -> account.serialize(::encode) },
        )
    }

    private fun writeStateFile(
        accounts: Map<String, StoredAccount>,
        destination: Path,
        header: String,
        serialize: (StoredAccount) -> List<String>,
    ) {
        val payload = buildString {
            append(header).append('\n')
            accounts.values.sortedBy { it.username }.forEach { account ->
                append(serialize(account).joinToString("\t")).append('\n')
                if (length > MAX_STATE_BYTES) error("账号文件超过大小上限")
            }
        }.toByteArray(StandardCharsets.UTF_8)
        val bytes = if (header == STATE_HEADER) {
            val metadata = "END\t${accounts.size}\t${payload.size}"
            payload + "$metadata\t${stateDigest(payload, metadata)}\n".toByteArray(StandardCharsets.UTF_8)
        } else payload
        require(bytes.size <= MAX_STATE_BYTES) { "账号文件超过大小上限" }
        writeAtomically(destination, bytes)
    }

    private fun writeAtomically(destination: Path, bytes: ByteArray) {
        val temporary = destination.parent.resolve(".${destination.fileName}.tmp-${UUID.randomUUID()}")
        try {
            FileChannel.open(
                temporary,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            atomicMove(temporary, destination)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun passwordHash(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, HASH_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private fun codeHash(code: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(code.toByteArray(StandardCharsets.UTF_8))

    private fun newBindingCode(): String = buildString(BIND_CODE_LENGTH) {
        repeat(BIND_CODE_LENGTH) { append(BIND_CODE_ALPHABET[random.nextInt(BIND_CODE_ALPHABET.length)]) }
    }

    private fun encode(value: String?): String =
        value?.let { encoder.encodeToString(it.toByteArray(StandardCharsets.UTF_8)) } ?: ""

    private fun decode(value: String): String = decodeUtf8(decoder.decode(value))

    private fun uniqueSlug(accounts: Map<String, StoredAccount>, displayName: String, uuid: String): String {
        val taken = accounts.values.map(StoredAccount::username).toHashSet()
        val base = slugify(displayName, uuid)
        if (base !in taken) return base
        var suffix = 2
        while (true) {
            val text = "_$suffix"
            val candidate = base.take(USERNAME_MAX_LENGTH - text.length) + text
            if (candidate !in taken) return candidate
            suffix += 1
            check(suffix < 10_000) { "无法生成唯一用户名" }
        }
    }

    private fun slugify(displayName: String, uuid: String): String {
        val cleaned = buildString {
            displayName.lowercase(Locale.ROOT).forEach { character ->
                append(if (character in 'a'..'z' || character in '0'..'9') character else '_')
            }
        }.replace(Regex("_+"), "_").trim('_').take(USERNAME_MAX_LENGTH)
        if (cleaned.length >= USERNAME_MIN_LENGTH) return cleaned
        val digest = MessageDigest.getInstance("SHA-256").digest(uuid.toByteArray(StandardCharsets.UTF_8))
        val tail = digest.take(4).joinToString("") { "%02x".format(it) }
        return ("u$tail$cleaned").take(USERNAME_MAX_LENGTH)
    }

    private fun sanitizeDisplayName(raw: String): String {
        val cleaned = buildString {
            raw.forEach { append(if (Character.isISOControl(it)) ' ' else it) }
        }.replace(Regex("\\s+"), " ").trim()
        return cleaned.take(DISPLAY_NAME_MAX_LENGTH).ifEmpty { "未知玩家" }
    }

    private companion object {
        const val STATE_HEADER = "TSW6"
        const val LEDGER_HEADER = "TSW5"
        /** TSW4：22 列，没有持久账本；读入时把单键字段迁移进账本。 */
        const val PREVIOUS_HEADER = "TSW4"
        const val PREVIOUS_FIELD_COUNT = 22
        /** TSW3：21 列，只差末尾的网页登录有效期。 */
        const val OLD_PREVIOUS_HEADER = "TSW3"
        const val OLD_PREVIOUS_FIELD_COUNT = 21
        const val OLD_HEADER = "TSW2"
        const val LEGACY_HEADER = "TSW1"
        const val OLD_FIELD_COUNT = 19
        const val LEGACY_FIELD_COUNT = 15
        const val MAX_STATE_BYTES = 16 * 1024 * 1024
        const val MAX_STATE_ACCOUNTS = 50_000
        const val SALT_BYTES = 16
        const val HASH_BITS = 256
        const val BIND_CODE_LENGTH = 10
        const val BIND_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        const val USERNAME_MIN_LENGTH = 3
        const val USERNAME_MAX_LENGTH = 24
        const val DISPLAY_NAME_MAX_LENGTH = 32
        val BIND_CODE_PATTERN = Regex("[A-Z2-9]{10}")
        val USERNAME_PATTERN = Regex("[a-z0-9_]{$USERNAME_MIN_LENGTH,$USERNAME_MAX_LENGTH}")

        fun normalizeUsername(value: String?): String? {
            val normalized = value?.trim()?.lowercase(Locale.ROOT) ?: return null
            return normalized.takeIf { it.matches(USERNAME_PATTERN) }
        }

        fun normalizeUuid(value: String?): String? {
            val trimmed = value?.trim() ?: return null
            if (trimmed.length !in 1..128) return null
            if (trimmed.any { Character.isISOControl(it) }) return null
            return trimmed
        }

    }
}

/** 注册和 Web 登录共用；两端不能各自缩窄可用密码范围。 */
internal object PasswordPolicy {
    fun validate(password: String) {
        require(password.length in 6..256) { "密码长度必须为 6..256" }
        require(password.none { Character.isISOControl(it) }) { "密码不能包含控制字符" }
        // 游戏内命令按空白切分参数，带空格的密码无法在 `.register` 输入。
        require(password.none { it.isWhitespace() }) { "密码不能包含空格" }
    }
}

private data class ChargeLedgerRecord(
    val amount: Int,
    val state: String,
)

private class LedgerRecord(
    val keyHash: String,
    var charge: ChargeLedgerRecord? = null,
    var awardRecorded: Boolean = false,
    var winRecorded: Boolean = false,
)

/**
 * 单账号的最近对局操作表。
 *
 * 每个 matchKey 只占一行，行内分别记录扣款状态、奖励标记和胜场标记。
 * 条目数达到 [LEDGER_MAX_ENTRIES] 后拒绝新键；文件里只保存
 * key 的 SHA-256 前 12 字节，因此同一行可以同时覆盖一个对局的开局与终局事件，
 * 同时把状态文件增长控制在常数级。
 */
private class MatchLedger(
    private val records: MutableList<LedgerRecord> = mutableListOf(),
) {
    fun isEmpty(): Boolean = records.isEmpty()

    fun size(): Int = records.size

    fun isFull(): Boolean = records.size >= LEDGER_MAX_ENTRIES

    fun needsNewRecord(matchKey: String): Boolean = find(matchKey) == null

    fun find(matchKey: String): LedgerRecord? =
        records.firstOrNull { it.keyHash == ledgerKeyHash(matchKey) }

    fun recordCharge(matchKey: String, amount: Int, state: String) {
        require(state == CHARGE_CHARGED || state == CHARGE_REFUNDED || state == CHARGE_INSUFFICIENT) {
            "扣款状态无效"
        }
        require(amount in 0..ExtractionConfig.HARD_MAX_SPEND) { "账号账本扣款金额无效" }
        getOrCreate(matchKey).charge = ChargeLedgerRecord(amount, state)
    }

    fun recordAward(matchKey: String) {
        getOrCreate(matchKey).awardRecorded = true
    }

    fun recordWin(matchKey: String) {
        getOrCreate(matchKey).winRecorded = true
    }

    private fun getOrCreate(matchKey: String): LedgerRecord {
        val hash = ledgerKeyHash(matchKey)
        records.firstOrNull { it.keyHash == hash }?.let { return it }
        check(records.size < LEDGER_MAX_ENTRIES) { "账号账本已满" }
        return LedgerRecord(hash).also(records::add)
    }

    /** 格式：`<16位key哈希><扣款状态码><2位36进制金额><奖励位><胜场位>`，行间用逗号。 */
    fun serialize(): String = records.joinToString(",") { record ->
        val charge = record.charge
        buildString(LEDGER_RECORD_LENGTH) {
            append(record.keyHash)
            append(chargeCode(charge?.state))
            append((charge?.amount ?: 0).toString(36).padStart(2, '0'))
            append(if (record.awardRecorded) '1' else '0')
            append(if (record.winRecorded) '1' else '0')
        }
    }

    companion object {
        fun parse(serialized: String): MatchLedger {
            val ledger = MatchLedger()
            if (serialized.isEmpty()) return ledger
            require(serialized.length <= LEDGER_MAX_ENTRIES * (LEDGER_RECORD_LENGTH + 1) - 1) {
                "账号账本长度超过上限"
            }
            val rows = serialized.split(',', limit = LEDGER_MAX_ENTRIES + 1)
            require(rows.size <= LEDGER_MAX_ENTRIES) { "账号账本条目过多" }
            rows.forEach { row ->
                require(row.length == LEDGER_RECORD_LENGTH) { "账号账本行长度无效" }
                val keyHash = row.substring(0, KEY_HASH_LENGTH)
                require(keyHash.all(::isBase64Url)) { "账号账本键摘要无效" }
                val state = when (row[KEY_HASH_LENGTH]) {
                    'C' -> CHARGE_CHARGED
                    'R' -> CHARGE_REFUNDED
                    'I' -> CHARGE_INSUFFICIENT
                    '-' -> null
                    else -> error("账号账本扣款状态无效")
                }
                val amount = row.substring(KEY_HASH_LENGTH + 1, KEY_HASH_LENGTH + 3).toInt(36)
                require(amount in 0..ExtractionConfig.HARD_MAX_SPEND) { "账号账本扣款金额无效" }
                val award = when (row[KEY_HASH_LENGTH + 3]) {
                    '1' -> true
                    '0' -> false
                    else -> error("账号账本奖励标记无效")
                }
                val win = when (row[KEY_HASH_LENGTH + 4]) {
                    '1' -> true
                    '0' -> false
                    else -> error("账号账本胜场标记无效")
                }
                require(state != null || award || win) { "账号账本含空记录" }
                require(ledger.records.none { it.keyHash == keyHash }) { "账号账本含重复键" }
                ledger.records += LedgerRecord(
                    keyHash = keyHash,
                    charge = state?.let { ChargeLedgerRecord(amount, it) },
                    awardRecorded = award,
                    winRecorded = win,
                )
            }
            require(ledger.records.size <= LEDGER_MAX_ENTRIES) { "账号账本条目过多" }
            return ledger
        }

        private fun chargeCode(state: String?): Char = when (state) {
            null -> '-'
            CHARGE_CHARGED -> 'C'
            CHARGE_REFUNDED -> 'R'
            CHARGE_INSUFFICIENT -> 'I'
            else -> error("扣款状态无效")
        }

        private const val KEY_HASH_LENGTH = 16
        private const val LEDGER_RECORD_LENGTH = KEY_HASH_LENGTH + 1 + 2 + 1 + 1

        private fun isBase64Url(character: Char): Boolean =
            character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9' ||
                character == '-' || character == '_'
    }
}

/** 12 字节 SHA-256 前缀，base64url 后固定 16 字符；账本只存这个摘要。 */
private fun ledgerKeyHash(matchKey: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(matchKey.toByteArray(StandardCharsets.UTF_8))
    return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.copyOf(12))
}

private class StoredAccount(
    val uuid: String,
    val username: String,
    var displayName: String,
    var rankIndex: Int,
    var coins: Long,
    var pending: Long = 0,
    var winsInRank: Int = 0,
    var matchSpend: Int = 0,
    var salt: ByteArray,
    var passwordHash: ByteArray,
    var bindingCodeHash: ByteArray? = null,
    var bindingExpiresEpochSecond: Long? = null,
    var boundSessionId: String? = null,
    var boundPlayerId: String? = null,
    var boundPlayerName: String? = null,
    var boundSlot: Int? = null,
    var lastChargeMatch: String? = null,
    var lastChargeAmount: Int = 0,
    var lastChargeState: String? = null,
    var lastSettledMatch: String? = null,
    var lastWinMatch: String? = null,
    /** 网页登录有效期（epoch 秒）。 */
    var webAuthUntil: Long = 0,
    /**
     * 有界对局操作账本。持有最多 [LEDGER_MAX_ENTRIES] 个不同 matchKey 的
     * 扣款/奖励/胜场标记；满后拒绝新键，不淘汰旧记录。
     */
    val ledger: MatchLedger = MatchLedger(),
) {
    /** 从 TSW4 及更早版本的单键字段迁移出账本记录。 */
    fun importLegacyLedger() {
        if (!ledger.isEmpty()) return
        lastChargeMatch?.let {
            ledger.recordCharge(it, lastChargeAmount, lastChargeState ?: CHARGE_INSUFFICIENT)
        }
        lastSettledMatch?.let(ledger::recordAward)
        lastWinMatch?.let(ledger::recordWin)
    }

    fun clearBinding() {
        boundSessionId = null
        boundPlayerId = null
        boundPlayerName = null
        boundSlot = null
    }

    fun view(config: ExtractionConfig): AccountView {
        val rank = config.rankAt(rankIndex)
        val next = config.rankAt(rankIndex + 1)
        return AccountView(
            username = username,
            displayName = displayName,
            rank = rank.name,
            rankIndex = rankIndex,
            capacity = rank.capacity,
            coins = coins,
            pending = pending,
            winsInRank = winsInRank,
            winsNeeded = rank.wins,
            nextRank = next.name,
            matchSpend = matchSpend,
            hasPassword = passwordHash.isNotEmpty(),
            webAuthUntil = webAuthUntil,
            boundPlayer = if (
                boundSessionId != null && boundPlayerId != null && boundPlayerName != null && boundSlot != null
            ) {
                BoundPlayer(boundSessionId!!, boundPlayerId!!, boundPlayerName!!, boundSlot!!)
            } else {
                null
            },
        )
    }

    fun serialize(encode: (String?) -> String): List<String> = listOf(
        encode(uuid),
        encode(username),
        encode(displayName),
        rankIndex.toString(),
        coins.toString(),
        pending.toString(),
        winsInRank.toString(),
        matchSpend.toString(),
        Base64.getUrlEncoder().withoutPadding().encodeToString(salt),
        Base64.getUrlEncoder().withoutPadding().encodeToString(passwordHash),
        bindingCodeHash?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }.orEmpty(),
        bindingExpiresEpochSecond?.toString().orEmpty(),
        encode(boundSessionId),
        encode(boundPlayerId),
        encode(boundPlayerName),
        (boundSlot ?: -1).toString(),
        encode(lastChargeMatch),
        lastChargeAmount.toString(),
        encode(lastChargeState),
        encode(lastSettledMatch),
        encode(lastWinMatch),
        webAuthUntil.toString(),
        ledger.serialize(),
    )

    companion object {
        private fun bytes(fields: List<String>, position: Int): ByteArray? =
            fields[position].takeIf(String::isNotEmpty)?.let { Base64.getUrlDecoder().decode(it) }

        private fun optional(fields: List<String>, position: Int, decode: (String) -> String): String? =
            fields[position].takeIf(String::isNotEmpty)?.let(decode)

        /**
         * 只追加列，所以旧版本行（少几列）直接右补空串即可，后续列取默认值。
         * 这样 TSW3 的行不需要单独的迁移分支。
         */
        fun restore(rows: List<String>, decode: (String) -> String): StoredAccount {
            val fields = if (rows.size >= ACCOUNT_FIELD_COUNT) rows else rows + List(ACCOUNT_FIELD_COUNT - rows.size) { "" }
            return decodeRestored(fields, decode)
        }

        private fun decodeRestored(fields: List<String>, decode: (String) -> String): StoredAccount = StoredAccount(
            uuid = decode(fields[0]),
            username = decode(fields[1]),
            displayName = decode(fields[2]),
            rankIndex = fields[3].toInt(),
            coins = fields[4].toLong(),
            pending = fields[5].toLong(),
            winsInRank = fields[6].toInt(),
            matchSpend = fields[7].toInt(),
            salt = bytes(fields, 8) ?: ByteArray(0),
            passwordHash = bytes(fields, 9) ?: ByteArray(0),
            bindingCodeHash = bytes(fields, 10),
            bindingExpiresEpochSecond = fields[11].takeIf(String::isNotEmpty)?.toLong(),
            boundSessionId = optional(fields, 12, decode),
            boundPlayerId = optional(fields, 13, decode),
            boundPlayerName = optional(fields, 14, decode),
            boundSlot = fields[15].toInt().takeIf { it >= 0 },
            lastChargeMatch = optional(fields, 16, decode),
            lastChargeAmount = fields[17].toInt(),
            lastChargeState = optional(fields, 18, decode),
            lastSettledMatch = optional(fields, 19, decode),
            lastWinMatch = optional(fields, 20, decode),
            webAuthUntil = fields[21].takeIf(String::isNotEmpty)?.toLong() ?: 0,
            ledger = MatchLedger.parse(fields[22]),
        )

        /** TSW2：待结算列当时叫 overflow（不可消费），升级后直接当作待结算。 */
        fun restoreOld(fields: List<String>, decode: (String) -> String): StoredAccount = StoredAccount(
            uuid = decode(fields[0]),
            username = decode(fields[1]),
            displayName = decode(fields[2]),
            rankIndex = fields[3].toInt(),
            coins = fields[4].toLong(),
            pending = fields[5].toLong(),
            winsInRank = 0,
            matchSpend = fields[6].toInt(),
            salt = bytes(fields, 7) ?: ByteArray(0),
            passwordHash = bytes(fields, 8) ?: ByteArray(0),
            bindingCodeHash = bytes(fields, 9),
            bindingExpiresEpochSecond = fields[10].takeIf(String::isNotEmpty)?.toLong(),
            boundSessionId = optional(fields, 11, decode),
            boundPlayerId = optional(fields, 12, decode),
            boundPlayerName = optional(fields, 13, decode),
            boundSlot = fields[14].toInt().takeIf { it >= 0 },
            lastChargeMatch = optional(fields, 15, decode),
            lastChargeAmount = fields[16].toInt(),
            lastChargeState = optional(fields, 17, decode),
            lastSettledMatch = optional(fields, 18, decode),
        )

        /** TSW1 没有客户端身份，用 `legacy:用户名` 当占位主键。 */
        fun restoreLegacy(fields: List<String>, decode: (String) -> String): StoredAccount {
            val username = decode(fields[0])
            return StoredAccount(
                uuid = "legacy:$username",
                username = username,
                displayName = username,
                rankIndex = Ranks.MEMBER_INDEX,
                coins = fields[1].toLong(),
                matchSpend = fields[2].toInt(),
                salt = bytes(fields, 5) ?: ByteArray(0),
                passwordHash = bytes(fields, 6) ?: ByteArray(0),
                bindingCodeHash = bytes(fields, 7),
                bindingExpiresEpochSecond = fields[8].takeIf(String::isNotEmpty)?.toLong(),
                boundSessionId = optional(fields, 9, decode),
                boundPlayerId = optional(fields, 10, decode),
                boundPlayerName = optional(fields, 11, decode),
                boundSlot = fields[12].toInt().takeIf { it >= 0 },
                lastChargeMatch = optional(fields, 3, decode),
                lastChargeAmount = fields[13].toInt(),
                lastChargeState = optional(fields, 14, decode),
                lastSettledMatch = optional(fields, 4, decode),
            )
        }
    }
}

/** 新账号默认投入：不超过单局上限，也不超过开局资金。 */
private fun defaultSpendFor(config: ExtractionConfig): Int {
    val coins = minOf(config.startingCoins, config.capacityOf(Ranks.GUEST_INDEX))
    return minOf(config.defaultSpend, config.maxSpend, coins.toInt())
}
