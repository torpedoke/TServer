package tserver.plugins.extraction.core

import tserver.api.storage.MutationKey
import tserver.api.storage.RowExpectation
import tserver.api.storage.SqlCommand
import tserver.api.storage.SqlValue
import tserver.api.storage.TransactionRequest
import tserver.api.storage.TransactionStep
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal data class StoredCoreConfig(
    val version: Long,
    val digest: String,
    val payload: ByteArray,
    val config: CoreEconomyConfig,
)

internal object CoreConfigurationCodec {
    private const val MAGIC = "TSW-CONFIG-1"
    private const val MAX_BYTES = 1024 * 1024

    fun encode(config: CoreEconomyConfig): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(MAGIC.toByteArray(UTF_8))
            out.writeInt(config.copiedRanks.size)
            config.copiedRanks.forEach { rank ->
                string(out, rank.name)
                out.writeLong(rank.capacity)
                out.writeInt(rank.winsRequired)
            }
            out.writeLong(config.pendingCap)
            out.writeInt(config.maxSpend)
            out.writeLong(config.startingCoins)
            out.writeInt(config.defaultSpend)
            out.writeInt(config.passwordIterations)
        }
        return bytes.toByteArray().also { require(it.size <= MAX_BYTES) }
    }

    fun decode(bytes: ByteArray): CoreEconomyConfig {
        require(bytes.size in MAGIC.length..MAX_BYTES)
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = ByteArray(MAGIC.length)
            input.readFully(magic)
            require(magic.contentEquals(MAGIC.toByteArray(UTF_8)))
            val rankCount = input.readInt()
            require(rankCount in 2..16)
            val ranks = ArrayList<RankPolicy>(rankCount)
            repeat(rankCount) {
                ranks += RankPolicy(string(input), input.readLong(), input.readInt())
            }
            val config = CoreEconomyConfig(
                ranks = ranks,
                pendingCap = input.readLong(),
                maxSpend = input.readInt(),
                startingCoins = input.readLong(),
                defaultSpend = input.readInt(),
                passwordIterations = input.readInt(),
            )
            require(input.available() == 0)
            return config
        }
    }

    fun digest(config: CoreEconomyConfig): String = sha256(encode(config))

    fun configureTransaction(
        operationKey: String,
        config: CoreEconomyConfig,
        expectedVersion: Long,
    ): TransactionRequest {
        require(expectedVersion in 0..(Long.MAX_VALUE - 1))
        val nextVersion = expectedVersion + 1
        val payload = encode(config)
        val digest = sha256(payload)
        val steps = ArrayList<TransactionStep>(config.copiedRanks.size + 3)
        val configValues = listOf(
            SqlValue.Integer(nextVersion),
            SqlValue.Text(digest),
            SqlValue.Blob(payload),
            SqlValue.Integer(payload.size.toLong()),
        )
        if (expectedVersion == 0L) {
            steps += TransactionStep(
                SqlCommand(
                    """
                    INSERT INTO core_config(
                        id, config_version, config_digest, config_payload,
                        config_byte_count, updated_at
                    ) VALUES(1, ?, ?, ?, ?, unixepoch())
                    ON CONFLICT(id) DO NOTHING
                    """.trimIndent(),
                    configValues,
                ),
                RowExpectation.Exactly(1),
            )
        } else {
            steps += TransactionStep(
                SqlCommand(
                    """
                    UPDATE core_config
                    SET config_version = config_version
                    WHERE id = 1 AND config_version = ?
                    """.trimIndent(),
                    listOf(SqlValue.Integer(expectedVersion)),
                ),
                RowExpectation.Exactly(1),
            )
        }
        steps += TransactionStep(
            SqlCommand("DELETE FROM rank_policy"),
            RowExpectation.Between(0, 16),
        )
        config.copiedRanks.forEachIndexed { index, rank ->
            steps += TransactionStep(
                SqlCommand(
                    """
                    INSERT INTO rank_policy(rank_index, name, capacity, wins_required, config_digest)
                    VALUES(?, ?, ?, ?, ?)
                    """.trimIndent(),
                    listOf(
                        SqlValue.Integer(index.toLong()),
                        SqlValue.Text(rank.name),
                        SqlValue.Integer(rank.capacity),
                        SqlValue.Integer(rank.winsRequired.toLong()),
                        SqlValue.Text(digest),
                    ),
                ),
                RowExpectation.Exactly(1),
            )
        }
        if (expectedVersion > 0) {
            steps += TransactionStep(
                SqlCommand(
                    """
                    UPDATE core_config
                    SET config_version = ?, config_digest = ?, config_payload = ?,
                        config_byte_count = ?, updated_at = unixepoch()
                    WHERE id = 1 AND config_version = ?
                    """.trimIndent(),
                    configValues + SqlValue.Integer(expectedVersion),
                ),
                RowExpectation.Exactly(1),
            )
        }
        return TransactionRequest(
            MutationKey("config.apply:${sha256(operationKey.toByteArray(UTF_8))}"),
            steps,
        )
    }

    fun bindExistingTransaction(
        operationKey: String,
        config: CoreEconomyConfig,
        expectedVersion: Long,
    ): TransactionRequest {
        require(expectedVersion >= 1)
        val digest = digest(config)
        return TransactionRequest(
            MutationKey("config.apply:${sha256(operationKey.toByteArray(UTF_8))}"),
            listOf(
                TransactionStep(
                    SqlCommand(
                        """
                        UPDATE core_config
                        SET updated_at = updated_at
                        WHERE id = 1 AND config_version = ? AND config_digest = ?
                        """.trimIndent(),
                        listOf(SqlValue.Integer(expectedVersion), SqlValue.Text(digest)),
                    ),
                    RowExpectation.Exactly(1),
                ),
            ),
        )
    }

    private fun string(out: DataOutputStream, value: String) {
        val bytes = value.toByteArray(UTF_8)
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun string(input: DataInputStream): String {
        val size = input.readInt()
        require(size in 0..1024)
        return String(ByteArray(size).also(input::readFully), UTF_8)
    }
}

internal object CredentialPolicy {
    private const val SALT_BYTES = 16
    private const val HASH_BITS = 256

    fun saltFor(operationKey: String): ByteArray =
        MessageDigest.getInstance("SHA-256")
            .digest("tsw-credential-salt-v1:$operationKey".toByteArray(UTF_8))
            .copyOf(SALT_BYTES)

    fun hash(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, HASH_BITS)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun matches(expected: ByteArray, actual: ByteArray): Boolean = MessageDigest.isEqual(expected, actual)
}

internal fun parameterDigest(vararg values: String): String {
    val out = ByteArrayOutputStream()
    DataOutputStream(out).use { data ->
        values.forEach { value ->
            val bytes = value.toByteArray(UTF_8)
            data.writeInt(bytes.size)
            data.write(bytes)
        }
    }
    return sha256(out.toByteArray())
}
