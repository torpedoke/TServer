package tserver.headless.official115

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class Official115HostingAttemptTest {
    @Test
    fun `closing during mod loading prevents its late host action from opening resources`() {
        val hosting = Official115HostingAttempt()
        val workers = Executors.newFixedThreadPool(2)
        val loading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val openedResources = AtomicBoolean()
        try {
            val lateHost = workers.submit<Boolean> {
                loading.countDown()
                assertTrue(closed.await(5, TimeUnit.SECONDS))
                hosting.open { openedResources.set(true); true }
            }
            val close = workers.submit<Boolean> {
                assertTrue(loading.await(5, TimeUnit.SECONDS))
                hosting.beginClose().also { closed.countDown() }
            }
            assertFalse(close.get(5, TimeUnit.SECONDS), "No native host action had started")
            assertFalse(lateHost.get(5, TimeUnit.SECONDS))
            assertFalse(openedResources.get(), "Late loading must not create a listener after cleanup")
            assertFalse(hosting.beginClose())
        } finally {
            closed.countDown()
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `closing waits for native hosting to finish before deciding whether to disconnect`() {
        val hosting = Official115HostingAttempt()
        val workers = Executors.newFixedThreadPool(2)
        val hostingStarted = CountDownLatch(1)
        val finishHosting = CountDownLatch(1)
        val closeStarted = CountDownLatch(1)
        try {
            val host = workers.submit<Boolean> {
                hosting.open {
                    hostingStarted.countDown()
                    assertTrue(finishHosting.await(5, TimeUnit.SECONDS))
                    true
                }
            }
            assertTrue(hostingStarted.await(5, TimeUnit.SECONDS))
            val close = workers.submit<Boolean> {
                closeStarted.countDown()
                hosting.beginClose()
            }
            assertTrue(closeStarted.await(5, TimeUnit.SECONDS))
            assertThrows(TimeoutException::class.java) { close.get(50, TimeUnit.MILLISECONDS) }
            finishHosting.countDown()
            assertTrue(host.get(5, TimeUnit.SECONDS))
            assertTrue(close.get(5, TimeUnit.SECONDS), "An in-flight host must remain a cleanup obligation")
            assertTrue(hosting.beginClose(), "Cleanup cannot disappear until disconnect succeeds")
            hosting.disconnected()
            assertFalse(hosting.beginClose())
        } finally {
            finishHosting.countDown()
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `throwing native hosting still requires official disconnect`() {
        val hosting = Official115HostingAttempt()
        val failure = IOException("Native host failed after opening a socket")
        assertSame(failure, assertThrows(IOException::class.java) { hosting.open { throw failure } })
        assertTrue(hosting.beginClose())
        hosting.disconnected()
        assertFalse(hosting.beginClose())
    }

    @Test
    fun `unsuccessful native host return still requires official disconnect`() {
        val hosting = Official115HostingAttempt()
        assertFalse(hosting.open { false })
        assertTrue(hosting.beginClose())
    }

    @Test
    fun `successful disconnect is idempotent and does not reopen the closed lifecycle`() {
        val hosting = Official115HostingAttempt()
        assertTrue(hosting.open { true })
        assertTrue(hosting.beginClose())
        hosting.disconnected()
        hosting.disconnected()
        assertFalse(hosting.beginClose())
        val reopened = AtomicBoolean()
        assertFalse(hosting.open { reopened.set(true); true })
        assertFalse(reopened.get())
    }
}
