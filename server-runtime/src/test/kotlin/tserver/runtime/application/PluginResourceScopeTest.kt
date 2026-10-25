package tserver.runtime.application

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import tserver.api.Registration
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

class PluginResourceScopeTest {
    /** 记录关闭顺序，并可让前 [failures] 次关闭失败。 */
    private class RecordingResource(
        private val name: String,
        private val log: MutableList<String>,
        private val failures: Int = 0,
    ) : AutoCloseable {
        var attempts = 0
            private set
        var closed = false
            private set

        override fun close() {
            attempts += 1
            log += name
            if (attempts <= failures) throw IllegalStateException("$name 第 $attempts 次关闭失败")
            closed = true
        }
    }

    /** 故意让 equals 相等，验证租约按对象身份而不是 equals 区分。 */
    private class EqualResource : AutoCloseable {
        val attempts = AtomicInteger()

        override fun close() {
            attempts.incrementAndGet()
        }

        override fun equals(other: Any?): Boolean = other is EqualResource

        override fun hashCode(): Int = 1
    }

    private class FatalError(message: String) : Error(message)

    @Test
    fun `releases owned resources in reverse registration order`() {
        val log = mutableListOf<String>()
        val scope = PluginResourceScope()
        val first = RecordingResource("first", log)
        val second = RecordingResource("second", log)
        val third = RecordingResource("third", log)
        scope.own(first)
        scope.own(second)
        scope.own(third)

        scope.close()

        assertEquals(listOf("third", "second", "first"), log)
        assertTrue(first.closed)
        assertTrue(second.closed)
        assertTrue(third.closed)

        // 已成功关闭的作用域再次关闭不应重复释放。
        scope.close()
        assertEquals(3, log.size)
    }

    @Test
    fun `own after close is rejected without closing caller resource`() {
        val log = mutableListOf<String>()
        val scope = PluginResourceScope()
        scope.close()
        val late = RecordingResource("late", log)

        assertThrows(IllegalStateException::class.java) { scope.own(late) }

        assertEquals(0, late.attempts)
        assertFalse(late.closed)
        // 所有权没有转移，调用者仍可自行关闭。
        late.close()
        assertTrue(late.closed)
        scope.close()
        assertEquals(1, late.attempts)
    }

    @Test
    fun `duplicate registration is rejected and never closes the owned resource early`() {
        val log = mutableListOf<String>()
        val scope = PluginResourceScope()
        val resource = RecordingResource("shared", log)
        val registration = scope.own(resource)

        assertThrows(IllegalArgumentException::class.java) { scope.own(resource) }

        assertEquals(0, resource.attempts)
        assertFalse(resource.closed)
        registration.close()
        assertTrue(resource.closed)
        assertEquals(1, resource.attempts)

        // 被拒绝的第二次登记没有留下额外租约，作用域关闭时不会再关一次。
        scope.close()
        assertEquals(1, resource.attempts)
    }

    @Test
    fun `equal but distinct resources are tracked as separate leases`() {
        val scope = PluginResourceScope()
        val first = EqualResource()
        val second = EqualResource()
        assertTrue(first == second)

        val firstRegistration = scope.own(first)
        scope.own(second)
        firstRegistration.close()

        assertEquals(1, first.attempts.get())
        assertEquals(0, second.attempts.get())
        scope.close()
        assertEquals(1, first.attempts.get())
        assertEquals(1, second.attempts.get())
    }

    @Test
    fun `registration close releases immediately and is idempotent`() {
        val log = mutableListOf<String>()
        val scope = PluginResourceScope()
        val first = RecordingResource("first", log)
        val second = RecordingResource("second", log)
        val firstRegistration = scope.own(first)
        scope.own(second)

        firstRegistration.close()
        assertEquals(listOf("first"), log)
        assertTrue(first.closed)
        assertFalse(second.closed)

        firstRegistration.close()
        assertEquals(1, first.attempts)

        scope.close()
        assertEquals(listOf("first", "second"), log)
    }

    @Test
    fun `failed registration close keeps ownership for retry`() {
        val log = mutableListOf<String>()
        val scope = PluginResourceScope()
        val flaky = RecordingResource("flaky", log, failures = 1)
        val registration = scope.own(flaky)

        assertThrows(IllegalStateException::class.java) { registration.close() }
        assertFalse(flaky.closed)
        assertEquals(1, flaky.attempts)

        registration.close()
        assertTrue(flaky.closed)
        assertEquals(2, flaky.attempts)

        scope.close()
        assertEquals(2, flaky.attempts)
    }

    @Test
    fun `scope close continues after a failure and retries the retained resource`() {
        val log = mutableListOf<String>()
        val scope = PluginResourceScope()
        val first = RecordingResource("first", log)
        val flaky = RecordingResource("flaky", log, failures = 1)
        val third = RecordingResource("third", log)
        scope.own(first)
        scope.own(flaky)
        scope.own(third)

        val failure = assertThrows(IllegalStateException::class.java) { scope.close() }

        assertTrue(failure.message!!.contains("flaky"))
        assertEquals(listOf("third", "flaky", "first"), log)
        assertTrue(third.closed)
        assertFalse(flaky.closed)
        assertTrue(first.closed)

        // 失败项被保留；再次 close 只重试它。
        scope.close()
        assertEquals(listOf("third", "flaky", "first", "flaky"), log)
        assertTrue(flaky.closed)
        assertEquals(2, flaky.attempts)
    }

    @Test
    fun `scope close aggregates multiple failures with suppressed exceptions`() {
        val log = mutableListOf<String>()
        val scope = PluginResourceScope()
        scope.own(RecordingResource("first", log, failures = 1))
        scope.own(RecordingResource("second", log, failures = 1))

        val failure = assertThrows(IllegalStateException::class.java) { scope.close() }

        assertEquals(1, failure.suppressedExceptions.size)
        val messages = listOf(failure.message) + failure.suppressedExceptions.map { it.message }
        assertTrue(messages.any { it!!.contains("first") })
        assertTrue(messages.any { it!!.contains("second") })
    }

    @Test
    fun `resource close may reenter sibling registration and scope close without deadlock`() {
        val log = CopyOnWriteArrayList<String>()
        val scope = PluginResourceScope()
        val late = RecordingResource("late", log)
        val sibling = RecordingResource("sibling", log)
        val siblingRegistration: Registration = scope.own(sibling)
        val outer = AutoCloseable {
            log += "outer"
            siblingRegistration.close()
            // 同线程重入 scope.close：外层会继续收尾，不应自锁。
            scope.close()
            // 关闭过程中登记新资源必须被拒绝，且不关闭新资源。
            assertThrows(IllegalStateException::class.java) { scope.own(late) }
        }
        scope.own(outer)

        assertTimeoutPreemptively(Duration.ofSeconds(5)) { scope.close() }

        assertEquals(listOf("outer", "sibling"), log)
        assertTrue(sibling.closed)
        assertEquals(0, late.attempts)
        assertFalse(late.closed)
    }

    @Test
    fun `concurrent registration closes release the resource exactly once`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val resource = AutoCloseable {
            attempts.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val scope = PluginResourceScope()
        val registration = scope.own(resource)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit(Runnable { registration.close() })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = executor.submit(Runnable { registration.close() })
            // 第一个关闭尚未完成时，第二个不得再次调用资源 close。
            assertThrows(TimeoutException::class.java) { second.get(200, TimeUnit.MILLISECONDS) }
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertEquals(1, attempts.get())

            registration.close()
            scope.close()
            assertEquals(1, attempts.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `concurrent scope closes release each resource once`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val attempts = AtomicInteger()
        val scope = PluginResourceScope()
        repeat(3) {
            scope.own(AutoCloseable {
                attempts.incrementAndGet()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            })
        }
        val executor = Executors.newFixedThreadPool(2)
        try {
            val first = executor.submit(Runnable { scope.close() })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = executor.submit(Runnable { scope.close() })
            // 第二个 close 等待第一个结束后再对失败项重试，不会并发关同一资源。
            assertThrows(TimeoutException::class.java) { second.get(200, TimeUnit.MILLISECONDS) }
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertEquals(3, attempts.get())
            scope.close()
            assertEquals(3, attempts.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `registration callback reentering scope close does not wait for another scope closer`() {
        val resourceEntered = CountDownLatch(1)
        val scopeClaimed = CountDownLatch(1)
        val allowReentry = CountDownLatch(1)
        val reentryReturned = CountDownLatch(1)
        val allowResourceReturn = CountDownLatch(1)
        val resourceAttempts = AtomicInteger()
        val remainingAttempts = AtomicInteger()
        val probeAttempts = AtomicInteger()
        val scope = PluginResourceScope()
        scope.own(AutoCloseable { remainingAttempts.incrementAndGet() })
        val registration = scope.own(AutoCloseable {
            resourceAttempts.incrementAndGet()
            resourceEntered.countDown()
            check(allowReentry.await(5, TimeUnit.SECONDS))
            // A 持有资源关闭权；B 已持有作用域关闭权，并将等待这个资源完成。
            scope.close()
            reentryReturned.countDown()
            check(allowResourceReturn.await(5, TimeUnit.SECONDS))
        })
        // B 逆序先关闭探针，触发门闩时必然已经设置 closingThread。
        scope.own(AutoCloseable {
            probeAttempts.incrementAndGet()
            scopeClaimed.countDown()
        })
        val executor = Executors.newFixedThreadPool(2)
        try {
            val registrationClose = executor.submit(Runnable { registration.close() })
            assertTrue(resourceEntered.await(5, TimeUnit.SECONDS))
            val scopeClose = executor.submit(Runnable { scope.close() })
            assertTrue(scopeClaimed.await(5, TimeUnit.SECONDS))
            allowReentry.countDown()

            // 旧实现中 A 等 B、B 等 A，此门闩永远不会由资源回调触发。
            assertTrue(reentryReturned.await(5, TimeUnit.SECONDS))
            assertFalse(scopeClose.isDone)
            assertEquals(0, remainingAttempts.get())
            allowResourceReturn.countDown()
            registrationClose.get(5, TimeUnit.SECONDS)
            scopeClose.get(5, TimeUnit.SECONDS)

            assertEquals(1, resourceAttempts.get())
            assertEquals(1, probeAttempts.get())
            assertEquals(1, remainingAttempts.get())
            registration.close()
            scope.close()
            assertEquals(1, resourceAttempts.get())
            assertEquals(1, probeAttempts.get())
            assertEquals(1, remainingAttempts.get())
        } finally {
            allowReentry.countDown()
            allowResourceReturn.countDown()
            // 两处内部条件等待均可中断；回归失败时也必须回收工作线程。
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `fatal errors are propagated and the resource can still be retried`() {
        val log = mutableListOf<String>()
        val scope = PluginResourceScope()
        val fatal = object : AutoCloseable {
            var attempts = 0

            override fun close() {
                attempts += 1
                log += "fatal"
                if (attempts == 1) throw FatalError("致命错误不能被吞掉")
            }
        }
        val other = RecordingResource("other", log)
        scope.own(other)
        scope.own(fatal)

        val thrown = assertThrows(FatalError::class.java) { scope.close() }
        assertEquals("致命错误不能被吞掉", thrown.message)
        assertEquals(1, fatal.attempts)
        assertFalse(other.closed)

        // 致命错误中断本轮，但状态已恢复；再次 close 可继续释放。
        scope.close()
        assertEquals(2, fatal.attempts)
        assertTrue(other.closed)
    }
}
