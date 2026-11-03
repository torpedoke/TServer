package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tserver.game.AiDifficulty
import tserver.game.FogMode
import tserver.game.StartingCredits
import tserver.game.StartingUnitsId

class Official115LobbySettingsTest {
    @org.junit.jupiter.api.Test
    fun fixedTeamsAndSpectatorsMapToDistinctNativeRuleFields() {
        org.junit.jupiter.api.Assertions.assertEquals(mapOf("fixed_ally_teams" to "true", "allow_spectators" to "false"),
            Official115LobbySettings.rules(tserver.game.LobbySettingsPatch(fixedTeams = true, allowSpectators = false)))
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
        assertEquals(mapOf("team_lock" to "true"), Official115LobbySettings.rules(lock))
        val unlock = Official115LobbySettings.patch("teamlock", "false")!!
        assertEquals(false, unlock.teamsLocked)
        assertEquals(mapOf("team_lock" to "false"), Official115LobbySettings.rules(unlock))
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
        assertEquals(mapOf("starting_units" to "4"), Official115LobbySettings.rules(patch))

        val credits = Official115LobbySettings.patch("credits", "50000")!!
        assertEquals(mapOf("starting_credits" to "6"), Official115LobbySettings.rules(credits))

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
            Official115LobbySettings.rules(combined),
        )
    }

    @Test
    fun `map is recognised but not translated yet`() {
        assertEquals(true, Official115LobbySettings.isMapCommand("map"))
        assertEquals(true, Official115LobbySettings.isMapCommand("MAP"))
        assertEquals(false, Official115LobbySettings.isMapCommand("credits"))
    }
}
