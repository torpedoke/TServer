package tserver.runtime.notification

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ReturnAnnouncementRegistryTest {
    @Test
    fun `shutdown thread may revoke a registration while registration stays owner thread only`() {
        val changes = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val registry = ReturnAnnouncementRegistry { changes += it }
        val registration = registry.claim()
        val error = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val shutdown = Thread {
            try {
                assertThrows(IllegalStateException::class.java) { registry.claim() }
                registration.close()
            } catch (failure: Throwable) { error.set(failure) }
        }
        shutdown.start()
        shutdown.join(2000)
        assertFalse(shutdown.isAlive)
        assertNull(error.get())
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun `exclusive claim releases idempotently and stale registration cannot revoke a new provider`() {
        val changes = mutableListOf<Boolean>()
        val registry = ReturnAnnouncementRegistry { changes += it }
        val first = registry.claim()
        assertThrows(IllegalStateException::class.java) { registry.claim() }
        first.close()
        val second = registry.claim()
        first.close()
        assertEquals(listOf(true, false, true), changes)
        second.close()
        assertEquals(listOf(true, false, true, false), changes)
    }

    @Test
    fun `failed release retains ownership for retry`() {
        var fail = true
        val registry = ReturnAnnouncementRegistry { managed ->
            if (!managed && fail) error("temporary adapter failure")
        }
        val registration = registry.claim()
        assertThrows(IllegalStateException::class.java) { registration.close() }
        assertThrows(IllegalStateException::class.java) { registry.claim() }
        fail = false
        registration.close()
        registry.claim().close()
    }

    @Test
    fun `failed activation restores the fallback and permits another claim`() {
        val changes = mutableListOf<Boolean>()
        var fail = true
        val registry = ReturnAnnouncementRegistry {
            changes += it
            if (it && fail) error("activation failed")
        }
        assertThrows(IllegalStateException::class.java) { registry.claim() }
        assertEquals(listOf(true, false), changes)
        fail = false
        registry.claim().close()
        assertEquals(listOf(true, false, true, false), changes)
    }
}
