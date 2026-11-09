package tserver.game

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class UnitActionSelectorTest {
    @Test fun acceptsNativeIdsAndNamedSelectors() {
        for (id in listOf("csw3", "c撤离233666", "_0", "tank_12", "模组单位_8")) {
            assertTrue(UnitActionSelector.validId(id), id)
            assertTrue(UnitActionSelector.validQualified("actiontor/" + id), id)
        }
        assertTrue(UnitActionSelector.valid("action:撤离233666"))
        assertTrue(UnitActionSelector.validQualified("actiontor/action:撤离233666"))
        assertTrue(UnitActionSelector.matches("action:撤离233666", "_0", "撤离233666"))
        assertTrue(UnitActionSelector.matches("action:DEPLOY", "_2", "deploy"))
        assertFalse(UnitActionSelector.matches("_0", "_1", "撤离233666"))
        assertFalse(UnitActionSelector.matches("action:撤离233666", "_0", "other"))
        assertFalse(UnitActionSelector.matches("action:撤离233666", "_0", null))
    }

    @Test fun rejectsWildcardsAndMalformedSelectors() {
        for (value in listOf("", "c", "lab0001", "_", "_x", "_0\n", "c a", "action:", "action: name", "action:name ", "action:*", "action:a/b", "action:a,b", "action:[x]", "c".repeat(130))) {
            assertFalse(UnitActionSelector.valid(value), value)
        }
        for (value in listOf("../cfoo", "/_0", "unit/", "unit/_0/other", "unit/*")) {
            assertFalse(UnitActionSelector.validQualified(value), value)
        }
    }
}
