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

data class AccountView(
    val username: String,
    val coins: Long,
    val matchSpend: Int,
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

    fun register(username: String, password: String): RegisterResult {
        val normalized = normalizeUsername(username)
            ?: return RegisterResult.Invalid("用户名需为 3–24 位小写字母、数字或下划线")
        try {
            validatePassword(password)
        } catch (error: IllegalArgumentException) {
            return RegisterResult.Invalid(error.message ?: "密码无效")
        }
        return update { accounts ->
            if (accounts.containsKey(normalized)) return@update RegisterResult.AlreadyExists
            if (accounts.size >= config.maxAccounts) return@update RegisterResult.Full
            val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
            val hash = passwordHash(password, salt, config.passwordIterations)
            val account = StoredAccount(
                username = normalized,
                coins = config.startingCoins,
                matchSpend = 0,
                salt = salt,
                passwordHash = hash,
            )
            accounts[normalized] = account
            RegisterResult.Created(account.view())
        }
    }

    fun login(username: String, password: String): LoginResult {
        val normalized = normalizeUsername(username) ?: return LoginResult.Invalid
        val salt = read { it[normalized]?.salt?.copyOf() } ?: return LoginResult.Invalid
        val hash = passwordHash(password, salt, config.passwordIterations)
        val account = read { it[normalized] } ?: return LoginResult.Invalid
        return if (MessageDigest.isEqual(hash, account.passwordHash)) LoginResult.Success(account.view())
        else LoginResult.Invalid
    }

    fun account(username: String): AccountView? =
        read { it[normalizeUsername(username)]?.view() }

    fun accountForPlayer(sessionId: String, playerId: String): AccountView? =
        read { accounts ->
            accounts.values.firstOrNull {
                it.boundSessionId == sessionId && it.boundPlayerId == playerId
            }?.view()
        }

    fun boundAccounts(sessionId: String): List<AccountView> =
        read { accounts ->
            accounts.values.filter { it.boundSessionId == sessionId }
                .sortedBy { it.username }
                .map(StoredAccount::view)
        }

    internal fun accountCountForTest(): Int = read { it.size }

    fun setSpend(username: String, coins: Int): AccountView? {
        require(coins in 0..config.maxSpend) { "投入金币必须在 0..${config.maxSpend}" }
        return update { accounts ->
            accounts[normalizeUsername(username)]?.let {
                it.matchSpend = coins
                it.view()
            }
        }
    }

    fun grant(username: String, coins: Long): AccountView? {
        require(coins in 0..ExtractionConfig.MAX_COINS) { "发放金币越界" }
        return update { accounts ->
            accounts[normalizeUsername(username)]?.let {
                it.coins = (it.coins + coins).coerceAtMost(ExtractionConfig.MAX_COINS)
                it.view()
            }
        }
    }

    fun issueBindingCode(username: String): String? {
        val normalized = normalizeUsername(username) ?: return null
        return update { accounts ->
            val account = accounts[normalized] ?: return@update null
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
            BindResult.Bound(account.view(), previous)
        }
    }

    fun unlink(username: String): AccountView? = update { accounts ->
        accounts[normalizeUsername(username)]?.let {
            it.clearBinding()
            it.view()
        }
    }

    /** 同一 matchKey 只扣一次；不足、已扣和已退款各有明确结果。 */
    fun charge(username: String, matchKey: String, amount: Int): ChargeResult {
        require(amount in 0..config.maxSpend) { "扣款金额越界" }
        val normalized = normalizeUsername(username) ?: return ChargeResult.Missing
        return update { accounts ->
            val account = accounts[normalized] ?: return@update ChargeResult.Missing
            if (account.lastChargeMatch == matchKey) {
                return@update when (account.lastChargeState) {
                    CHARGE_CHARGED -> ChargeResult.AlreadyCharged(account.view())
                    CHARGE_REFUNDED -> ChargeResult.AlreadyRefunded(account.view())
                    else -> ChargeResult.Insufficient(account.view())
                }
            }
            account.lastChargeMatch = matchKey
            account.lastChargeAmount = amount
            if (account.coins < amount) {
                account.lastChargeState = CHARGE_INSUFFICIENT
                return@update ChargeResult.Insufficient(account.view())
            }
            account.coins -= amount
            account.lastChargeState = CHARGE_CHARGED
            ChargeResult.Charged(account.view(), amount)
        }
    }

    fun refund(username: String, matchKey: String): RefundResult {
        val normalized = normalizeUsername(username) ?: return RefundResult.NotRefundable(null)
        return update { accounts ->
            val account = accounts[normalized] ?: return@update RefundResult.NotRefundable(null)
            if (account.lastChargeMatch != matchKey || account.lastChargeState != CHARGE_CHARGED) {
                return@update RefundResult.NotRefundable(account.view())
            }
            val amount = account.lastChargeAmount
            account.coins = (account.coins + amount).coerceAtMost(ExtractionConfig.MAX_COINS)
            account.lastChargeState = CHARGE_REFUNDED
            RefundResult.Refunded(account.view(), amount)
        }
    }

    /** 同一 matchKey 只发放一次；与扣款状态相互独立。 */
    fun award(username: String, matchKey: String, amount: Long): AwardResult {
        require(amount in 0..ExtractionConfig.MAX_COINS) { "奖励金额越界" }
        val normalized = normalizeUsername(username) ?: return AwardResult.Missing
        return update { accounts ->
            val account = accounts[normalized] ?: return@update AwardResult.Missing
            if (account.lastSettledMatch == matchKey) {
                return@update AwardResult.AlreadySettled(account.view())
            }
            account.coins = (account.coins + amount).coerceAtMost(ExtractionConfig.MAX_COINS)
            account.lastSettledMatch = matchKey
            AwardResult.Awarded(account.view(), amount)
        }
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
        require(lines.first() == STATE_HEADER) { "账号文件版本不受支持" }
        val accounts = LinkedHashMap<String, StoredAccount>()
        lines.drop(1).forEach { line ->
            val fields = line.split('\t')
            require(fields.size == FIELD_COUNT) { "账号文件列数无效" }
            val username = decode(fields[0])
            require(username.matches(USERNAME_PATTERN)) { "账号文件含无效用户名" }
            require(accounts.put(username, StoredAccount.restore(fields, ::decode)) == null) {
                "账号文件含重复用户名"
            }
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

    private companion object {
        const val STATE_HEADER = "TSW1"
        const val FIELD_COUNT = 15
        const val MAX_STATE_BYTES = 16 * 1024 * 1024
        const val SALT_BYTES = 16
        const val HASH_BITS = 256
        const val BIND_CODE_LENGTH = 10
        const val BIND_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val BIND_CODE_PATTERN = Regex("[A-Z2-9]{10}")
        val USERNAME_PATTERN = Regex("[a-z0-9_]{3,24}")
        const val CHARGE_CHARGED = "CHARGED"
        const val CHARGE_REFUNDED = "REFUNDED"
        const val CHARGE_INSUFFICIENT = "INSUFFICIENT"

        fun normalizeUsername(value: String?): String? {
            val normalized = value?.trim()?.lowercase(Locale.ROOT) ?: return null
            return normalized.takeIf { it.matches(USERNAME_PATTERN) }
        }

        fun validatePassword(password: String) {
            require(password.length in 8..128) { "密码长度必须为 8..128" }
            require(password.none { Character.isISOControl(it) }) { "密码不能包含控制字符" }
        }
    }
}

private class StoredAccount(
    val username: String,
    var coins: Long,
    var matchSpend: Int,
    val salt: ByteArray,
    val passwordHash: ByteArray,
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

    fun view(): AccountView = AccountView(
        username = username,
        coins = coins,
        matchSpend = matchSpend,
        boundPlayer = if (boundSessionId != null && boundPlayerId != null && boundPlayerName != null && boundSlot != null) {
            BoundPlayer(boundSessionId!!, boundPlayerId!!, boundPlayerName!!, boundSlot!!)
        } else null,
    )

    fun serialize(encode: (String?) -> String): List<String> = listOf(
        encode(username),
        coins.toString(),
        matchSpend.toString(),
        encode(lastChargeMatch),
        encode(lastSettledMatch),
        Base64.getUrlEncoder().withoutPadding().encodeToString(salt),
        Base64.getUrlEncoder().withoutPadding().encodeToString(passwordHash),
        bindingCodeHash?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }.orEmpty(),
        bindingExpiresEpochSecond?.toString().orEmpty(),
        encode(boundSessionId),
        encode(boundPlayerId),
        encode(boundPlayerName),
        (boundSlot ?: -1).toString(),
        lastChargeAmount.toString(),
        encode(lastChargeState),
    )

    companion object {
        fun restore(fields: List<String>, decode: (String) -> String): StoredAccount {
            fun bytes(position: Int): ByteArray? = fields[position].takeIf(String::isNotEmpty)
                ?.let { Base64.getUrlDecoder().decode(it) }
            fun optional(position: Int): String? = fields[position].takeIf(String::isNotEmpty)?.let(decode)
            return StoredAccount(
                username = decode(fields[0]),
                coins = fields[1].toLong(),
                matchSpend = fields[2].toInt(),
                salt = requireNotNull(bytes(5)) { "账号缺少 salt" },
                passwordHash = requireNotNull(bytes(6)) { "账号缺少密码摘要" },
                bindingCodeHash = bytes(7),
                bindingExpiresEpochSecond = fields[8].takeIf(String::isNotEmpty)?.toLong(),
                boundSessionId = optional(9),
                boundPlayerId = optional(10),
                boundPlayerName = optional(11),
                boundSlot = fields[12].toInt().takeIf { it >= 0 },
                lastChargeMatch = optional(3),
                lastSettledMatch = optional(4),
                lastChargeAmount = fields[13].toInt(),
                lastChargeState = optional(14),
            )
        }
    }
}
