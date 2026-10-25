package tserver.web.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.web.registry.WebRouteRegistry
import java.util.concurrent.atomic.AtomicInteger

class OwnerLimiterTest {
    @Test
    fun `limit is enforced and a released slot can be reused`() {
        val registry = WebRouteRegistry()
        val lease = registry.owner("limiter-demo")
        try {
            val limiter = OwnerLimiter(1)
            assertTrue(limiter.tryAcquire(lease))
            assertFalse(limiter.tryAcquire(lease))
            limiter.release(lease)
            assertEquals(0, limiter.trackedOwners())
            assertTrue(limiter.tryAcquire(lease))
            limiter.release(lease)
        } finally {
            lease.close()
        }
    }

    @Test
    fun `a new enable cycle is not charged for the old lease in flight`() {
        val registry = WebRouteRegistry()
        val first = registry.owner("limiter-same")
        first.close()
        val second = registry.owner("limiter-same")
        try {
            val limiter = OwnerLimiter(1)
            assertTrue(limiter.tryAcquire(first))
            assertFalse(limiter.tryAcquire(first))
            // 同一插件 ID 的新启用周期按租约身份计数，不共享旧租约的在途配额。
            assertTrue(limiter.tryAcquire(second))
            limiter.release(first)
            limiter.release(second)
        } finally {
            second.close()
        }
    }

    @Test
    fun `concurrent acquire and release never exceed the limit`() {
        val registry = WebRouteRegistry()
        val lease = registry.owner("limiter-stress")
        try {
            val limiter = OwnerLimiter(2)
            val active = AtomicInteger()
            val maxSeen = AtomicInteger()
            val threads = (1..8).map { index ->
                Thread({
                    repeat(2000) {
                        if (limiter.tryAcquire(lease)) {
                            val now = active.incrementAndGet()
                            maxSeen.accumulateAndGet(now) { left, right -> maxOf(left, right) }
                            if (index % 2 == 0) Thread.yield()
                            active.decrementAndGet()
                            limiter.release(lease)
                        }
                    }
                }, "limiter-stress-$index").apply { isDaemon = true }
            }
            threads.forEach { it.start() }
            threads.forEach { it.join(20_000) }

            assertTrue(maxSeen.get() <= 2, "并发数超过上限：${maxSeen.get()}")
            assertEquals(0, active.get())
            assertEquals(0, limiter.trackedOwners())
        } finally {
            lease.close()
        }
    }
}
