package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.plugins.extraction.room.SettlementJournal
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
}
