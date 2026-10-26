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
    val coins: Long,
    /** 超出军衔容量后寄存的金币，不可直接消费，只在晋升时回流余额。 */
    val overflow: Long,
    val matchSpend: Int,
    val hasPassword: Boolean,
    val boundPlayer: BoundPlayer?,
)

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
    data object UnknownRank : PromoteResult
    data object Missing : PromoteResult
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

/**
 * 两个插件进程内实例共享的小型账号文件。
 *
 * 账号主键是客户端指纹（packet 110 的 networkClientId），它只用来定位账号，不是凭据：
 * 同机重装会变、改过的客户端也能伪造，所以消费金币必须通过密码登录。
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
     * 这是唯一会自动创建账号的入口：铁锈战争没有固定等待房，注册只能由玩家在游戏内主动完成，
     * 因此先用匿名档接住第一次进服，再提示 `sw register <密码>` 升为士兵。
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
                )
                accounts[identity] = account
                account.view(config)
            }
        }
    }

    /** `sw register <密码>`：给当前客户端指纹设密码并晋升为士兵；重复注册返回 [RegisterResult.AlreadyExists]。 */
    fun register(uuid: String, displayName: String, password: String): RegisterResult {
        val identity = normalizeUuid(uuid)
            ?: return RegisterResult.Invalid("服务器无法识别该客户端身份，暂时不能注册。")
        try {
            validatePassword(password)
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
                ).also { accounts[identity] = it }
            }
            if (account.passwordHash.isNotEmpty()) return@update RegisterResult.AlreadyExists
            val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
            account.salt = salt
            account.passwordHash = passwordHash(password, salt, config.passwordIterations)
            account.displayName = name
            if (account.rankIndex < Ranks.MEMBER_INDEX) account.rankIndex = Ranks.MEMBER_INDEX
            absorbOverflow(account)
            RegisterResult.Created(account.view(config))
        }
    }

    fun login(uuid: String, password: String): LoginResult {
        val identity = normalizeUuid(uuid) ?: return LoginResult.Invalid
        val digest = read { accounts ->
            accounts[identity]?.takeIf { it.passwordHash.isNotEmpty() }
                ?.let { it.salt.copyOf() to it.passwordHash.copyOf() }
        } ?: return LoginResult.Invalid
        val candidate = passwordHash(password, digest.first, config.passwordIterations)
        if (!MessageDigest.isEqual(candidate, digest.second)) return LoginResult.Invalid
        val view = read { accounts ->
            accounts[identity]?.takeIf { it.passwordHash.isNotEmpty() }?.view(config)
        } ?: return LoginResult.Invalid
        return LoginResult.Success(view)
    }

    /** 网页只能拿到玩家自己记下的账号别名，没有客户端指纹，所以按别名登录。 */
    fun loginByUsername(username: String, password: String): LoginResult {
        val normalized = normalizeUsername(username) ?: return LoginResult.Invalid
        val digest = read { accounts ->
            accounts.values.firstOrNull { it.username == normalized && it.passwordHash.isNotEmpty() }
                ?.let { it.salt.copyOf() to it.passwordHash.copyOf() }
        } ?: return LoginResult.Invalid
        val candidate = passwordHash(password, digest.first, config.passwordIterations)
        if (!MessageDigest.isEqual(candidate, digest.second)) return LoginResult.Invalid
        return account(normalized)?.let { LoginResult.Success(it) } ?: LoginResult.Invalid
    }

    fun hasPassword(uuid: String): Boolean {
        val identity = normalizeUuid(uuid) ?: return false
        return read { accounts -> accounts[identity]?.passwordHash?.isNotEmpty() == true }
    }

    /** 管理员改军衔；晋升时把滞纳回流到余额。 */
    fun promote(username: String, rankName: String): PromoteResult {
        val rank = config.rankNamed(rankName) ?: return PromoteResult.UnknownRank
        val index = config.indexOf(rank)
        val normalized = normalizeUsername(username) ?: return PromoteResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update PromoteResult.Missing
            val previous = config.rankAt(account.rankIndex).name
            account.rankIndex = index
            absorbOverflow(account)
            PromoteResult.Promoted(account.view(config), previous)
        }
    }

    fun accountByUuid(uuid: String): AccountView? {
        val identity = normalizeUuid(uuid) ?: return null
        return read { accounts -> accounts[identity]?.view(config) }
    }

    fun account(username: String): AccountView? {
        val normalized = normalizeUsername(username) ?: return null
        return read { accounts -> accounts.values.firstOrNull { it.username == normalized }?.view(config) }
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

    fun grant(username: String, coins: Long): AccountView? {
        require(coins in 0..ExtractionConfig.MAX_COINS) { "发放金币越界" }
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            accounts.values.firstOrNull { it.username == normalized }?.let {
                credit(it, coins)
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

    /** 同一 matchKey 只扣一次；不足、已扣和已退款各有明确结果。只扣余额，不动滞纳。 */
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
            credit(account, amount.toLong())
            account.lastChargeState = CHARGE_REFUNDED
            RefundResult.Refunded(account.view(config), amount)
        }
    }

    /** 同一 matchKey 只发放一次；与扣款状态相互独立。 */
    fun award(username: String, matchKey: String, amount: Long): AwardResult {
        require(amount in 0..ExtractionConfig.MAX_COINS) { "奖励金额越界" }
        val normalized = normalizeUsername(username) ?: return AwardResult.Missing
        return update { accounts ->
            val account = accounts.values.firstOrNull { it.username == normalized }
                ?: return@update AwardResult.Missing
            if (account.lastSettledMatch == matchKey) {
                return@update AwardResult.AlreadySettled(account.view(config))
            }
            credit(account, amount)
            account.lastSettledMatch = matchKey
            AwardResult.Awarded(account.view(config), amount)
        }
    }

    /** 入账：超出军衔容量的部分转入滞纳，滞纳本身有上限，再超出的直接丢弃。 */
    private fun credit(account: StoredAccount, amount: Long) {
        val capacity = config.capacityOf(account.rankIndex)
        val total = account.coins + amount
        if (total <= capacity) {
            account.coins = total
            return
        }
        account.coins = capacity
        account.overflow = minOf(config.overflowCap, account.overflow + (total - capacity))
    }

    /** 只在晋升（容量变大）时把滞纳回流到余额，因此滞纳不能当钱包用。 */
    private fun absorbOverflow(account: StoredAccount) {
        if (account.overflow <= 0) return
        val capacity = config.capacityOf(account.rankIndex)
        if (account.coins >= capacity) return
        val moved = minOf(account.overflow, capacity - account.coins)
        account.coins += moved
        account.overflow -= moved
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
            STATE_HEADER -> lines.drop(1).forEach { line ->
                val fields = line.split('\t')
                require(fields.size == FIELD_COUNT) { "账号文件列数无效" }
                val account = StoredAccount.restore(fields, ::decode)
                require(account.username.matches(USERNAME_PATTERN)) { "账号文件含无效用户名" }
                require(account.rankIndex in config.ranks.indices) { "账号文件含无效军衔" }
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

    private fun encode(value: String?): String = value?.let { encoder.encodeToString(it.toByteArray(StandardCharsets.UTF_8)) } ?: ""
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
        const val STATE_HEADER = "TSW2"
        const val LEGACY_HEADER = "TSW1"
        const val FIELD_COUNT = 19
        const val LEGACY_FIELD_COUNT = 15
        const val MAX_STATE_BYTES = 16 * 1024 * 1024
        const val SALT_BYTES = 16
        const val HASH_BITS = 256
        const val BIND_CODE_LENGTH = 10
        const val BIND_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        const val USERNAME_MIN_LENGTH = 3
        const val USERNAME_MAX_LENGTH = 24
        const val DISPLAY_NAME_MAX_LENGTH = 32
        const val LEGACY_UUID_PREFIX = "legacy:"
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

        fun validatePassword(password: String) {
            require(password.length in 8..128) { "密码长度必须为 8..128" }
            require(password.none { Character.isISOControl(it) }) { "密码不能包含控制字符" }
            // 游戏内命令按空白切分参数，带空格的密码无法在 `sw register` 中输入。
            require(password.none { it.isWhitespace() }) { "密码不能包含空格" }
        }
    }
}

private class StoredAccount(
    val uuid: String,
    val username: String,
    var displayName: String,
    var rankIndex: Int,
    var coins: Long,
    var overflow: Long = 0,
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
) {
    fun clearBinding() {
        boundSessionId = null
        boundPlayerId = null
        boundPlayerName = null
        boundSlot = null
    }

    fun view(config: ExtractionConfig): AccountView = AccountView(
        username = username,
        displayName = displayName,
        rank = config.rankAt(rankIndex).name,
        rankIndex = rankIndex,
        capacity = config.rankAt(rankIndex).capacity,
        coins = coins,
        overflow = overflow,
        matchSpend = matchSpend,
        hasPassword = passwordHash.isNotEmpty(),
        boundPlayer = if (boundSessionId != null && boundPlayerId != null && boundPlayerName != null && boundSlot != null) {
            BoundPlayer(boundSessionId!!, boundPlayerId!!, boundPlayerName!!, boundSlot!!)
        } else null,
    )

    fun serialize(encode: (String?) -> String): List<String> = listOf(
        encode(uuid),
        encode(username),
        encode(displayName),
        rankIndex.toString(),
        coins.toString(),
        overflow.toString(),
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
    )

    companion object {
        fun restore(fields: List<String>, decode: (String) -> String): StoredAccount {
            fun bytes(position: Int): ByteArray? = fields[position].takeIf(String::isNotEmpty)
                ?.let { Base64.getUrlDecoder().decode(it) }
            fun optional(position: Int): String? = fields[position].takeIf(String::isNotEmpty)?.let(decode)
            return StoredAccount(
                uuid = decode(fields[0]),
                username = decode(fields[1]),
                displayName = decode(fields[2]),
                rankIndex = fields[3].toInt(),
                coins = fields[4].toLong(),
                overflow = fields[5].toLong(),
                matchSpend = fields[6].toInt(),
                salt = bytes(7) ?: ByteArray(0),
                passwordHash = bytes(8) ?: ByteArray(0),
                bindingCodeHash = bytes(9),
                bindingExpiresEpochSecond = fields[10].takeIf(String::isNotEmpty)?.toLong(),
                boundSessionId = optional(11),
                boundPlayerId = optional(12),
                boundPlayerName = optional(13),
                boundSlot = fields[14].toInt().takeIf { it >= 0 },
                lastChargeMatch = optional(15),
                lastChargeAmount = fields[16].toInt(),
                lastChargeState = optional(17),
                lastSettledMatch = optional(18),
            )
        }

        /** TSW1 没有客户端身份，用 `legacy:用户名` 当占位主键；这些账号仍只能靠绑定码/网页登录。 */
        fun restoreLegacy(fields: List<String>, decode: (String) -> String): StoredAccount {
            fun bytes(position: Int): ByteArray? = fields[position].takeIf(String::isNotEmpty)
                ?.let { Base64.getUrlDecoder().decode(it) }
            fun optional(position: Int): String? = fields[position].takeIf(String::isNotEmpty)?.let(decode)
            val username = decode(fields[0])
            return StoredAccount(
                uuid = "legacy:$username",
                username = username,
                displayName = username,
                rankIndex = Ranks.MEMBER_INDEX,
                coins = fields[1].toLong(),
                overflow = 0,
                matchSpend = fields[2].toInt(),
                salt = bytes(5) ?: ByteArray(0),
                passwordHash = bytes(6) ?: ByteArray(0),
                bindingCodeHash = bytes(7),
                bindingExpiresEpochSecond = fields[8].takeIf(String::isNotEmpty)?.toLong(),
                boundSessionId = optional(9),
                boundPlayerId = optional(10),
                boundPlayerName = optional(11),
                boundSlot = fields[12].toInt().takeIf { it >= 0 },
                lastChargeMatch = optional(3),
                lastChargeAmount = fields[13].toInt(),
                lastChargeState = optional(14),
                lastSettledMatch = optional(4),
            )
        }
    }
}
