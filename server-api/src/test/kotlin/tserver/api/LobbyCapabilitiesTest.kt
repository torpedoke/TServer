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
