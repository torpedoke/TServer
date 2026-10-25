package tserver.web.transport

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RequestDispatcherTest {
    @Test
    fun `queue full and stopping are reported to the running task`() {
        RequestDispatcher(1, 1, "dispatcher-test").use { dispatcher ->
            val firstStarted = CountDownLatch(1)
            val release = CountDownLatch(1)
            val admissions = CopyOnWriteArrayList<RequestDispatcher.Admission>()

            val first = Runnable {
                firstStarted.countDown()
                release.await(5, TimeUnit.SECONDS)
                admissions += dispatcher.currentAdmission()
            }
            val second = Runnable { admissions += dispatcher.currentAdmission() }
            val third = Runnable { admissions += dispatcher.currentAdmission() }

            dispatcher.execute(first)
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS), "第一个任务应占用唯一工作线程")
            dispatcher.execute(second)
            // 工作线程被占用且队列容量为 1：第三个任务只能走拒绝路径。
            dispatcher.execute(third)

            assertTrue(waitUntil { admissions.count { it == RequestDispatcher.Admission.QUEUE_FULL } == 1 })

            release.countDown()
            assertTrue(waitUntil { admissions.size == 3 })
            assertEquals(2, admissions.count { it == RequestDispatcher.Admission.ACCEPTED })

            dispatcher.stopAccepting()
            dispatcher.execute(Runnable { admissions += dispatcher.currentAdmission() })
            assertTrue(waitUntil { admissions.any { it == RequestDispatcher.Admission.STOPPING } })
        }
    }

    @Test
    fun `close is idempotent and releases worker threads`() {
        val dispatcher = RequestDispatcher(2, 4, "dispatcher-test-close")
        val ran = CountDownLatch(1)
        dispatcher.execute(Runnable { ran.countDown() })
        assertTrue(ran.await(5, TimeUnit.SECONDS))
        dispatcher.close()
        dispatcher.close()
    }

    private fun waitUntil(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }
}
