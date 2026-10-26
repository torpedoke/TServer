package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Official115QueryBudgetTest {
    @Test fun `all scanned and extension categories have separate cumulative limits`() {
        val limits = Official115QueryLimits(scannedObjects = 1, memoryEntries = 1, tags = 1, actions = 1)
        for (charge in listOf<(Official115QueryBudget) -> Unit>({ it.scan() }, { it.memoryEntry() }, { it.tag() }, { it.action() })) {
            val budget = Official115QueryBudget(limits) { 0 }
            charge(budget)
            assertThrows(Official115QueryBudgetExceeded::class.java) { charge(budget) }
        }
    }

    @Test fun `text budget counts UTF8 and rejects large strings without encoding a copy`() {
        val budget = Official115QueryBudget(Official115QueryLimits(outputBytes = 4)) { 0 }
        budget.text("中")
        budget.text("a")
        assertThrows(Official115QueryBudgetExceeded::class.java) { budget.text("b") }
        val pair = Official115QueryBudget(Official115QueryLimits(outputBytes = 4)) { 0 }
        pair.text("\uD83D\uDE00")
        assertThrows(Official115QueryBudgetExceeded::class.java) { pair.text("a") }
        var clockReads = 0
        val tiny = Official115QueryBudget(Official115QueryLimits(outputBytes = 8)) { clockReads++; 0 }
        assertThrows(Official115QueryBudgetExceeded::class.java) { tiny.text("x".repeat(10000)) }
        assertEquals(2, clockReads)
    }

    @Test fun `cooperative deadline uses elapsed time including signed nanoTime wrap`() {
        var now = Long.MAX_VALUE - 10
        val budget = Official115QueryBudget(Official115QueryLimits(elapsedNanos = 30)) { now }
        now = Long.MIN_VALUE + 10
        budget.checkpoint()
        now += 11
        assertThrows(Official115QueryBudgetExceeded::class.java) { budget.checkpoint() }
    }
}
