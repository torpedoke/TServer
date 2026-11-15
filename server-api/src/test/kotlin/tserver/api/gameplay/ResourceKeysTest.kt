package tserver.api.gameplay

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ResourceKeysTest {
    @Test fun sectionNamesHaveExplicitScopeAndPreserveCase() {
        assertEquals("g_能量", ResourceKeys.global("能量"))
        assertEquals("l_能量", ResourceKeys.local("能量"))
        assertEquals("g_Energy", ResourceKeys.global("Energy"))
        assertEquals("g_g_custom", ResourceKeys.global("g_custom"))
    }
    @Test fun invalidOrOversizedNamesAreRejected() {
        for (name in listOf("", " ", "a\nb", "x".repeat(127), "\uD800")) {
            assertThrows(IllegalArgumentException::class.java) { ResourceKeys.global(name) }
        }
    }
}
