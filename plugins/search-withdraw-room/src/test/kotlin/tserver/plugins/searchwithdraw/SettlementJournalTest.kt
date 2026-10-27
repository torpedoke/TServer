package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.plugins.extraction.room.SettlementJournal
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

class SettlementJournalTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `prepared diagnostics may change but frozen settlement facts may not`() {
        val journal = SettlementJournal(directory)
        val prepared = SettlementJournal.Record(
            key = "match-frozen",
            state = SettlementJournal.State.PREPARED,
            members = listOf(
                SettlementJournal.Member("tester", "participant-1", 1, "Tester", 5, true),
            ),
        )
        journal.put(prepared)
        journal.put(prepared.copy(reason = "待结算达到配置上限"))
        assertEquals("待结算达到配置上限", journal.find(prepared.key)?.reason)

        assertThrows(IllegalArgumentException::class.java) {
            journal.put(prepared.copy(
                members = listOf(prepared.members.single().copy(reward = 6)),
                reason = "篡改奖励",
            ))
        }
        assertThrows(IllegalArgumentException::class.java) {
            journal.put(prepared.copy(
                state = SettlementJournal.State.COMPLETE,
                members = listOf(prepared.members.single().copy(won = false)),
            ))
        }
        assertThrows(IllegalArgumentException::class.java) {
            journal.put(prepared.copy(
                state = SettlementJournal.State.REVIEW,
                members = listOf(prepared.members.single().copy(username = "other")),
                reason = "停用",
            ))
        }
        assertEquals(5, journal.find(prepared.key)?.members?.single()?.reward)
    }

    @Test
    fun `prepared may complete or review without changing frozen facts`() {
        val completeJournal = SettlementJournal(directory.resolve("complete"))
        val prepared = SettlementJournal.Record(
            "match-complete",
            SettlementJournal.State.PREPARED,
            listOf(SettlementJournal.Member("tester", "p1", 1, "Tester", 2, true)),
        )
        completeJournal.put(prepared)
        completeJournal.put(prepared.copy(state = SettlementJournal.State.COMPLETE, reason = ""))
        assertEquals(SettlementJournal.State.COMPLETE, completeJournal.find(prepared.key)?.state)

        val reviewJournal = SettlementJournal(directory.resolve("review"))
        reviewJournal.put(prepared.copy(key = "match-review"))
        reviewJournal.put(prepared.copy(
            key = "match-review",
            state = SettlementJournal.State.REVIEW,
            reason = "人工核对",
        ))
        assertEquals(
            SettlementJournal.State.REVIEW,
            reviewJournal.find("match-review")?.state,
        )
    }

    @Test
    fun `completed settlement moves to archive and remains findable`() {
        val journal = SettlementJournal(directory)
        val prepared = SettlementJournal.Record(
            "match-archive",
            SettlementJournal.State.PREPARED,
            listOf(SettlementJournal.Member("tester", "p1", 1, "Tester", 2, true)),
        )
        journal.put(prepared)
        journal.put(prepared.copy(state = SettlementJournal.State.COMPLETE, reason = ""))

        assertTrue(journal.scan().records.isEmpty(), "启动恢复不应扫描 COMPLETE 归档")
        assertTrue(journal.records().single().state == SettlementJournal.State.COMPLETE)
        assertEquals(SettlementJournal.State.COMPLETE, journal.find(prepared.key)?.state)
        val activeFiles = Files.list(directory).use { files ->
            files.filter { it.fileName.toString().endsWith(".properties") }.count()
        }
        assertEquals(0L, activeFiles)
    }

    @Test
    fun `failed archive move keeps completed record active and retries on startup`() {
        val journal = SettlementJournal(
            directory.resolve("failed"),
            archiveMove = { _, _ -> throw IOException("injected") },
        )
        val prepared = SettlementJournal.Record(
            "match-retry-archive",
            SettlementJournal.State.PREPARED,
            listOf(SettlementJournal.Member("tester", "p1", 1, "Tester", 2, true)),
        )
        journal.put(prepared)
        journal.put(prepared.copy(state = SettlementJournal.State.COMPLETE, reason = ""))
        assertEquals(SettlementJournal.State.COMPLETE, journal.scan().records.single().state)
        assertEquals(1, journal.archiveIssues().size)
        assertTrue("injected" in requireNotNull(journal.archiveIssues().singleOrNull()).reason)

        val reopened = SettlementJournal(directory.resolve("failed"))
        assertEquals(1, reopened.archiveCompleted())
        assertTrue(reopened.scan().records.isEmpty())
        assertTrue(reopened.archiveIssues().isEmpty())
        assertEquals(SettlementJournal.State.COMPLETE, reopened.find(prepared.key)?.state)
    }

    @Test
    fun `corrupt archived record does not affect active scan and is reported by bounded inspection`() {
        val journal = SettlementJournal(directory)
        val prepared = SettlementJournal.Record(
            "match-valid-archive",
            SettlementJournal.State.PREPARED,
            listOf(SettlementJournal.Member("tester", "p1", 1, "Tester", 2, true)),
        )
        journal.put(prepared)
        journal.put(prepared.copy(state = SettlementJournal.State.COMPLETE, reason = ""))
        val corrupt = directory.resolve("archive").resolve("zz").resolve("corrupt.properties")
        Files.createDirectories(corrupt.parent)
        Files.writeString(corrupt, "version=1\n", Charsets.UTF_8)

        assertTrue(journal.scan().records.isEmpty())
        assertTrue(journal.scan().corrupt.isEmpty())
        val inspection = journal.inspectArchive(20)
        assertEquals(2, inspection.sampled)
        assertEquals(1, inspection.corrupt.size)
        assertEquals("corrupt.properties", inspection.corrupt.single().file.fileName.toString())
    }
}
