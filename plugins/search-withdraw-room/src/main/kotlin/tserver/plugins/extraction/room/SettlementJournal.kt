package tserver.plugins.extraction.room

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID

/** 实验插件的终局快照。OPEN/REVIEW 不提供足够证据自动发奖。 */
internal class SettlementJournal(
    private val directory: Path,
    private val writeMove: (Path, Path) -> Unit = { source, target ->
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    },
) {
    enum class State { OPEN, PREPARED, COMPLETE, REVIEW }
    data class Member(val username: String, val participantId: String, val slot: Int, val name: String,
                      val reward: Long = 0, val won: Boolean = false)
    data class Record(val key: String, val state: State, val members: List<Member>, val reason: String = "")
    data class CorruptRecord(val file: Path, val reason: String)
    data class Scan(val records: List<Record>, val corrupt: List<CorruptRecord>)

    init { Files.createDirectories(directory) }

    fun records(): List<Record> = Files.list(directory).use { files ->
        files.filter { it.fileName.toString().endsWith(".properties") }
            .sorted().map(::read).toList()
    }

    /** 恢复和诊断入口：单条坏文件不能遮蔽其它可处理记录。 */
    fun scan(): Scan {
        val records = mutableListOf<Record>()
        val corrupt = mutableListOf<CorruptRecord>()
        Files.list(directory).use { files ->
            files.filter { it.fileName.toString().endsWith(".properties") }
                .sorted()
                .forEach { file ->
                    try {
                        records += read(file)
                    } catch (error: Exception) {
                        corrupt += CorruptRecord(
                            file = file,
                            reason = error.message ?: error.javaClass.simpleName,
                        )
                    }
                }
        }
        return Scan(records, corrupt)
    }

    fun find(key: String): Record? {
        require(key.isNotBlank() && key.length <= 1024)
        val file = path(key)
        if (Files.notExists(file)) return null
        return read(file).also { require(it.key == key) { "结算记录键冲突" } }
    }

    fun put(record: Record) {
        require(record.key.isNotBlank() && record.key.length <= 1024)
        require(record.members.size <= 256 && record.members.map { it.username }.toSet().size == record.members.size)
        require(record.reason.length <= 1024)
        val destination = path(record.key)
        if (Files.exists(destination)) {
            val old = read(destination)
            require(old.key == record.key) { "结算记录键冲突" }
            if (old.state != State.OPEN) {
                require(
                    old == record || old.state == State.PREPARED && sameFacts(old, record) &&
                        record.state in setOf(State.PREPARED, State.COMPLETE, State.REVIEW),
                ) {
                    "结算记录已冻结，不能覆盖"
                }
            }
        }
        val props = Properties()
        props.setProperty("version", "1")
        props.setProperty("key", record.key)
        props.setProperty("state", record.state.name)
        props.setProperty("reason", record.reason)
        props.setProperty("count", record.members.size.toString())
        record.members.forEachIndexed { i, member ->
            require(member.username.isNotBlank() && member.username.length <= 256 && member.participantId.length <= 1024 &&
                member.name.length <= 1024 && member.slot >= 0 && member.reward >= 0)
            props.setProperty("$i.username", member.username)
            props.setProperty("$i.participant", member.participantId)
            props.setProperty("$i.slot", member.slot.toString())
            props.setProperty("$i.name", member.name)
            props.setProperty("$i.reward", member.reward.toString())
            props.setProperty("$i.won", member.won.toString())
        }
        val temporary = directory.resolve(".settlement-${UUID.randomUUID()}.tmp")
        try {
            val content = java.io.StringWriter().also { props.store(it, null) }.toString().toByteArray(StandardCharsets.UTF_8)
            require(content.size <= MAX_BYTES)
            FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            writeMove(temporary, destination)
        } finally { Files.deleteIfExists(temporary) }
    }

    private fun read(file: Path): Record {
        require(Files.size(file) <= MAX_BYTES) { "结算记录过大" }
        val p = Properties()
        Files.newBufferedReader(file, StandardCharsets.UTF_8).use { p.load(it) }
        fun value(key: String): String = requireNotNull(p.getProperty(key)) { "结算记录缺少 $key" }
        require(value("version") == "1")
        val key = value("key")
        require(path(key).fileName == file.fileName) { "结算记录文件名与键不符" }
        val count = value("count").toInt().also { require(it in 0..256) }
        val members = (0 until count).map { i ->
            Member(value("$i.username"), value("$i.participant"), value("$i.slot").toInt(),
                value("$i.name"), value("$i.reward").toLong(), value("$i.won").toBooleanStrict())
        }
        return Record(key, State.valueOf(value("state")), members, value("reason"))
    }

    private fun path(key: String): Path {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return directory.resolve("$hash.properties")
    }

    private fun sameFacts(left: Record, right: Record): Boolean =
        left.key == right.key && left.members == right.members

    private companion object { const val MAX_BYTES = 1024 * 1024 }
}
