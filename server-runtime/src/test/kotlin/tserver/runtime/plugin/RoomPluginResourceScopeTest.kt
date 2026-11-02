package tserver.runtime.plugin

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RoomPluginResourceScopeTest {
    @Test fun `closing a registration returns quota shared with announcements`() {
        val budget = RoomPluginResourceBudget(1)
        val resources = RoomPluginResourceScope(budget)
        val announcements = RoomPluginResourceScope(budget)
        var closed = 0
        val first = resources.own(AutoCloseable { closed++ })
        assertThrows(IllegalStateException::class.java) { announcements.own(AutoCloseable { }) }
        first.close()
        val second = announcements.own(AutoCloseable { closed++ })
        second.close()
        resources.own(AutoCloseable { closed++ })
        resources.close(); announcements.close()
        assertEquals(3, closed)
    }

    @Test fun `failed close retains quota and original resource until retry`() {
        val resources = RoomPluginResourceScope(RoomPluginResourceBudget(1))
        var attempts = 0
        val original = AutoCloseable { check(++attempts > 1) }
        val registration = resources.own(original)
        assertThrows(IllegalStateException::class.java) { registration.close() }
        assertThrows(IllegalStateException::class.java) { resources.own(AutoCloseable { }) }
        assertThrows(IllegalArgumentException::class.java) { resources.own(original) }
        registration.close()
        resources.own(AutoCloseable { })
        resources.close()
        assertEquals(2, attempts)
        assertTrue(resources.isEmpty())
    }

    @Test fun `rejected automatic registration is rolled back without consuming quota`() {
        val resources = RoomPluginResourceScope(RoomPluginResourceBudget(1))
        resources.own(AutoCloseable { })
        var closed = 0
        assertThrows(IllegalStateException::class.java) {
            ownRegistration(resources, AutoCloseable { closed++ })
        }
        assertEquals(1, closed)
        resources.close()
    }

    @Test fun `closed scope refuses ownership and leaves caller resource open`() {
        val budget = RoomPluginResourceBudget(1)
        val first = RoomPluginResourceScope(budget)
        first.close()
        var closed = false
        assertThrows(IllegalStateException::class.java) { first.own(AutoCloseable { closed = true }) }
        assertFalse(closed)
        RoomPluginResourceScope(budget).use { it.own(AutoCloseable { closed = true }) }
        assertTrue(closed)
    }
}
