package tserver.api

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LobbyCapabilitiesTest {
    @Test fun defaultMethodsAreExplicitlyUnsupportedAndDoNotRequireLegacyImplementersToChange() {
        val old = PluginLobbyAutomation.Unsupported
        val snapshot = AutomationSnapshot(MessageScope("s", "i", 1, RoomPhase.LOBBY), emptyList())
        assertEquals(LobbyPlanCode.UNSUPPORTED, (old.snapshot(snapshot) as LobbyStateResult.Rejected).reason)
        assertEquals(LobbyPlanCode.UNSUPPORTED, (old.submit(snapshot, "k", LobbyPlan(1, listOf(LobbyChange.AddAi))) as LobbyPlanSubmission.Rejected).reason)
        assertEquals(LobbyPlanCode.UNSUPPORTED, (old.operation(LobbyOperationId("missing")) as LobbyPlanLookup.Rejected).reason)
        assertEquals(LobbyPlanCode.UNSUPPORTED, (old.cancel(LobbyOperationId("missing")) as LobbyCancelResult.Rejected).reason)
    }

    @Test fun newRulesRetainNullUnknownAndFalseOrExplicitCapAreRealChanges() {
        val defaults = LobbySettingsState()
        assertNull(defaults.revealedMap); assertNull(defaults.roomLocked); assertNull(defaults.unitCap)
        val empty = LobbyChange.SettingsPatch()
        assertNull(empty.revealedMap); assertNull(empty.roomLocked); assertNull(empty.unitCap)
        for (patch in listOf(LobbyChange.SettingsPatch(revealedMap = false),
            LobbyChange.SettingsPatch(roomLocked = false), LobbyChange.SettingsPatch(unitCap = 1))) {
            assertNotEquals(empty, patch)
            assertNotEquals(LobbyPlan(1, listOf(empty)), LobbyPlan(1, listOf(patch)))
            assertEquals(patch, patch.copy())
        }
        assertEquals(LobbySettingsState(teamsLocked = false, roomLocked = true, capacity = 8, unitCap = 1000),
            defaults.copy(teamsLocked = false, roomLocked = true, capacity = 8, unitCap = 1000))
    }

    @Test fun policyRulesAndIntentsKeepOptionalNewFieldsWithoutInventingOldBackendDefaults() {
        val rules = tserver.api.policy.LobbyActionRules(false, false, true, 8)
        assertNull(rules.revealedMap); assertNull(rules.roomLocked); assertNull(rules.unitCap)
        val patch = tserver.api.policy.LobbyActionSettingsPatch()
        assertNull(patch.revealedMap); assertNull(patch.roomLocked); assertNull(patch.unitCap)
        assertNotEquals(patch, patch.copy(revealedMap = false))
        assertNotEquals(patch, patch.copy(roomLocked = false))
        assertNotEquals(patch, patch.copy(unitCap = 1))
        assertEquals(false, rules.copy(roomLocked = true).teamsLocked)
        assertEquals(8, rules.copy(unitCap = 500).capacity)
    }

    @Test fun planAndPerItemEffectsAreDetachedAndBounded() {
        val changes = mutableListOf<LobbyChange>(LobbyChange.AddAi)
        val plan = LobbyPlan(7, changes); changes.clear()
        assertEquals(listOf(LobbyChange.AddAi), plan.changes)
        assertEquals(plan, LobbyPlan(7, listOf(LobbyChange.AddAi)))
        assertNotEquals(plan, LobbyPlan(8, listOf(LobbyChange.AddAi)))
        assertThrows(UnsupportedOperationException::class.java) { (plan.changes as MutableList<*>).clear() }
        assertThrows(IllegalArgumentException::class.java) { LobbyPlan(1, emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { LobbyPlan(1, List(33) { LobbyChange.AddAi }) }
        val refs = mutableListOf(LobbyMemberRef("ai", 44, 3))
        val result = LobbyChangeResult(0, LobbyChangeStatus.CONFIRMED, "LOBBY_EFFECT_OBSERVED", refs)
        refs.clear(); assertEquals(1, result.affectedMembers.size)
        assertThrows(UnsupportedOperationException::class.java) { (result.affectedMembers as MutableList<*>).clear() }
    }
}
