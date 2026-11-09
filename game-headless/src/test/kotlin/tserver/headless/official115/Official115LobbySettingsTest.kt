package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tserver.game.AiDifficulty
import tserver.game.FogMode
import tserver.game.LobbySettingsPatch
import tserver.game.StartingCredits
import tserver.game.StartingUnitsId

class Official115LobbySettingsTest {
    @org.junit.jupiter.api.Test
    fun fixedTeamsAndSpectatorsMapToDistinctNativeRuleFields() {
        org.junit.jupiter.api.Assertions.assertEquals(mapOf("fixed_ally_teams" to "true", "allow_spectators" to "false"),
            Official115LobbySettings.validatedRules(tserver.game.LobbySettingsPatch(fixedTeams = true, allowSpectators = false)))
        org.junit.jupiter.api.Assertions.assertEquals(tserver.game.LobbySettingsPatch(allowSpectators = true),
            Official115LobbySettings.patch("spectators", "true"))
    }

    @Test
    fun `credits arrive as a dollar amount and become the vanilla preset ladder`() {
        assertEquals(8, Official115LobbySettings.creditsPreset("200000"))
        assertEquals(0, Official115LobbySettings.creditsPreset("4000"))
        assertEquals(4, Official115LobbySettings.creditsPreset("$5000"))
        assertEquals(0, Official115LobbySettings.creditsPreset("0"))
        assertNull(Official115LobbySettings.creditsPreset("777"))
        assertNull(Official115LobbySettings.creditsPreset("abc"))
    }

    @Test
    fun `nukes command is inverted into no nukes`() {
        // 客户端发的是"核弹是否允许"，契约存的是 noNukes。
        assertEquals(true, (Official115LobbySettings.patch("nukes", "false")!!.noNukes))
        assertEquals(false, (Official115LobbySettings.patch("nukes", "true")!!.noNukes))
    }

    @Test
    fun `team lock command writes the official team lock rule`() {
        val lock = Official115LobbySettings.patch("teamlock", "true")!!
        assertEquals(true, lock.teamsLocked)
        assertEquals(mapOf("team_lock" to "true"), Official115LobbySettings.validatedRules(lock))
        val unlock = Official115LobbySettings.patch("teamlock", "false")!!
        assertEquals(false, unlock.teamsLocked)
        assertEquals(mapOf("team_lock" to "false"), Official115LobbySettings.validatedRules(unlock))
    }

    @Test
    fun `fog and ai difficulty map onto the vanilla ladder`() {
        assertEquals(FogMode.NONE, Official115LobbySettings.patch("fog", "off")!!.fog)
        assertEquals(FogMode.BASIC, Official115LobbySettings.patch("fog", "on")!!.fog)
        assertEquals(FogMode.LINE_OF_SIGHT, Official115LobbySettings.patch("fog", "los")!!.fog)
        assertEquals(AiDifficulty.VERY_EASY, Official115LobbySettings.patch("ai", "-2")!!.aiDifficulty)
        assertEquals(AiDifficulty.IMPOSSIBLE, Official115LobbySettings.patch("ai", "3")!!.aiDifficulty)
    }

    @Test
    fun `invalid values are rejected instead of guessed`() {
        assertNull(Official115LobbySettings.patch("fog", "sideways"))
        assertNull(Official115LobbySettings.patch("ai", "9"))
        assertNull(Official115LobbySettings.patch("credits", ""))
        assertNull(Official115LobbySettings.patch("income", "0"))
        assertNull(Official115LobbySettings.patch("startingunits", "300"))
    }

    @Test
    fun `patch becomes stable rule keys in one batch`() {
        val patch = Official115LobbySettings.patch("startingunits", "4")!!
        assertEquals(mapOf("starting_units" to "4"), Official115LobbySettings.validatedRules(patch))

        val credits = Official115LobbySettings.patch("credits", "50000")!!
        assertEquals(mapOf("starting_credits" to "6"), Official115LobbySettings.validatedRules(credits))

        val combined = tserver.game.LobbySettingsPatch(
            startingUnits = StartingUnitsId("3"),
            startingCredits = StartingCredits.Preset(2),
            fog = FogMode.BASIC,
            incomeMultiplier = 2.5f,
            sharedControl = true,
            teamsLocked = true,
        )
        assertEquals(
            linkedMapOf(
                "starting_credits" to "2",
                "fog" to "1",
                "starting_units" to "3",
                "income_multiplier" to "2.5",
                "shared_control" to "true",
                "team_lock" to "true",
            ),
            Official115LobbySettings.validatedRules(combined),
        )
    }

    @Test
    fun everyRecognizedRuleCommandHasACompleteTranslationIncludingAliases() {
        val cases = linkedMapOf(
            "credits" to ("200000" to mapOf("starting_credits" to "8")),
            "income" to ("2.5" to mapOf("income_multiplier" to "2.5")),
            "fog" to ("los" to mapOf("fog" to "2")),
            "ai" to ("-2" to mapOf("ai_difficulty" to "-2")),
            "startingunits" to ("1" to mapOf("starting_units" to "1")),
            "nukes" to ("true" to mapOf("no_nukes" to "false")),
            "sharedcontrol" to ("false" to mapOf("shared_control" to "false")),
            "revealedmap" to ("false" to mapOf("revealed_map" to "false")),
            "teamlock" to ("true" to mapOf("team_lock" to "true")),
            "roomlock" to ("false" to mapOf("room_lock" to "false")),
            "spectators" to ("true" to mapOf("allow_spectators" to "true")),
            "unitcap" to ("500" to mapOf("unit_cap" to "500")),
            "unit_cap" to ("500" to mapOf("unit_cap" to "500")),
        )
        assertEquals(Official115LobbySettings.RULE_COMMANDS, cases.keys,
            "Recognizing a rule without a parser must fail this coverage check")
        cases.forEach { (command, sample) ->
            for (spelling in listOf(command, command.uppercase())) {
                val patch = requireNotNull(Official115LobbySettings.patch(spelling, sample.first)) { spelling }
                assertEquals(sample.second, Official115LobbySettings.validatedRules(patch), spelling)
            }
            for (bad in listOf("", " ", "not-a-value", sample.first + " unexpected"))
                assertNull(Official115LobbySettings.patch(command, bad), "$command: $bad")
        }
        assertNull(Official115LobbySettings.patch("unknownrule", "1"))
    }

    @Test
    fun unitCapAliasesAcceptOnlyBoundedIntegersNotSlotCapacity() {
        for (alias in listOf("unitcap", "unit_cap")) {
            for (value in listOf(1, 500, 1_000_000)) {
                val patch = Official115LobbySettings.patch(alias, " $value ")
                assertEquals(LobbySettingsPatch(unitCap = value), patch)
                assertEquals(mapOf("unit_cap" to value.toString()), Official115LobbySettings.validatedRules(requireNotNull(patch)))
            }
            for (bad in listOf("0", "-1", "1000001", "2147483648", "-2147483649", "1.0", "1e3", "NaN", "1_000", "1 2"))
                assertNull(Official115LobbySettings.patch(alias, bad), "$alias: $bad")
        }
    }

    @Test
    fun revealAndRoomLockUseStrictBooleanParsingAndNeverAliasTeamLock() {
        for ((value, expected) in mapOf("true" to true, "YES" to true, " on " to true, "1" to true,
            "false" to false, "NO" to false, " off " to false, "0" to false)) {
            assertEquals(LobbySettingsPatch(revealedMap = expected), Official115LobbySettings.patch("revealedmap", value))
            assertEquals(LobbySettingsPatch(roomLocked = expected), Official115LobbySettings.patch("roomlock", value))
        }
        for (command in listOf("revealedmap", "roomlock"))
            for (bad in listOf("2", "-1", "enabled", "true false", "null"))
                assertNull(Official115LobbySettings.patch(command, bad), "$command: $bad")
        val patch = LobbySettingsPatch(noNukes = true, teamsLocked = false,
            revealedMap = false, roomLocked = true, unitCap = 1_000_000)
        assertEquals(linkedMapOf("no_nukes" to "true", "team_lock" to "false", "revealed_map" to "false",
            "room_lock" to "true", "unit_cap" to "1000000"), Official115LobbySettings.validatedRules(patch))
        assertNull(Official115LobbySettings.validatedRules(LobbySettingsPatch()))
    }

    @Test
    fun `validated rules reject the whole batch when one bounded field is invalid`() {
        val invalid = listOf(
            LobbySettingsPatch(startingCredits = StartingCredits.Preset(-1)),
            LobbySettingsPatch(startingCredits = StartingCredits.Preset(9)),
            LobbySettingsPatch(startingUnits = StartingUnitsId("-1")),
            LobbySettingsPatch(startingUnits = StartingUnitsId("256")),
            LobbySettingsPatch(startingUnits = StartingUnitsId(" 1 ")),
            LobbySettingsPatch(incomeMultiplier = Float.NaN),
            LobbySettingsPatch(incomeMultiplier = Float.POSITIVE_INFINITY),
            LobbySettingsPatch(incomeMultiplier = Float.NEGATIVE_INFINITY),
            LobbySettingsPatch(incomeMultiplier = 0f),
            LobbySettingsPatch(incomeMultiplier = -0f),
            LobbySettingsPatch(incomeMultiplier = -1f),
            LobbySettingsPatch(unitCap = 0),
            LobbySettingsPatch(unitCap = 1_000_001),
        )
        for (patch in invalid) {
            assertNull(Official115LobbySettings.validatedRules(patch), patch.toString())
            assertNull(Official115LobbySettings.validatedRules(patch.copy(noNukes = false)),
                "A valid boolean must not allow the invalid field to partially project: $patch")
        }
    }

    @Test
    fun `validated rules distinguish defaults false values and untouched fields`() {
        val patch = LobbySettingsPatch(startingCredits = StartingCredits.Default, startingUnits = StartingUnitsId("+1"),
            incomeMultiplier = Float.MIN_VALUE, noNukes = false, unitCap = 1)
        val expected = linkedMapOf("starting_credits" to "0", "starting_units" to "+1",
            "income_multiplier" to Float.MIN_VALUE.toString(), "no_nukes" to "false", "unit_cap" to "1")
        repeat(2) {
            val actual = requireNotNull(Official115LobbySettings.validatedRules(patch))
            assertEquals(expected.entries.toList(), actual.entries.toList())
        }
        assertEquals("+1", patch.startingUnits!!.value)
        assertNull(Official115LobbySettings.validatedRules(LobbySettingsPatch()))
    }

    @Test
    fun `validated rules cannot project a map or silently discard mixed map settings`() {
        val selection = tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH, tserver.game.LobbyMapId("catalog-map"))
        assertNull(Official115LobbySettings.validatedRules(LobbySettingsPatch(map = selection)))
        assertNull(Official115LobbySettings.validatedRules(LobbySettingsPatch(map = selection, noNukes = false)))
    }

    @Test
    fun `map is recognised but not translated yet`() {
        assertEquals(true, Official115LobbySettings.isMapCommand("map"))
        assertEquals(true, Official115LobbySettings.isMapCommand("MAP"))
        assertEquals(false, Official115LobbySettings.isMapCommand("credits"))
    }
}
