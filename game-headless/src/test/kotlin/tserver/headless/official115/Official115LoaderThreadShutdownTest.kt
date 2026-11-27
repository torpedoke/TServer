package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class Official115LoaderThreadShutdownTest {
    @Test fun `loader shutdown interrupts a cooperatively blocked helper`() {
        val loader = object : ClassLoader(null) {}
        val started = CountDownLatch(1)
        val helper = thread(start = true, isDaemon = true, contextClassLoader = loader,
            name = "official115-cooperative-helper") {
            started.countDown()
            try { CountDownLatch(1).await() } catch (_: InterruptedException) { }
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))

        assertTrue(stopLoaderThreads(loader, gracefulMillis = 50, interruptGraceMillis = 500).isEmpty())
        assertFalse(helper.isAlive)
    }

    @Test fun `loader shutdown reports a stubborn owned thread without touching another class loader`() {
        val loader = object : ClassLoader(null) {}
        val otherLoader = object : ClassLoader(null) {}
        val ownedStarted = CountDownLatch(1)
        val otherStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val owned = thread(start = true, isDaemon = true, contextClassLoader = loader, name = "official115-stubborn-helper") {
            ownedStarted.countDown()
            while (release.count > 0) {
                try { release.await() } catch (_: InterruptedException) { }
            }
        }
        val other = thread(start = true, isDaemon = true, contextClassLoader = otherLoader, name = "unrelated-helper") {
            otherStarted.countDown()
            while (release.count > 0) {
                try { release.await() } catch (_: InterruptedException) { }
            }
        }
        try {
            assertTrue(ownedStarted.await(2, TimeUnit.SECONDS))
            assertTrue(otherStarted.await(2, TimeUnit.SECONDS))
            val remaining = stopLoaderThreads(loader, gracefulMillis = 50, interruptGraceMillis = 200)
            assertEquals(listOf(owned), remaining)
            assertFalse(other.isInterrupted)
        } finally {
            release.countDown()
            owned.interrupt()
            other.interrupt()
            owned.join(2_000)
            other.join(2_000)
        }
    }
}
