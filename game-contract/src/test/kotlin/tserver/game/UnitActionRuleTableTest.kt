package tserver.game

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class UnitActionRuleTableTest {
    @Test fun serverAuthorizationAndClientDenialRemainIndependent() {
        val table = UnitActionRuleTable.compile(setOf("pad/action:deploy"), setOf("pad/action:withdraw"))
        assertTrue(table.serverAllows("pad", "_0", "DEPLOY"))
        assertFalse(table.clientDenies("pad", "_0", "deploy"))
        assertFalse(table.serverAllows("pad", "_1", "withdraw"))
        assertTrue(table.clientDenies("pad", "_1", "withdraw"))
        assertFalse(table.clientDenies("other", "_1", "withdraw"))
        assertTrue(table.hasClientRestrictions)
    }

    @Test fun namesAndGeneratedIdsAreTypeLocalButLegacyExplicitIdsStayGlobal() {
        val table = UnitActionRuleTable.compile(emptySet(), setOf("pad/action:deploy", "pad/_2", "helper/csw3"))
        assertTrue(table.clientDenies("pad", "_0", "DEPLOY"))
        assertFalse(table.clientDenies("other", "_0", "DEPLOY"))
        assertTrue(table.clientDenies("pad", "_2", null))
        assertFalse(table.clientDenies("other", "_2", null))
        assertTrue(table.clientDenies("other", "csw3", null))
        assertEquals(UnitActionClientScope.LEGACY_GLOBAL_ID, table.rules.single { it.actionSelector == "csw3" }.clientScope)
    }

    @Test fun tableCopiesInputsMergesCaseEquivalentNamesAndCannotBeEdited() {
        val allow = linkedSetOf("pad/action:DEPLOY")
        val deny = linkedSetOf("pad/action:deploy")
        val table = UnitActionRuleTable.compile(allow, deny)
        allow.clear(); deny.clear()
        assertEquals(1, table.rules.size)
        assertTrue(table.rules.single().serverAllowed)
        assertTrue(table.rules.single().clientDenied)
        assertThrows(UnsupportedOperationException::class.java) { (table.rules as MutableList).clear() }
        assertTrue(table.serverAllows("pad", "_4", "deploy"))
        assertEquals(1L, table.revision)
        val empty = UnitActionRuleTable.compile(emptySet(), emptySet())
        assertFalse(empty.hasClientRestrictions)
        assertFalse(empty.serverAllows("pad", "_4", "deploy"))
    }

    @Test fun invalidOrOverlargeTablesAreRejectedInsteadOfBecomingEmpty() {
        assertThrows(IllegalArgumentException::class.java) { UnitActionRuleTable.compile(setOf("pad/*"), emptySet()) }
        assertThrows(IllegalArgumentException::class.java) { UnitActionRuleTable.compile(emptySet(), emptySet(), 0) }
        val huge = (0..UnitActionRuleTable.MAX_RULES).map { "pad/action:n" + it }.toSet()
        assertThrows(IllegalArgumentException::class.java) { UnitActionRuleTable.compile(huge, emptySet()) }
    }
}
