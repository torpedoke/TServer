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

internal object CanonicalTransactionCodec {
    private const val MAGIC = "TSW-TX-1"
    private const val MAX_BYTES = 1024 * 1024
    private const val MAX_STEPS = 100
    private const val MAX_BINDINGS = 1024

    fun encode(request: TransactionRequest): ByteArray {
        require(request.steps.size in 1..MAX_STEPS)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(MAGIC.toByteArray(UTF_8))
            string(out, request.key.value)
            out.writeInt(request.steps.size)
            request.steps.forEach { step ->
                string(out, step.command.sql)
                out.writeInt(step.command.bindings.size)
                step.command.bindings.forEach { value -> writeValue(out, value) }
                when (val expect = step.expect) {
                    null -> out.writeByte(0)
                    is RowExpectation.Exactly -> {
                        out.writeByte(1)
                        out.writeLong(expect.count)
                    }
                    is RowExpectation.Between -> {
                        out.writeByte(2)
                        out.writeLong(expect.min)
                        out.writeLong(expect.max)
                    }
                }
            }
        }
        return bytes.toByteArray().also { require(it.size <= MAX_BYTES) }
    }

    fun decode(bytes: ByteArray): TransactionRequest {
        require(bytes.size in MAGIC.length..MAX_BYTES)
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val magic = ByteArray(MAGIC.length)
            input.readFully(magic)
            require(magic.contentEquals(MAGIC.toByteArray(UTF_8)))
            val key = MutationKey(string(input))
            val stepCount = input.readInt()
            require(stepCount in 1..MAX_STEPS)
            val steps = ArrayList<TransactionStep>(stepCount)
            repeat(stepCount) {
                val sql = string(input)
                val bindingCount = input.readInt()
                require(bindingCount in 0..MAX_BINDINGS)
                val bindings = ArrayList<SqlValue>(bindingCount)
                repeat(bindingCount) { bindings += readValue(input) }
                val expectation = when (input.readUnsignedByte()) {
                    0 -> null
                    1 -> RowExpectation.Exactly(input.readLong())
                    2 -> RowExpectation.Between(input.readLong(), input.readLong())
                    else -> error("unknown expectation tag")
                }
                steps += TransactionStep(SqlCommand(sql, bindings), expectation)
            }
            require(input.available() == 0)
            return TransactionRequest(key, steps)
        }
    }

    fun fingerprint(request: TransactionRequest): String =
        MessageDigest.getInstance("SHA-256").digest(encode(request)).joinToString("") { "%02x".format(it) }

    /** Mirrors the host transaction fingerprint so FOUND receipts can be checked before confirmation. */
    fun hostTransactionFingerprint(request: TransactionRequest): String {
        val commandBytes = ByteArrayOutputStream()
        DataOutputStream(commandBytes).use { out ->
            request.steps.forEach { step ->
                val sql = step.command.sql.toByteArray(UTF_8)
                out.writeInt(sql.size)
                out.write(sql)
                out.writeInt(step.command.bindings.size)
                step.command.bindings.forEach { value ->
                    when (value) {
                        SqlValue.Null -> out.writeByte(0)
                        is SqlValue.Text -> {
                            out.writeByte(1)
                            val bytes = value.value.toByteArray(UTF_8)
                            out.writeInt(bytes.size)
                            out.write(bytes)
                        }
                        is SqlValue.Integer -> {
                            out.writeByte(2)
                            out.writeLong(value.value)
                        }
                        is SqlValue.Real -> {
                            out.writeByte(3)
                            out.writeDouble(value.value)
                        }
                        is SqlValue.Blob -> {
                            out.writeByte(4)
                            val bytes = value.value
                            out.writeInt(bytes.size)
                            out.write(bytes)
                        }
                    }
                }
            }
        }
        val commandFingerprint = sha256(commandBytes.toByteArray())
        val handshake = ByteArrayOutputStream()
        DataOutputStream(handshake).use { out ->
            out.writeUTF("tserver.transaction.v1")
            out.writeUTF(commandFingerprint)
            out.writeInt(request.steps.size)
            request.steps.forEach { step ->
                when (val expect = step.expect) {
                    null -> out.writeByte(0)
                    is RowExpectation.Exactly -> {
                        out.writeByte(1)
                        out.writeLong(expect.count)
                    }
                    is RowExpectation.Between -> {
                        out.writeByte(2)
                        out.writeLong(expect.min)
                        out.writeLong(expect.max)
                    }
                }
            }
        }
        return sha256(handshake.toByteArray())
    }

    private fun writeValue(out: DataOutputStream, value: SqlValue) {
        when (value) {
            SqlValue.Null -> out.writeByte(0)
            is SqlValue.Text -> {
                out.writeByte(1)
                string(out, value.value)
            }
            is SqlValue.Integer -> {
                out.writeByte(2)
                out.writeLong(value.value)
            }
            is SqlValue.Real -> {
                out.writeByte(3)
                out.writeDouble(value.value)
            }
            is SqlValue.Blob -> {
                out.writeByte(4)
                bytes(out, value.value)
            }
        }
    }

    private fun readValue(input: DataInputStream): SqlValue = when (input.readUnsignedByte()) {
        0 -> SqlValue.Null
        1 -> SqlValue.Text(string(input))
        2 -> SqlValue.Integer(input.readLong())
        3 -> SqlValue.Real(input.readDouble().also(::requireFinite))
        4 -> SqlValue.Blob(bytes(input))
        else -> error("unknown binding tag")
    }

    private fun string(out: DataOutputStream, value: String) {
        require(UTF_8.newEncoder().canEncode(value))
        bytes(out, value.toByteArray(UTF_8))
    }

    private fun string(input: DataInputStream): String {
        val value = String(bytes(input), UTF_8)
        require(UTF_8.newEncoder().canEncode(value))
        return value
    }

    private fun bytes(out: DataOutputStream, value: ByteArray) {
        require(value.size <= MAX_BYTES)
        out.writeInt(value.size)
        out.write(value)
    }

    private fun bytes(input: DataInputStream): ByteArray {
        val length = input.readInt()
        require(length in 0..MAX_BYTES)
        return ByteArray(length).also(input::readFully)
    }

    private fun requireFinite(value: Double) = require(value.isFinite())
}

internal object SettlementFactCodec {
    fun digest(request: PrepareSettlementRequest): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write("TSW-FACTS-1".toByteArray(UTF_8))
            writeString(out, request.matchKey)
            out.writeInt(request.ruleVersion)
            val ordered = request.copiedMembers.sortedBy { it.participantId }
            out.writeInt(ordered.size)
            ordered.forEach {
                writeString(out, it.participantId)
                writeString(out, it.accountId)
                out.writeInt(it.slot)
                out.writeBoolean(it.won)
                writeString(out, it.mineKey)
                out.writeLong(it.reward)
            }
        }
        return sha256(bytes.toByteArray())
    }

    fun digest(matchKey: String, ruleVersion: Int, members: List<SettlementMemberFact>): String =
        digest(PrepareSettlementRequest(matchKey, ruleVersion, members))

    private fun writeString(out: DataOutputStream, value: String) {
        val encoded = value.toByteArray(UTF_8)
        out.writeInt(encoded.size)
        out.write(encoded)
    }
}

internal fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
