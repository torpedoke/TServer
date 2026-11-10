package tserver.api

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ResourceCleanupTest {
    @Test fun allResourcesAreAttemptedInCallerOrderAndFailuresAreSuppressed() {
        val calls = mutableListOf<Int>()
        val first = IllegalArgumentException("first")
        val second = AssertionError("second")
        val error = assertThrows(IllegalStateException::class.java) {
            ResourceCleanup.closeAll(listOf(AutoCloseable { calls += 1; throw first }, AutoCloseable { calls += 2 },
                AutoCloseable { calls += 3; throw second }, AutoCloseable { calls += 4 }))
        }
        assertEquals(listOf(1, 2, 3, 4), calls)
        assertEquals(listOf(first, second), error.suppressed.toList())
    }

    @Test fun emptyListSucceedsAndReverseOrderIsExplicit() {
        ResourceCleanup.closeAll(emptyList())
        val calls = mutableListOf<Int>()
        val items = listOf(AutoCloseable { calls += 1 }, AutoCloseable { calls += 2 })
        ResourceCleanup.closeAll(items.asReversed())
        assertEquals(listOf(2, 1), calls)
    }

    @Test fun mutationsDuringCleanupDoNotSkipTheSnapshot() {
        val calls = mutableListOf<Int>()
        val items = mutableListOf<AutoCloseable>()
        items += AutoCloseable { calls += 1; items.clear() }
        items += AutoCloseable { calls += 2 }
        ResourceCleanup.closeAll(items)
        assertEquals(listOf(1, 2), calls)
    }

    @Test fun interruptionIsRestoredAfterRemainingCleanup() {
        assertFalse(Thread.currentThread().isInterrupted)
        var secondClosed = false
        try {
            val error = assertThrows(IllegalStateException::class.java) {
                ResourceCleanup.closeAll(listOf(AutoCloseable { throw InterruptedException("interrupted") },
                    AutoCloseable { secondClosed = true }))
            }
            assertTrue(secondClosed)
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(error.suppressed.single() is InterruptedException)
        } finally { Thread.interrupted() }
    }

    @Test fun fatalVmErrorsPropagateImmediately() {
        var nextClosed = false
        val fatal = object : VirtualMachineError("test fatal") {}
        assertSame(fatal, assertThrows(VirtualMachineError::class.java) {
            ResourceCleanup.closeAll(listOf(AutoCloseable { throw fatal }, AutoCloseable { nextClosed = true }))
        })
        assertFalse(nextClosed)
    }

    @Test fun enumerationFailureDoesNotPartiallyCloseResources() {
        var closed = false
        val items = sequence<AutoCloseable> { yield(AutoCloseable { closed = true }); error("iterator") }.asIterable()
        assertThrows(IllegalStateException::class.java) { ResourceCleanup.closeAll(items) }
        assertFalse(closed)
    }
}
