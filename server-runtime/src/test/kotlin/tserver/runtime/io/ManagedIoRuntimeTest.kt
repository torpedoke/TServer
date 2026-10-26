package tserver.runtime.io

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.io.CallbackSubmission
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetFailure
import tserver.api.io.CallbackTargetResult
import tserver.api.io.CancellationRequest
import tserver.api.io.CompletionSink
import tserver.api.io.HostCallback
import tserver.api.io.IoFailure
import tserver.api.io.IoOptions
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.io.TaskDeliveryState
import tserver.api.io.TaskExecutionState
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger

/**
 * I1 有界调度与回投的确定性测试：worker 用 CountDownLatch 阻塞，
 * 期限用注入时钟推进，测试不依赖真实等待时间。
 */
class ManagedIoRuntimeTest {
    private val clock = AtomicLong(1_000_000)
    private val testThread = Thread.currentThread()
    private val logger: Logger = Logger.getLogger("managed-io-test").apply { level = Level.OFF }
    private var runtime: ManagedIoRuntime? = null

    @AfterEach
    fun tearDown() {
        runtime?.close()
        runtime = null
    }

    @Test
    fun `completed task delivers exactly one result on the coordinator thread`() {
        val io = newRuntime()
        val lease = io.owner("lease-a")
        val recorder = Recorder()

        val submission = lease.submit(taskOptions("query"), recorder.sink(lease)) { IoValue.Int64(42) }
        val ticket = assertInstanceOf(IoSubmission.Accepted::class.java, submission).ticket

        drainUntil(io, recorder, 1)

        assertEquals(listOf<IoResult>(IoResult.Completed(IoValue.Int64(42))), recorder.results)
        assertEquals(listOf(testThread), recorder.threads)
        assertEquals(TaskExecutionState.FINISHED, ticket.snapshot().execution)
        assertEquals(TaskDeliveryState.EXECUTED, ticket.snapshot().delivery)
        val snapshot = io.snapshot()
        assertEquals(1, snapshot.completedTasks)
        assertEquals(0, snapshot.reservedCallbacks)
        assertEquals(0, snapshot.reservedBytes)
        assertEquals(0, snapshot.runningTasks)
        assertEquals(0, snapshot.queuedTasks)
    }

    @Test
    fun `result over budget fails instead of delivering the value`() {
        val io = newRuntime()
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val options = IoOptions(label = "big", responseTimeoutMillis = 5_000, maxResultBytes = 16)

        lease.submit(options, recorder.sink(lease)) { IoValue.Text("x".repeat(64)) }
        drainUntil(io, recorder, 1)

        val result = assertInstanceOf(IoResult.Failed::class.java, recorder.results.single())
        assertEquals(IoFailure.RESULT_BUDGET_EXCEEDED, result.reason)
        assertEquals(0, io.snapshot().reservedBytes)
    }

    @Test
    fun `per owner task limit rejects new work while the worker is busy`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1, maxTasksPerOwner = 1))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            lease.submit(taskOptions("block"), sink) { _ ->
                started.countDown()
                release.await()
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))

            assertEquals(
                IoFailure.QUEUE_FULL,
                assertInstanceOf(
                    IoSubmission.Rejected::class.java,
                    lease.submit(taskOptions("second"), sink) { IoValue.Null },
                ).reason,
            )
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `callback slots are reserved at submission and released after delivery`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1, maxCallbacksPerOwner = 1))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            lease.submit(taskOptions("block"), sink) { _ ->
                started.countDown()
                release.await()
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(
                IoFailure.QUEUE_FULL,
                assertInstanceOf(
                    IoSubmission.Rejected::class.java,
                    lease.submit(taskOptions("second"), sink) { IoValue.Null },
                ).reason,
            )

            release.countDown()
            drainUntil(io, recorder, 1)

            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                lease.submit(taskOptions("third"), sink) { IoValue.Null },
            )
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `reserved result bytes are bounded per owner`() {
        val io = newRuntime(IoRuntimeConfig(maxReservedBytesPerOwner = 1_000))
        val lease = io.owner("lease-a")
        val sink = Recorder().sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                lease.submit(
                    IoOptions(label = "first", responseTimeoutMillis = 5_000, maxResultBytes = 400),
                    sink,
                ) { _ ->
                    started.countDown()
                    release.await()
                    IoValue.Null
                },
            )
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(
                IoFailure.RESULT_BUDGET_EXCEEDED,
                assertInstanceOf(
                    IoSubmission.Rejected::class.java,
                    lease.submit(
                        IoOptions(label = "second", responseTimeoutMillis = 5_000, maxResultBytes = 800),
                        sink,
                    ) { IoValue.Null },
                ).reason,
            )
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `post validates the payload and runs on the coordinator thread`() {
        val io = newRuntime()
        val lease = io.owner("lease-a")
        val target = captured(lease.callbacks.application())

        assertEquals(
            IoFailure.RESULT_BUDGET_EXCEEDED,
            assertInstanceOf(
                CallbackSubmission.Rejected::class.java,
                lease.post(target, IoValue.Text("y".repeat(70_000)), HostCallback { }),
            ).reason,
        )

        val values = Collections.synchronizedList(ArrayList<IoValue>())
        val threads = Collections.synchronizedList(ArrayList<Thread>())
        val queued = lease.post(target, IoValue.Int64(7)) { value ->
            threads += Thread.currentThread()
            values += value
        }
        assertInstanceOf(CallbackSubmission.Queued::class.java, queued)

        assertEquals(1, io.drainCallbacks())

        assertEquals(listOf<IoValue>(IoValue.Int64(7)), values)
        assertEquals(listOf(testThread), threads)
        assertEquals(0, io.snapshot().reservedCallbacks)
    }

    @Test
    fun `a failing handler does not stop the drain`() {
        val io = newRuntime()
        val lease = io.owner("lease-a")
        val target = captured(lease.callbacks.application())
        val values = Collections.synchronizedList(ArrayList<IoValue>())

        lease.post(target, IoValue.Int64(1)) { throw IllegalStateException("boom") }
        lease.post(target, IoValue.Int64(2)) { values += it }

        assertEquals(2, io.drainCallbacks())

        assertEquals(listOf<IoValue>(IoValue.Int64(2)), values)
        val snapshot = io.snapshot()
        assertEquals(1, snapshot.failedCallbacks)
        assertEquals(0, snapshot.reservedCallbacks)
    }

    @Test
    fun `target capture from another thread is rejected`() {
        val io = newRuntime()
        val lease = io.owner("lease-a")
        var result: CallbackTargetResult? = null
        val thread = Thread { result = lease.callbacks.currentRoom() }
        thread.start()
        thread.join(5_000)

        assertEquals(
            CallbackTargetFailure.WRONG_THREAD,
            assertInstanceOf(CallbackTargetResult.Rejected::class.java, result).reason,
        )
    }

    @Test
    fun `a sink from another lease is rejected`() {
        val io = newRuntime()
        val first = io.owner("lease-a")
        val second = io.owner("lease-b")
        val foreignSink = Recorder().sink(second)

        assertEquals(
            IoFailure.STALE_TARGET,
            assertInstanceOf(
                IoSubmission.Rejected::class.java,
                first.submit(taskOptions("x"), foreignSink) { IoValue.Null },
            ).reason,
        )
    }

    @Test
    fun `a plugin implemented target is rejected by the host token check`() {
        val io = newRuntime()
        val lease = io.owner("lease-a")
        val forged = object : CallbackTarget {}

        assertEquals(
            IoFailure.STALE_TARGET,
            assertInstanceOf(
                IoSubmission.Rejected::class.java,
                lease.submit(taskOptions("forged"), forged.sink(HostCallback { })) { IoValue.Null },
            ).reason,
        )
        assertEquals(
            IoFailure.STALE_TARGET,
            assertInstanceOf(
                CallbackSubmission.Rejected::class.java,
                lease.post(forged, IoValue.Null) { },
            ).reason,
        )
        assertEquals(0, io.drainCallbacks())
    }

    @Test
    fun `closing a lease rejects new work and drops queued tasks`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1, maxTasksPerOwner = 4))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            lease.submit(taskOptions("block"), sink) { _ ->
                started.countDown()
                release.await()
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val queued = lease.submit(taskOptions("queued"), sink) { IoValue.Null }
            val ticket = assertInstanceOf(IoSubmission.Accepted::class.java, queued).ticket

            lease.close()

            assertEquals(TaskDeliveryState.DROPPED, ticket.snapshot().delivery)
            assertEquals(TaskExecutionState.FINISHED, ticket.snapshot().execution)
            assertEquals(
                IoFailure.OWNER_CLOSED,
                assertInstanceOf(
                    IoSubmission.Rejected::class.java,
                    lease.submit(taskOptions("late"), sink) { IoValue.Null },
                ).reason,
            )
            assertEquals(
                CallbackTargetFailure.OWNER_CLOSED,
                assertInstanceOf(CallbackTargetResult.Rejected::class.java, lease.callbacks.application()).reason,
            )
            assertEquals(0, io.drainCallbacks())
            assertTrue(recorder.results.isEmpty())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `cancelling a queued task delivers CancelledBeforeStart once`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1, maxTasksPerOwner = 4))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            lease.submit(taskOptions("block"), sink) { _ ->
                started.countDown()
                release.await()
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val ticket = assertInstanceOf(
                IoSubmission.Accepted::class.java,
                lease.submit(taskOptions("queued"), sink) { IoValue.Null },
            ).ticket

            assertEquals(CancellationRequest.REQUESTED, ticket.requestCancellation())
            assertEquals(CancellationRequest.ALREADY_TERMINAL, ticket.requestCancellation())
            assertEquals(TaskExecutionState.FINISHED, ticket.snapshot().execution)

            await { recorder.size >= 1 || io.drainCallbacks() > 0 }
            drainUntil(io, recorder, 1)

            assertTrue(recorder.results.single() === IoResult.CancelledBeforeStart)
            assertEquals(1, io.snapshot().cancelledBeforeStartTasks)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `cancelling a running task signals it and keeps the task slot`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1, maxTasksPerOwner = 1))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val sawCancellation = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            val ticket = assertInstanceOf(
                IoSubmission.Accepted::class.java,
                lease.submit(taskOptions("running"), sink) { signal ->
                    started.countDown()
                    while (!signal.requested) Thread.sleep(1)
                    sawCancellation.countDown()
                    release.await()
                    IoValue.Null
                },
            ).ticket
            assertTrue(started.await(5, TimeUnit.SECONDS))

            assertEquals(CancellationRequest.REQUESTED, ticket.requestCancellation())
            assertTrue(sawCancellation.await(5, TimeUnit.SECONDS))
            assertEquals(TaskExecutionState.RUNNING, ticket.snapshot().execution)
            assertEquals(1, io.snapshot().runningTasks)
            assertEquals(
                IoFailure.QUEUE_FULL,
                assertInstanceOf(
                    IoSubmission.Rejected::class.java,
                    lease.submit(taskOptions("second"), sink) { IoValue.Null },
                ).reason,
            )
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a running timeout publishes OutcomeUnknown and never delivers twice`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            val ticket = assertInstanceOf(
                IoSubmission.Accepted::class.java,
                lease.submit(
                    IoOptions(label = "slow", responseTimeoutMillis = 1_000, maxResultBytes = 1_024),
                    sink,
                ) { _ ->
                    started.countDown()
                    release.await()
                    IoValue.Int64(1)
                },
            ).ticket
            assertTrue(started.await(5, TimeUnit.SECONDS))

            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(2_000))
            io.pollLifecycle()
            assertEquals(1, io.drainCallbacks())

            val unknown = assertInstanceOf(IoResult.OutcomeUnknown::class.java, recorder.results.single())
            assertEquals(ticket.id, unknown.ticketId)
            assertEquals(1, io.snapshot().timedOutRunningTasks)
            assertEquals(1, io.snapshot().runningTasks, "超时后物理任务仍占用执行预算")

            release.countDown()
            await { io.snapshot().runningTasks == 0 }
            assertEquals(0, io.drainCallbacks())
            assertEquals(1, recorder.size)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a queued timeout is cancelled before start and a running timeout is unknown`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1, maxTasksPerOwner = 4))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            lease.submit(
                IoOptions(label = "blocker", responseTimeoutMillis = 1_000, maxResultBytes = 1_024),
                sink,
            ) { _ ->
                started.countDown()
                release.await()
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val queued = lease.submit(
                IoOptions(label = "queued", responseTimeoutMillis = 1_000, maxResultBytes = 1_024),
                sink,
            ) { IoValue.Null }
            assertInstanceOf(IoSubmission.Accepted::class.java, queued)

            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(2_000))
            io.drainCallbacks()

            assertEquals(1, recorder.results.count { it is IoResult.OutcomeUnknown }, "结果为 ${recorder.results}")
            assertEquals(1, recorder.results.count { it === IoResult.CancelledBeforeStart }, "结果为 ${recorder.results}")
            assertEquals(1, io.snapshot().timedOutRunningTasks)
            assertEquals(1, io.snapshot().cancelledBeforeStartTasks)
            assertEquals(1, io.snapshot().runningTasks, "超时的物理任务仍占用执行预算")
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `each turn executes at most the configured batch and rotates leases`() {
        val io = newRuntime(
            IoRuntimeConfig(
                maxCallbacksPerTurn = 8,
                maxCallbacksPerOwnerPerTurn = 100,
                maxCallbackTurnNanos = Long.MAX_VALUE,
            ),
        )
        val first = io.owner("lease-a")
        val second = io.owner("lease-b")
        val order = Collections.synchronizedList(ArrayList<String>())
        val firstTarget = captured(first.callbacks.application())
        val secondTarget = captured(second.callbacks.application())
        repeat(5) { index -> first.post(firstTarget, IoValue.Int64(index.toLong())) { order += "a$index" } }
        repeat(5) { index -> second.post(secondTarget, IoValue.Int64(index.toLong())) { order += "b$index" } }

        assertEquals(8, io.drainCallbacks())
        assertEquals(2, io.drainCallbacks())
        assertEquals(
            listOf("a0", "b0", "a1", "b1", "a2", "b2", "a3", "b3", "a4", "b4"),
            order.toList(),
        )
    }

    @Test
    fun `per lease turn cap defers remaining callbacks to the next turn`() {
        val io = newRuntime(IoRuntimeConfig(maxCallbacksPerTurn = 8, maxCallbacksPerOwnerPerTurn = 2))
        val first = io.owner("lease-a")
        val second = io.owner("lease-b")
        val order = Collections.synchronizedList(ArrayList<String>())
        val firstTarget = captured(first.callbacks.application())
        val secondTarget = captured(second.callbacks.application())
        repeat(3) { index -> first.post(firstTarget, IoValue.Int64(index.toLong())) { order += "a$index" } }
        second.post(secondTarget, IoValue.Int64(0)) { order += "b0" }

        assertEquals(3, io.drainCallbacks())
        assertEquals(1, io.drainCallbacks())
        assertEquals(listOf("a0", "b0", "a1", "a2"), order.toList())
    }

    @Test
    fun `a blocked worker never blocks the coordinator`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val release = CountDownLatch(1)
        try {
            lease.submit(taskOptions("block"), recorder.sink(lease)) { _ ->
                release.await()
                IoValue.Null
            }
            val startedAt = System.nanoTime()
            assertEquals(0, io.drainCallbacks())
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue(elapsedMillis < 1_000, "编排线程不应等待后台任务，实际耗时 $elapsedMillis ms")
            assertEquals(1, io.snapshot().runningTasks + io.snapshot().queuedTasks)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `nano time wraparound does not expire fresh tasks`() {
        clock.set(Long.MAX_VALUE - 1_000_000)
        val io = newRuntime(IoRuntimeConfig(workerCount = 1, maxTasksPerOwner = 4))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            lease.submit(taskOptions("block"), sink) { _ ->
                started.countDown()
                release.await()
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            lease.submit(
                IoOptions(label = "wrapped", responseTimeoutMillis = 1_000, maxResultBytes = 1_024),
                sink,
            ) { IoValue.Null }

            // 让时钟越过 Long.MAX_VALUE：1 秒期限的任务不能被误判为已超时。
            clock.addAndGet(2_000_000)
            io.pollLifecycle()
            assertTrue(recorder.results.isEmpty(), "回绕后不应误判超时")

            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(1_000))
            io.drainCallbacks()
            assertEquals(1, recorder.results.count { it === IoResult.CancelledBeforeStart })
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `close terminates workers and refuses new leases`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 2))
        io.owner("lease-a")
        io.close()

        assertThrows(IllegalStateException::class.java) { io.owner("lease-b") }
        assertTrue(io.awaitTermination(5_000))
        assertFalse(io.snapshot().accepting)
        assertEquals(IoCloseState.CLOSED, io.pollClose())
    }

    @Test
    fun `begin close reports cleanup failed after the deadline without claiming closure`() {
        val io = newRuntime(IoRuntimeConfig(workerCount = 1, closeWaitMillis = 100))
        val lease = io.owner("lease-a")
        val recorder = Recorder()
        val sink = recorder.sink(lease)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        try {
            lease.submit(taskOptions("stuck"), sink) { _ ->
                started.countDown()
                release.await()
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(IoCloseState.DRAINING, io.beginClose(deadlineMillis = 100))
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(200))
            assertEquals(IoCloseState.CLEANUP_FAILED, io.pollClose())
            assertEquals(
                IoFailure.SERVICE_CLOSED,
                assertInstanceOf(
                    IoSubmission.Rejected::class.java,
                    lease.submit(taskOptions("late"), sink) { IoValue.Null },
                ).reason,
            )
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a captured target goes stale when its scope advances`() {
        val io = newRuntime()
        val lease = io.owner("lease-a")
        val room = captured(lease.callbacks.currentRoom())

        lease.state.advanceGeneration(ManagedIoRuntime.TargetKind.ROOM)

        assertEquals(
            IoFailure.OWNER_CLOSED,
            assertInstanceOf(
                CallbackSubmission.Rejected::class.java,
                lease.post(room, IoValue.Null) { },
            ).reason,
        )
        assertEquals(0, io.drainCallbacks())
    }

    // ------------------------------------------------------------- helpers

    private fun newRuntime(config: IoRuntimeConfig = IoRuntimeConfig()): ManagedIoRuntime =
        ManagedIoRuntime(config, { clock.get() }, logger).also { runtime = it }

    private fun taskOptions(label: String): IoOptions =
        IoOptions(label = label, responseTimeoutMillis = 60_000, maxResultBytes = 1_024)

    private fun captured(result: CallbackTargetResult): CallbackTarget = when (result) {
        is CallbackTargetResult.Captured -> result.target
        is CallbackTargetResult.Rejected -> throw AssertionError("目标未被捕获：${result.reason}")
    }

    private fun drainUntil(io: ManagedIoRuntime, recorder: Recorder, expected: Int) {
        await { recorder.size >= expected || io.drainCallbacks() >= expected }
        assertEquals(expected, recorder.size, "回投数量不符：${recorder.results}")
    }

    private fun await(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(1)
        }
        assertTrue(condition(), "等待条件超时")
    }

    private class Recorder {
        private val lockedResults = ArrayList<IoResult>()
        private val lockedThreads = ArrayList<Thread>()

        val results: List<IoResult> get() = synchronized(lockedResults) { ArrayList(lockedResults) }

        val threads: List<Thread> get() = synchronized(lockedThreads) { ArrayList(lockedThreads) }

        val size: Int get() = synchronized(lockedResults) { lockedResults.size }

        fun sink(owner: ManagedIoOwner): CompletionSink<IoResult> {
            val target = when (val result = owner.callbacks.application()) {
                is CallbackTargetResult.Captured -> result.target
                is CallbackTargetResult.Rejected -> throw AssertionError("目标未被捕获：${result.reason}")
            }
            return target.sink(
                HostCallback { value ->
                    synchronized(lockedThreads) { lockedThreads += Thread.currentThread() }
                    synchronized(lockedResults) { lockedResults += value }
                },
            )
        }
    }

}
