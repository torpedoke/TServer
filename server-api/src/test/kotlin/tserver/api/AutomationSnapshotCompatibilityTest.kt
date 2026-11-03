package tserver.api

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AutomationSnapshotCompatibilityTest {
    private val scope = MessageScope("session", "instance", 1, RoomPhase.LOBBY)
    private val players = listOf(AutomationPlayer("host", 0, true, true, false, false))
    private val type = AutomationSnapshot::class.java
    private val scopeType = MessageScope::class.java
    private val listType = List::class.java
    private val intType = Int::class.javaPrimitiveType!!

    @Test
    fun `sync count is read only nonnegative and outside the frozen data class value`() {
        val legacy = AutomationSnapshot(scope, players, "host")
        val observed = AutomationSnapshot(scope, players, controller = "host", syncPending = 2)
        assertEquals(0, legacy.syncPending)
        assertEquals(2, observed.syncPending)
        assertEquals(legacy, observed)
        assertEquals(legacy.hashCode(), observed.hashCode())
        assertEquals(legacy.toString(), observed.toString())
        val (actualScope, actualPlayers, controller) = observed
        assertEquals(scope, actualScope)
        assertEquals(players, actualPlayers)
        assertEquals("host", controller)
        assertEquals("host", observed.copy().controller)
        assertEquals(0, observed.copy().syncPending)
        assertNotSame(observed, observed.copy())
        assertEquals(intType, type.getMethod("getSyncPending").returnType)
        assertThrows(NoSuchMethodException::class.java) { type.getMethod("setSyncPending", intType) }
        assertThrows(NoSuchMethodException::class.java) { type.getMethod("component4") }
        assertThrows(IllegalArgumentException::class.java) {
            AutomationSnapshot(scope, players, controller = "host", syncPending = -1)
        }
    }

    @Test
    fun `API6 to API11 constructor synthetic constructor and component descriptors still link`() {
        val constructor = type.getConstructor(scopeType, listType, String::class.java)
        val full = constructor.newInstance(scope, players, "host") as AutomationSnapshot
        assertEquals("host", full.controller)
        assertEquals(0, full.syncPending)
        val defaultConstructor = type.getConstructor(scopeType, listType, String::class.java,
            intType, Class.forName("kotlin.jvm.internal.DefaultConstructorMarker"))
        assertTrue(defaultConstructor.isSynthetic)
        val defaulted = defaultConstructor.newInstance(scope, players, "ignored", 4, null) as AutomationSnapshot
        assertNull(defaulted.controller)
        assertEquals(0, defaulted.syncPending)
        assertEquals(scopeType, type.getMethod("component1").returnType)
        assertEquals(listType, type.getMethod("component2").returnType)
        assertEquals(String::class.java, type.getMethod("component3").returnType)
        assertEquals("host", type.getMethod("component3").invoke(full))
    }

    @Test
    fun `API6 to API11 copy and synthetic default masks preserve the controller field`() {
        val observed = AutomationSnapshot(scope, players, controller = "host", syncPending = 3)
        val copy = type.getMethod("copy", scopeType, listType, String::class.java)
        val changed = copy.invoke(observed, scope, players, "next") as AutomationSnapshot
        assertEquals("next", changed.controller)
        assertEquals(0, changed.syncPending)
        val defaults = type.getMethod("copy\$default", type, scopeType, listType, String::class.java,
            intType, Any::class.java)
        assertTrue(defaults.isSynthetic)
        val unchanged = defaults.invoke(null, observed, null, null, null, 7, null) as AutomationSnapshot
        assertEquals(observed, unchanged)
        assertNotSame(observed, unchanged)
        assertEquals("host", unchanged.controller)
        assertEquals(0, unchanged.syncPending)
        val cleared = defaults.invoke(null, observed, null, null, null, 3, null) as AutomationSnapshot
        assertNull(cleared.controller, "the old bit 4 must still govern controller, not syncPending")
    }

    @Test
    fun `pre controller two field constructor copy and default copy retain minimal bridges`() {
        val constructor = type.getConstructor(scopeType, listType)
        val original = constructor.newInstance(scope, players) as AutomationSnapshot
        assertNull(original.controller)
        assertEquals(0, original.syncPending)
        val observed = AutomationSnapshot(scope, players, controller = "host", syncPending = 2)
        val copy = type.getMethod("copy", scopeType, listType)
        val changedScope = scope.copy(generation = 2)
        val copied = copy.invoke(observed, changedScope, players) as AutomationSnapshot
        assertEquals(changedScope, copied.scope)
        assertEquals("host", copied.controller)
        assertEquals(0, copied.syncPending)
        val defaults = type.getMethod("copy\$default", type, scopeType, listType, intType, Any::class.java)
        assertTrue(defaults.isSynthetic)
        val unchanged = defaults.invoke(null, observed, null, null, 3, null) as AutomationSnapshot
        assertEquals(observed, unchanged)
        assertEquals(0, unchanged.syncPending)
        val changed = defaults.invoke(null, observed, changedScope, null, 2, null) as AutomationSnapshot
        assertEquals(changedScope, changed.scope)
        assertEquals(players, changed.players)
        assertEquals("host", changed.controller)
    }
}
