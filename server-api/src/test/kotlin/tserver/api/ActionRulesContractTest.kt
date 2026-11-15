package tserver.api

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.gameplay.*

class ActionRulesContractTest {
    @Test fun snapshotIsDetachedAndHasNoRuleWriter() {
        val rules = arrayListOf(UnitActionRule("pad", "action:deploy", true, true, UnitActionClientScope.UNIT_TYPE))
        val snapshot = UnitActionRulesSnapshot(GameplayContext("session", 1, 0), 1, rules, 2, 3)
        rules.clear()
        assertEquals(1, snapshot.rules.size)
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.rules as MutableList).clear() }
        assertFalse(PluginGameplay::class.java.methods.any { it.name in setOf("setActionRules", "updateActionRules", "registerActionRule") })
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.UNSUPPORTED), PluginGameplay.Unsupported.readActionRules())
    }

    @Test fun invalidSnapshotMetadataIsRejected() {
        val context = GameplayContext("session", 0, 0)
        assertThrows(IllegalArgumentException::class.java) { UnitActionRulesSnapshot(context, 0, emptyList(), 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { UnitActionRulesSnapshot(context, 1, emptyList(), -1, 0) }
    }
}
