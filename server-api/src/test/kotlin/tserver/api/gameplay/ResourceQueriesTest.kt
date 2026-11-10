package tserver.api.gameplay

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ResourceQueriesTest {
    private val context = GameplayContext("resources", 1, 0)
    @Test fun `bound keys and references without normalizing unicode or case`() {
        assertTrue(PlayerResourceQuery(0, setOf("g_坦克", "credits", "g_Case"), context).valid())
        assertFalse(PlayerResourceQuery(-1, setOf("credits")).valid())
        assertFalse(PlayerResourceQuery(0, emptySet()).valid())
        assertFalse(PlayerResourceQuery(0, (1..65).map { "g_$it" }.toSet()).valid())
        assertFalse(PlayerResourceQuery(0, setOf("x".repeat(129))).valid())
        assertFalse(PlayerResourceQuery(0, setOf("g_\nwrong")).valid())
        assertTrue(UnitResourceQuery(UnitRef(context, 1), setOf("energy")).valid())
        assertFalse(UnitResourceQuery(UnitRef(context, -1), setOf("energy")).valid())
        assertFalse(PlayerResourceQuery(0, setOf("credits"), GameplayContext("x".repeat(257), 1, 0)).valid())
    }
    @Test fun `unsupported gameplay rejects both queries explicitly`() {
        val player = PluginGameplay.Unsupported.readPlayerResources(PlayerResourceQuery(0, setOf("credits")))
        val unit = PluginGameplay.Unsupported.readUnitResources(UnitResourceQuery(UnitRef(context, 1), setOf("energy")))
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.UNSUPPORTED), player)
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.UNSUPPORTED), unit)
    }
}
