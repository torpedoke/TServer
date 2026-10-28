package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.plugins.extraction.shared.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.io.IOException
import java.security.MessageDigest

class AccountStateIntegrityTest {
    @TempDir lateinit var root: Path

    @Test
    fun `existing empty whitespace header only and whole line truncations fail closed`() {
        val fixture = fixture("truncations")
        val text = Files.readString(fixture.file)
        val lines = text.lines()
        val broken = listOf(
            byteArrayOf(), " \r\n\t".toByteArray(), (lines.first() + "\n").toByteArray(),
            lines.take(2).joinToString("\n", postfix = "\n").toByteArray(),
            text.substringBeforeLast("\n").substringBeforeLast("\n").toByteArray(),
        )
        broken.forEach { bytes -> assertRejectedWithoutOverwriting(fixture, bytes) }
    }

    @Test
    fun `removed account blank account duplicate account and changed amount fail integrity checks`() {
        val fixture = fixture("rows")
        val lines = Files.readAllLines(fixture.file)
        val original = lines.joinToString("\n", postfix = "\n")
        val changed = lines.toMutableList()
        val fields = changed[1].split('\t').toMutableList()
        fields[4] = "999"
        changed[1] = fields.joinToString("\t")
        for (text in listOf(
            lines.filterIndexed { index, _ -> index != 1 }.joinToString("\n", postfix = "\n"),
            lines.toMutableList().apply { set(1, "") }.joinToString("\n", postfix = "\n"),
            lines.toMutableList().apply { add(1, lines[1]) }.joinToString("\n", postfix = "\n"),
            changed.joinToString("\n", postfix = "\n"),
            original.replace("\n", "\r\n"),
        )) assertRejectedWithoutOverwriting(fixture, text.toByteArray(UTF_8))
    }

    @Test
    fun `checksum trailer binds count byte length and digest and rejects trailing data`() {
        val fixture = fixture("trailer")
        val text = Files.readString(fixture.file)
        assertTrue(text.startsWith("TSW6\n"))
        val lines = text.trimEnd('\n').lines()
        val fields = lines.last().split('\t')
        assertEquals(4, fields.size)
        assertEquals("END", fields[0])
        assertEquals("2", fields[1])
        val payload = (lines.dropLast(1).joinToString("\n") + "\n").toByteArray(UTF_8)
        assertEquals(payload.size.toString(), fields[2])
        val expectedDigest = MessageDigest.getInstance("SHA-256").digest(
            payload + fields.take(3).joinToString("\t").toByteArray(UTF_8),
        ).joinToString("") { "%02x".format(it) }
        assertEquals(expectedDigest, fields[3])
        for (index in 1..3) {
            val tampered = fields.toMutableList()
            tampered[index] = when (index) { 1 -> "1"; 2 -> "0"; else -> "0".repeat(64) }
            val corrupted = (lines.dropLast(1) + tampered.joinToString("\t")).joinToString("\n", postfix = "\n")
            assertRejectedWithoutOverwriting(fixture, corrupted.toByteArray(UTF_8))
        }
        assertRejectedWithoutOverwriting(fixture, (text + "extra\n").toByteArray(UTF_8))
        // 插入前导空行不能让 TSW6 降级到旧格式解析、跳过尾部校验。
        assertRejectedWithoutOverwriting(fixture, ("\n" + text).toByteArray(UTF_8))
        assertRejectedWithoutOverwriting(fixture, ("\n" + lines.dropLast(1).joinToString("\n", postfix = "\n")).toByteArray(UTF_8))
    }

    @Test
    fun `malformed UTF8 fails before an account write`() {
        val fixture = fixture("utf8")
        val invalid = Files.readAllBytes(fixture.file).apply { this[7] = 0xff.toByte() }
        assertRejectedWithoutOverwriting(fixture, invalid)
    }

    @Test
    fun `read rejects oversized input without overwriting it`() {
        val fixture = fixture("large")
        FileChannel.open(fixture.file, WRITE).use { channel ->
            channel.position(16L * 1024 * 1024)
            channel.write(ByteBuffer.wrap(byteArrayOf(1)))
        }
        val before = Files.readAllBytes(fixture.file)
        assertRejectedWithoutOverwriting(fixture, before)
    }

    @Test
    fun `valid empty version six state is distinct from a damaged empty file`() {
        val data = root.resolve("empty/tserver-search-withdraw")
        val store = AccountStore(data, config())
        assertNull(store.setSpend("missing", 0))
        val file = ExtractionConfig.sharedDirectory(data).resolve("accounts.state")
        assertTrue(Files.readString(file).startsWith("TSW6\nEND\t0\t"))
        assertNull(AccountStore(data, config()).account("missing"))
        assertNotNull(AccountStore(data, config()).ensurePlayer("uuid-first", "First"))
    }

    @Test
    fun `TSW5 migration preserves full ledger and backs up exact original bytes`() {
        val fixture = fixture("legacy5")
        fixture.store.recordWinAndAward("alpha", "match-old", won = true, reward = 4)
        val rows = Files.readAllLines(fixture.file).filter { it.split('\t').size == 23 }
        val original = (listOf("", "TSW5", " \t", rows[0], "", rows[1], ""))
            .joinToString("\r\n", postfix = "\r\n").toByteArray(UTF_8)
        Files.write(fixture.file, original)
        val restored = AccountStore(fixture.data, config())
        assertEquals(4L, restored.account("alpha")?.pending)
        val replay = assertInstanceOf(MatchOutcomeResult.Applied::class.java,
            restored.recordWinAndAward("alpha", "match-old", won = true, reward = 4))
        assertFalse(replay.winRecorded)
        assertFalse(replay.awardRecorded)
        assertEquals(0L, replay.awardedAmount)
        assertEquals(4L, replay.account.pending)
        assertEquals(1, restored.account("alpha")?.winsInRank)
        assertTrue(Files.readString(fixture.file).startsWith("TSW6\n"))
        val backups = Files.list(fixture.file.parent.resolve("backups")).use { it.toList() }
        assertEquals(1, backups.size)
        assertArrayEquals(original, Files.readAllBytes(backups.single()))
        restored.ensurePlayer("uuid-new", "New")
        assertEquals(1L, Files.list(fixture.file.parent.resolve("backups")).use { it.count() })
    }

    @Test
    fun `invalid legacy records are rejected rather than normalized or partially migrated`() {
        val fixture = fixture("legacy-broken")
        val rows = Files.readAllLines(fixture.file).filter { it.split('\t').size == 23 }
        val negative = rows[0].split('\t').toMutableList().apply { set(4, "-1") }.joinToString("\t")
        val duplicateName = rows[1].split('\t').toMutableList().apply { set(1, rows[0].split('\t')[1]) }.joinToString("\t")
        for (text in listOf(
            "TSW5\n", "\n \t\nTSW5\n\n \t\n",
            "TSW5\n$negative\n${rows[1]}\n", "TSW5\n${rows[0]}\n$duplicateName\n",
        )) assertRejectedWithoutOverwriting(fixture, text.toByteArray(UTF_8))
    }

    @Test
    fun `failed backup prevents legacy state from being replaced`() {
        val fixture = fixture("backup-failure")
        val rows = Files.readAllLines(fixture.file).filter { it.split('\t').size == 23 }
        val original = (listOf("TSW5") + rows).joinToString("\n", postfix = "\n").toByteArray(UTF_8)
        Files.write(fixture.file, original)
        Files.writeString(fixture.file.parent.resolve("backups"), "not a directory")
        assertThrows(Exception::class.java) { AccountStore(fixture.data, config()).ensurePlayer("uuid-new", "New") }
        assertArrayEquals(original, Files.readAllBytes(fixture.file))
    }

    @Test
    fun `failed upgrade commit preserves legacy file and retries using the same durable backup`() {
        val fixture = fixture("commit-failure")
        val rows = Files.readAllLines(fixture.file).filter { it.split('\t').size == 23 }
        val original = (listOf("TSW5") + rows).joinToString("\n", postfix = "\n").toByteArray(UTF_8)
        Files.write(fixture.file, original)
        val failing = AccountStore(fixture.data, config(), atomicMove = { source, target ->
            if (target == fixture.file) throw IOException("injected account replacement failure")
            Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
        })
        assertThrows(IOException::class.java) { failing.ensurePlayer("uuid-new", "New") }
        assertArrayEquals(original, Files.readAllBytes(fixture.file))
        val backups = Files.list(fixture.file.parent.resolve("backups")).use { it.toList() }
        assertEquals(1, backups.size)
        assertArrayEquals(original, Files.readAllBytes(backups.single()))
        val recovered = AccountStore(fixture.data, config())
        assertNull(recovered.account("new"))
        assertNotNull(recovered.ensurePlayer("uuid-new", "New"))
        assertEquals(1L, Files.list(fixture.file.parent.resolve("backups")).use { it.count() })
        assertTrue(Files.readString(fixture.file).startsWith("TSW6\n"))
    }

    @Test
    fun `within size limit pathological separators fail without unbounded record parsing`() {
        val fixture = fixture("separators")
        val row = Files.readAllLines(fixture.file)[1].split('\t').toMutableList()
        val excessiveLedger = row.toMutableList().apply { set(22, ",".repeat(2_000_000)) }.joinToString("\t")
        for (text in listOf(
            "TSW6\n" + "\n".repeat(2_000_000) + "END\t0\t0\tbad\n",
            "TSW6\nEND" + "\t".repeat(2_000_000) + "\n",
            "TSW5\n" + "\t".repeat(2_000_000) + "\n",
            "TSW5\n$excessiveLedger\n",
        )) assertRejectedWithoutOverwriting(fixture, text.toByteArray(UTF_8))
    }

    private data class Fixture(val data: Path, val file: Path, val store: AccountStore)
    private fun fixture(name: String): Fixture {
        val data = root.resolve(name).resolve("tserver-search-withdraw")
        val store = AccountStore(data, config())
        store.ensurePlayer("uuid-alpha", "Alpha")
        store.ensurePlayer("uuid-beta", "Beta")
        return Fixture(data, ExtractionConfig.sharedDirectory(data).resolve("accounts.state"), store)
    }
    private fun assertRejectedWithoutOverwriting(fixture: Fixture, bytes: ByteArray) {
        Files.write(fixture.file, bytes)
        val reopened = AccountStore(fixture.data, config())
        assertThrows(Exception::class.java) { reopened.account("alpha") }
        assertThrows(Exception::class.java) { reopened.ensurePlayer("uuid-new", "New") }
        assertArrayEquals(bytes, Files.readAllBytes(fixture.file))
    }
    private fun config() = ExtractionConfig(
        startingCoins = 10, maxSpend = 10, mineRewardCoins = 1, defaultSpend = 0,
        extractorTypes = setOf("extractorT1"), deployTypeKey = "swDeployHelper", actionPrefix = "csw",
        bindingCodeMinutes = 10, sessionMinutes = 60, maxAccounts = 100, passwordIterations = 1000,
    )
}
