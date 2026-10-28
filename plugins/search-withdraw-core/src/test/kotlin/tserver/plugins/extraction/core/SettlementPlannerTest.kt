package tserver.plugins.extraction.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.storage.RowExpectation
import tserver.api.storage.SqlValue

class SettlementPlannerTest {
    @Test
    fun `apply plan keeps version guards ledger and completion in one request`() {
        val snapshot = snapshot()
        val planned = assertInstanceOf(
            SettlementPlanResult.Ready::class.java,
            SettlementPlanner.planApply(snapshot, attemptNo = 3, pendingCap = 0),
        ).plan

        assertEquals(9, planned.request.steps.size)
        assertEquals("settlement.apply:5e5b43a279f09aca019d2fee1ec6a2a63615881a0b928ec0ea7bf7f5dde7d38e:3", planned.request.key.value)
        assertEquals(RowExpectation.Exactly(1), planned.request.steps[0].expect)
        assertTrue(planned.request.steps[0].command.sql.contains("UPDATE core_config"))
        assertTrue(planned.request.steps[1].command.sql.contains("version = ?"))
        assertEquals(SqlValue.Integer(12), planned.request.steps[1].command.bindings[3])
        assertTrue(planned.request.steps[2].command.sql.contains("INSERT INTO match_ledger"))
        assertEquals(SqlValue.Text("REWARD"), planned.request.steps[2].command.bindings[2])
        assertTrue(planned.request.steps[7].command.sql.contains("UPDATE settlements"))
        assertTrue(planned.request.steps[8].command.sql.contains("UPDATE settlement_attempts"))
        assertEquals(planned.request, CanonicalTransactionCodec.decode(planned.requestBytes))
        assertEquals(planned.requestFingerprint, CanonicalTransactionCodec.hostTransactionFingerprint(planned.request))
    }

    @Test
    fun `duplicate account requires review before any settlement request is built`() {
        val base = snapshot()
        val duplicate = base.copy(
            members = listOf(
                base.members[0],
                base.members[1].copy(fact = base.members[1].fact.copy(accountId = base.members[0].fact.accountId)),
            ),
        )

        val result = SettlementPlanner.planApply(duplicate, attemptNo = 1, pendingCap = 0)

        assertEquals(
            CoreErrorCode.REVIEW_REQUIRED,
            assertInstanceOf(SettlementPlanResult.Rejected::class.java, result).code,
        )
    }

    @Test
    fun `all rewards enter pending and never coins`() {
        val planned = assertInstanceOf(
            SettlementPlanResult.Ready::class.java,
            SettlementPlanner.planApply(snapshot(), attemptNo = 3, pendingCap = 0),
        ).plan
        val accountUpdate = planned.request.steps[1].command

        assertTrue(accountUpdate.sql.contains("pending = pending + ?"))
        assertFalse(Regex("(?i)\\bcoins\\s*=").containsMatchIn(accountUpdate.sql))
        assertEquals(SqlValue.Integer(20), accountUpdate.bindings.first())
    }

    @Test
    fun `frozen fact digest mismatch is rejected`() {
        val result = SettlementPlanner.planApply(
            snapshot().copy(factDigest = "0".repeat(64)),
            attemptNo = 1,
            pendingCap = 0,
        )

        assertEquals(
            CoreErrorCode.FACT_MISMATCH,
            assertInstanceOf(SettlementPlanResult.Rejected::class.java, result).code,
        )
    }

    @Test
    fun `prepare and apply requests are byte stable without wall clock bindings`() {
        val request = PrepareSettlementRequest("match-1", 2, facts())
        val first = SettlementPlanner.prepareRequest(request)
        val second = SettlementPlanner.prepareRequest(request)
        val firstApply = assertInstanceOf(
            SettlementPlanResult.Ready::class.java,
            SettlementPlanner.planApply(snapshot(), 3, 0),
        ).plan
        val secondApply = assertInstanceOf(
            SettlementPlanResult.Ready::class.java,
            SettlementPlanner.planApply(snapshot(), 3, 0),
        ).plan
        val attempt = SettlementPlanner.attemptInsertRequest(firstApply)

        assertEquals(first, second)
        assertEquals(4, first.steps.size)
        assertTrue(first.steps.first().command.sql.contains("UPDATE core_config"))
        assertEquals(SqlValue.Integer(2), first.steps.first().command.bindings.single())
        assertEquals(RowExpectation.Exactly(1), first.steps.first().expect)
        assertTrue(first.steps[1].command.sql.contains("INSERT INTO settlements"))
        assertArrayEquals(
            CanonicalTransactionCodec.encode(first),
            CanonicalTransactionCodec.encode(second),
        )
        assertArrayEquals(
            CanonicalTransactionCodec.encode(firstApply.request),
            CanonicalTransactionCodec.encode(secondApply.request),
        )
        assertArrayEquals(
            CanonicalTransactionCodec.encode(attempt),
            CanonicalTransactionCodec.encode(SettlementPlanner.attemptInsertRequest(secondApply)),
        )
        assertEquals(2, attempt.steps.size)
        assertTrue(attempt.steps.first().command.sql.contains("UPDATE settlements"))
        assertTrue(first.steps[1].command.sql.contains("unixepoch()"))
        assertTrue(firstApply.request.steps[1].command.sql.contains("unixepoch()"))
    }

    private fun snapshot(): SettlementSnapshot {
        val facts = facts()
        return SettlementSnapshot(
            matchKey = "match-1",
            state = "PREPARED",
            ruleVersion = 2,
            factDigest = SettlementFactCodec.digest("match-1", 2, facts),
            memberCount = 2,
            members = listOf(
                SettlementMemberSnapshot(facts[0], "alpha", 12),
                SettlementMemberSnapshot(facts[1], "beta", 8),
            ),
        )
    }

    private fun facts() = listOf(
        SettlementMemberFact("p-a", "account-a", 0, true, "mine-a", 20),
        SettlementMemberFact("p-b", "account-b", 1, false, "mine-b", 5),
    )
}
