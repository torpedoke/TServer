package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tserver.game.*

class AdminLobbySettingsTest {
    @Test
    fun allSupportedSettingsTranslateToTypedPatchesIncludingNewRuleFields() {
        val cases = listOf(
            "credits default" to LobbySettingsPatch(startingCredits = StartingCredits.Default),
            "credits 8" to LobbySettingsPatch(startingCredits = StartingCredits.Preset(8)),
            "credits 200000" to LobbySettingsPatch(startingCredits = StartingCredits.Preset(8)),
            "credits 4000" to LobbySettingsPatch(startingCredits = StartingCredits.Preset(0)),
            "income 2.5" to LobbySettingsPatch(incomeMultiplier = 2.5f),
            "fog los" to LobbySettingsPatch(fog = FogMode.LINE_OF_SIGHT),
            "fog off" to LobbySettingsPatch(fog = FogMode.NONE),
            "ai hard" to LobbySettingsPatch(aiDifficulty = AiDifficulty.HARD),
            "ai -2" to LobbySettingsPatch(aiDifficulty = AiDifficulty.VERY_EASY),
            "startingunits 1" to LobbySettingsPatch(startingUnits = StartingUnitsId("1")),
            "startingunits \"mod army\"" to LobbySettingsPatch(startingUnits = StartingUnitsId("mod army")),
            "nukes false" to LobbySettingsPatch(noNukes = true),
            "nukes true" to LobbySettingsPatch(noNukes = false),
            "sharedcontrol true" to LobbySettingsPatch(sharedControl = true),
            "teamlock on" to LobbySettingsPatch(teamsLocked = true),
            "fixedteams true" to LobbySettingsPatch(fixedTeams = true),
            "spectators off" to LobbySettingsPatch(allowSpectators = false),
            "revealedmap true" to LobbySettingsPatch(revealedMap = true),
            "roomlock yes" to LobbySettingsPatch(roomLocked = true),
            "unitcap 1" to LobbySettingsPatch(unitCap = 1),
            "unit_cap 1000000" to LobbySettingsPatch(unitCap = 1_000_000),
        )
        for ((argument, patch) in cases) AdminCommandFixture().use { f ->
            val response = f.execute("settings set " + argument)
            assertEquals(CommandStatus.SUCCESS, response.status, argument + ":" + response.text)
            assertEquals(LobbyAction.UpdateSettings(patch), f.calls.single().action, argument)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["credits 3000", "credits -1", "credits 9", "credits 2147483648",
        "income 0", "income -1", "income NaN", "income Infinity", "income 1e99", "income 1e-99",
        "fog mist", "ai 4", "ai -3", "startingunits 99", "nukes maybe", "sharedcontrol maybe",
        "revealedmap maybe", "roomlock maybe", "unitcap 0", "unitcap -1", "unitcap 1000001",
        "unitcap 2147483648", "income 2 extra"])
    fun invalidSettingsNeverPartiallyWrite(argument: String) {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute("settings set " + argument).status, argument)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun listShowsIndependentRawRulesAndUnknownWithoutInventingDefaults() {
        AdminCommandFixture().use { f ->
            f.rules = LobbyRulesObservation(false, true, 10, true, false, 750)
            val third = f.execute("settings list 3")
            assertEquals(CommandStatus.SUCCESS, third.status)
            assertTrue(third.text.contains("revealedmap=true"), third.text)
            assertTrue(third.text.contains("roomlock=false"), third.text)
            assertTrue(third.text.contains("unitcap=750"), third.text)
            assertTrue(third.text.contains("capacity=10"), third.text)
            assertTrue(third.text.contains("settings reset"), third.text)
            f.settings = null
            f.rules = null
            f.teamsLocked = null
            val first = f.execute("settings list")
            assertTrue(first.text.contains("credits=未知"), first.text)
            assertTrue(first.text.contains("income=未知"), first.text)
            val unknown = f.execute("settings list 3")
            assertTrue(unknown.text.contains("revealedmap=未知"), unknown.text)
            assertTrue(unknown.text.contains("unitcap=未知"), unknown.text)
            assertFalse(unknown.text.contains("capacity=10"))
            assertEquals(CommandStatus.INVALID_ARGUMENT, f.execute("settings list 4").status)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun startingUnitsRequiresCurrentCompleteCatalogInsteadOfGuessingAnEngineInteger() {
        for (mode in listOf("absent", "incomplete", "old")) AdminCommandFixture().use { f ->
            f.game.catalog = when (mode) {
                "absent" -> null
                "incomplete" -> f.game.catalog!!.copy(startingUnitsAvailable = false)
                else -> f.game.catalog!!.copy(generation = MatchGeneration(77))
            }
            val response = f.execute("settings set startingunits 1")
            assertEquals(CommandStatus.FAILED, response.status, mode + ":" + response.text)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun nativeFixedTeamsIsNotSilentlyTurnedOffForManualAssignment() {
        AdminCommandFixture().use { f ->
            f.rules = f.rules!!.copy(fixedTeams = true)
            val response = f.execute("player team #2 3")
            assertNotEquals(CommandStatus.SUCCESS, response.status)
            assertTrue(response.text.contains("teammode off"), response.text)
            assertTrue(f.calls.isEmpty())
        }
    }

    @Test
    fun queuedSettingsStillFailWithConcreteRebuildCodeAfterStartFailure() {
        AdminCommandFixture().use { f ->
            assertEquals(CommandStatus.ACCEPTED, f.commands.dispatcher.submit("settings set unitcap 800", f.invocation()).status)
            f.startAttempt = MatchStartAttempt(1, f.game.generation, MatchStartState.FAILED,
                "坏地图.tmx", OperationFailureCode.START_FAILED_REBUILD_REQUIRED, "地图加载失败")
            f.commands.dispatcher.drain()
            assertEquals(CommandStatus.FAILED, f.replies.single().status)
            assertTrue(f.replies.single().text.contains("START_FAILED_REBUILD_REQUIRED"), f.replies.single().text)
            assertTrue(f.calls.isEmpty())
        }
    }
}
