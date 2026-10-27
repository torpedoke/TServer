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
    /** 已结算但未入账的资金：只有登录态才能结算入账。 */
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

sealed interface BindResult {
    data class Bound(val account: AccountView, val previousAccount: String?) : BindResult
    data object InvalidCode : BindResult
    data object ExpiredCode : BindResult
}

/** `accounts.state` 每行的列数；两个类（AccountStore / StoredAccount）共用。 */
private const val ACCOUNT_FIELD_COUNT = 22

/**
 * 两个插件进程内实例共享的小型账号文件。
 *
 * 账号主键是客户端指纹（packet 110 的 networkClientId）：服务器「按 uuid 记住玩家」，
 * 进服即建档、随时可玩，不需要先注册。指纹只用来定位账号，不是凭据；
 * 密码只用来解锁两件事——把「待结算」入账，以及晋级。
 *
 * 每次事务都在 `.lock` 上加 OS 文件锁，重新读取完整状态并以临时文件 + 原子替换提交。
 * 这样 Web 线程和房间事件线程即使来自不同类加载器，也不会互相覆盖金币。
 * 这是测试插件存储，不是未来正式数据库 SPI；账号规模、事务大小均有硬上限。
 */
class AccountStore(
    dataDirectory: Path,
    private val config: ExtractionConfig,
    private val clock: () -> Instant = Instant::now,
    private val random: SecureRandom = SecureRandom(),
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
     * 登录后才允许的「结算入账」：先按当前容量把待结算搬进资金，
     * 再按胜场晋级（容量变大）后继续搬，直到搬不动为止。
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

    /** 记录一场胜利；同一 matchKey 只记一次。 */
    fun recordWin(username: String, matchKey: String): AccountView? {
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized } ?: return@update null
            if (account.lastWinMatch == matchKey) return@update account.view(config)
            account.lastWinMatch = matchKey
            account.winsInRank += 1
            account.view(config)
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

    /** 同一 matchKey 只扣一次；不足、已扣和已退款各有明确结果。只扣资金，不动待结算。 */
    fun charge(username: String, matchKey: String, amount: Int): ChargeResult {
        require(amount in 0..config.maxSpend) { "扣款金额越界" }
        val normalized = normalizeUsername(username) ?: return ChargeResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update ChargeResult.Missing
            if (account.lastChargeMatch == matchKey) {
                return@update when (account.lastChargeState) {
                    CHARGE_CHARGED -> ChargeResult.AlreadyCharged(account.view(config))
                    CHARGE_REFUNDED -> ChargeResult.AlreadyRefunded(account.view(config))
                    else -> ChargeResult.Insufficient(account.view(config))
                }
            }
            account.lastChargeMatch = matchKey
            account.lastChargeAmount = amount
            if (account.coins < amount) {
                account.lastChargeState = CHARGE_INSUFFICIENT
                return@update ChargeResult.Insufficient(account.view(config))
            }
            account.coins -= amount
            account.lastChargeState = CHARGE_CHARGED
            ChargeResult.Charged(account.view(config), amount)
        }
    }

    fun refund(username: String, matchKey: String): RefundResult {
        val normalized = normalizeUsername(username) ?: return RefundResult.NotRefundable(null)
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update RefundResult.NotRefundable(null)
            if (account.lastChargeMatch != matchKey || account.lastChargeState != CHARGE_CHARGED) {
                return@update RefundResult.NotRefundable(account.view(config))
            }
            val amount = account.lastChargeAmount
            account.coins += amount
            account.lastChargeState = CHARGE_REFUNDED
            RefundResult.Refunded(account.view(config), amount)
        }
    }

    /** 结算奖励一律进「待结算」，登录后才入账；同一 matchKey 只记一次。 */
    fun award(username: String, matchKey: String, amount: Long): AwardResult {
        require(amount in 0..ExtractionConfig.MAX_COINS) { "奖励金额越界" }
        val normalized = normalizeUsername(username) ?: return AwardResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update AwardResult.Missing
            if (account.lastSettledMatch == matchKey) {
                return@update AwardResult.AlreadySettled(account.view(config))
            }
            creditPending(account, amount)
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
                val accounts = readState()
                val result = block(accounts)
                if (write) writeState(accounts)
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

    private fun readState(): MutableMap<String, StoredAccount> {
        if (Files.notExists(stateFile)) return LinkedHashMap()
        val bytes = Files.readAllBytes(stateFile)
        val text = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        val lines = text.lineSequence().filter(String::isNotBlank).toList()
        if (lines.isEmpty()) return LinkedHashMap()
        val accounts = LinkedHashMap<String, StoredAccount>()
        when (val header = lines.first()) {
            STATE_HEADER, PREVIOUS_HEADER -> lines.drop(1).forEach { line ->
                val fields = line.split('\t')
                require(fields.size in ACCOUNT_FIELD_COUNT - 1..ACCOUNT_FIELD_COUNT) { "账号文件列数无效" }
                val account = StoredAccount.restore(fields, ::decode)
                require(account.username.matches(USERNAME_PATTERN)) { "账号文件含无效用户名" }
                require(account.rankIndex in config.ranks.indices) { "账号文件含无效军衔" }
                require(accounts.put(account.uuid, account) == null) { "账号文件含重复客户端身份" }
            }
            OLD_HEADER -> lines.drop(1).forEach { line ->
                val fields = line.split('\t')
                require(fields.size == OLD_FIELD_COUNT) { "旧账号文件列数无效" }
                val account = StoredAccount.restoreOld(fields, ::decode)
                require(account.username.matches(USERNAME_PATTERN)) { "账号文件含无效用户名" }
                require(accounts.put(account.uuid, account) == null) { "账号文件含重复客户端身份" }
            }
            LEGACY_HEADER -> lines.drop(1).forEach { line ->
                val fields = line.split('\t')
                require(fields.size == LEGACY_FIELD_COUNT) { "旧账号文件列数无效" }
                val account = StoredAccount.restoreLegacy(fields, ::decode)
                require(account.username.matches(USERNAME_PATTERN)) { "账号文件含无效用户名" }
                require(accounts.put(account.uuid, account) == null) { "账号文件含重复用户名" }
            }
            else -> error("账号文件版本不受支持：$header")
        }
        return accounts
    }

    private fun writeState(accounts: Map<String, StoredAccount>) {
        val text = buildString {
            append(STATE_HEADER).append('\n')
            accounts.values.sortedBy { it.username }.forEach { account ->
                append(account.serialize(::encode).joinToString("\t")).append('\n')
                if (length > MAX_STATE_BYTES) error("账号文件超过大小上限")
            }
        }
        val temporary = directory.resolve("accounts.state.tmp-${UUID.randomUUID()}")
        try {
            FileChannel.open(
                temporary,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE,
            ).use { channel ->
                val bytes = text.toByteArray(StandardCharsets.UTF_8)
                var buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temporary, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(temporary, stateFile, StandardCopyOption.REPLACE_EXISTING)
            }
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

    private fun decode(value: String): String = String(decoder.decode(value), StandardCharsets.UTF_8)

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
        const val STATE_HEADER = "TSW4"
        /** TSW3 与 TSW4 只差末尾新增的列，右补空串即可读。 */
        const val PREVIOUS_HEADER = "TSW3"
        const val OLD_HEADER = "TSW2"
        const val LEGACY_HEADER = "TSW1"
        const val OLD_FIELD_COUNT = 19
        const val LEGACY_FIELD_COUNT = 15
        const val MAX_STATE_BYTES = 16 * 1024 * 1024
        const val SALT_BYTES = 16
        const val HASH_BITS = 256
        const val BIND_CODE_LENGTH = 10
        const val BIND_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        const val USERNAME_MIN_LENGTH = 3
        const val USERNAME_MAX_LENGTH = 24
        const val DISPLAY_NAME_MAX_LENGTH = 32
        val BIND_CODE_PATTERN = Regex("[A-Z2-9]{10}")
        val USERNAME_PATTERN = Regex("[a-z0-9_]{$USERNAME_MIN_LENGTH,$USERNAME_MAX_LENGTH}")
        const val CHARGE_CHARGED = "CHARGED"
        const val CHARGE_REFUNDED = "REFUNDED"
        const val CHARGE_INSUFFICIENT = "INSUFFICIENT"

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
) {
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
