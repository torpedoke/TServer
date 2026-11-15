package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import tserver.game.*
import tserver.room.*

class LobbyActionProjectionTest {
    private val generation = MatchGeneration(2)
    private val scope = MessageScope("session", "instance", 2, RoomPhase.LOBBY)
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    private val one = PlayerId("one")
    private val two = PlayerId("two")
    private fun expected() = LobbyWritePrecondition(SessionId("session"), "instance", generation, one,
        listOf(LobbyMemberPrecondition(one, generation, 10, 0, true, true, false, false, LobbyTeam.Fixed(1)),
            LobbyMemberPrecondition(two, generation, 11, 1, true, true, false, false, LobbyTeam.Fixed(2))),
        LobbySettings(LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("map")), AiDifficulty.EASY,
            StartingUnitsId("custom-units"), FogMode.BASIC, StartingCredits.Default, 1f, false, false),
        false, LobbyRulesObservation(false, true, 8))

    @Test fun argumentsPreserveContractBoundsWithoutImportingOfficialNumericIds() {
        for (units in listOf("custom-units", "256", "+1"))
            assertTrue(LobbyActionArguments.valid(LobbyAction.UpdateSettings(LobbySettingsPatch(startingUnits = StartingUnitsId(units)))))
        for (index in listOf(0, 8)) assertTrue(LobbyActionArguments.valid(LobbyAction.UpdateSettings(LobbySettingsPatch(startingCredits = StartingCredits.Preset(index)))))
        for (patch in listOf(LobbySettingsPatch(), LobbySettingsPatch(startingUnits = StartingUnitsId(" ")),
            LobbySettingsPatch(startingCredits = StartingCredits.Preset(9)), LobbySettingsPatch(incomeMultiplier = Float.NaN),
            LobbySettingsPatch(incomeMultiplier = 0f), LobbySettingsPatch(unitCap = 0), LobbySettingsPatch(unitCap = 1_000_001)))
            assertFalse(LobbyActionArguments.valid(LobbyAction.UpdateSettings(patch)))
        assertTrue(LobbyActionArguments.valid(LobbyAction.UpdateSettings(LobbySettingsPatch(noNukes = false))))
        assertTrue(LobbyActionArguments.valid(LobbyAction.MovePlayer(one, LobbyPosition.Slot(0), LobbyTeam.Fixed(99), 0, expectedJoinSequence = 0)))
        assertFalse(LobbyActionArguments.valid(LobbyAction.MovePlayer(one, LobbyPosition.Slot(-1))))
        assertFalse(LobbyActionArguments.valid(LobbyAction.SetTeam(one, LobbyTeam.Fixed(100))))
    }

    @Test fun intentRetainsDestinationOccupantIncarnationsAndSelfServiceFlags() {
        val move = LobbyAction.MovePlayer(one, LobbyPosition.Slot(1), LobbyTeam.Fixed(3), expectedSlot = 0,
            allowSwap = true, expectedJoinSequence = 10, selfService = true)
        assertEquals(LobbyActionIntent.MovePlayer(LobbyActionMemberRef("one", 10, 0), LobbyActionPosition.Slot(1),
            LobbyActionTeam.Fixed(3), true, LobbyActionMemberRef("two", 11, 1), 0, 10, true),
            LobbyActionProjection.intent(move, expected()))
        val patch = LobbyActionProjection.intent(LobbyAction.UpdateSettings(LobbySettingsPatch(
            noNukes = false, sharedControl = false, teamsLocked = false, unitCap = 1)), expected()) as LobbyActionIntent.UpdateSettings
        assertEquals(false, patch.patch.noNukes)
        assertNull(patch.patch.map)
        assertEquals(1, patch.patch.unitCap)
        assertEquals(LobbyActionIntent.RemoveAi(LobbyActionMemberRef("two", 11, 1)),
            LobbyActionProjection.intent(LobbyAction.RemoveAi(LobbyMemberReference(two, 11, 1)), expected()))
    }

    @Test fun preparedFactsUseOnlySuppliedRevisionAndPreserveSourceAndUnknownOptionalRules() {
        val e = expected()
        val prepared = requireNotNull(LobbyActionProjection.prepare(e, LobbyActionSource.PLAYER, RoomActor.Player(one), null))
        val intent = LobbyActionProjection.intent(LobbyAction.SetTeam(one, LobbyTeam.Auto), e)
        val facts = prepared.facts(room, scope, 42, 7, intent)
        assertEquals(42, facts.revision)
        assertEquals(7, facts.configurationRevision)
        assertEquals(LobbyActionActor.Player(LobbyActionMemberRef("one", 10, 0)), facts.actor)
        assertEquals(LobbyActionSource.PLAYER, facts.source)
        assertNull(facts.rules.unitCap)
        assertEquals(tserver.api.LobbyStartingCredits.Default, facts.settings.startingCredits)
        assertThrows(UnsupportedOperationException::class.java) { (facts.roster as MutableList<*>).clear() }
        assertEquals(LobbyActionActor.Plugin("plugin"), requireNotNull(LobbyActionProjection.prepare(e,
            LobbyActionSource.PLUGIN, RoomActor.Server, "plugin")).facts(room, scope, 1, 1, intent).actor)
        assertNull(LobbyActionProjection.prepare(e, LobbyActionSource.PLAYER, RoomActor.Server, null))
        assertEquals(e, expected(), "Projection must not mutate supplied facts")
    }

    @Test fun incompleteFactsNeverFabricateDefaults() {
        val e = expected()
        val incomplete = LobbyWritePrecondition(e.sessionId, e.instanceId, e.generation, e.controller,
            e.members, e.settings, e.teamsLocked, null)
        assertNull(LobbyActionProjection.prepare(incomplete, LobbyActionSource.TRUSTED_HOST, RoomActor.Server, null))
    }
}
