package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Official115RoomRuleFieldsTest {
    class Network { @JvmField var aw = 1000; @JvmField var ax = 1000; @JvmField var s = false }
    class Settings { @JvmField var teamUnitCapHostedGame = 1000 }
    class Room { @JvmField var c = 0; @JvmField var i = true; @JvmField var h = 1f }
    private fun fields() = Official115RoomRuleFields(Official115UnitCap(Network::class.java, Settings::class.java))
    @Test fun fieldTypesKeysAndNonFiniteFloatsAreValidatedBeforeMutation() {
        val fields = fields(); val room = Room(); val net = Network(); val settings = Settings()
        assertTrue(fields.valid(room, net, settings, "starting_credits", "8"))
        assertTrue(fields.valid(room, net, settings, "no_nukes", "false"))
        assertFalse(fields.valid(room, net, settings, "no_nukes", "yes"))
        assertFalse(fields.valid(room, net, settings, "income_multiplier", "NaN"))
        assertFalse(fields.valid(room, net, settings, "unknown", "1"))
        assertFalse(fields.valid(null, net, settings, "starting_credits", "1"))
        assertEquals(0, room.c); assertTrue(room.i); assertEquals(1f, room.h)
        assertTrue(fields.write(room, net, settings, "starting_credits", "8")); assertEquals(8, room.c)
        assertTrue(fields.write(room, net, settings, "no_nukes", "false")); assertFalse(room.i)
        assertTrue(fields.write(room, net, settings, "income_multiplier", "2.5")); assertEquals(2.5f, room.h)
        assertTrue(fields.write(null, net, settings, "allow_join_in_progress", "true")); assertTrue(net.s)
    }
    @Test fun unitCapKeepsAllThreeFieldsAndMissingSettingsOrBoundsRejectWithoutWrites() {
        val fields = fields(); val room = Room(); val net = Network(); val settings = Settings()
        for (bad in listOf("0", "-1", "1000001")) {
            assertFalse(fields.valid(room, net, settings, "unit_cap", bad))
            assertFalse(fields.write(room, net, settings, "unit_cap", bad))
            assertEquals(1000, net.ax); assertEquals(1000, net.aw); assertEquals(1000, settings.teamUnitCapHostedGame)
        }
        assertFalse(fields.valid(room, net, null, "unit_cap", "500"))
        assertFalse(fields.write(room, net, null, "unit_cap", "500"))
        assertTrue(fields.write(room, net, settings, "unit_cap", "500"))
        assertEquals(500, net.aw); assertEquals(500, net.ax); assertEquals(500, settings.teamUnitCapHostedGame)
    }
}
