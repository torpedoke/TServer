package tserver.runtime.io

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import tserver.api.io.CallbackSubmission
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetFailure
import tserver.api.io.CallbackTargetResult
import tserver.api.io.CallbackTargets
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
import tserver.api.io.TaskTicket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ManagedIoRuntimeTest {
    @Test
    fun `accepted task delivers its value once on the orchestration thread`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 2))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val delivered = CopyOnWriteArrayList<IoResult>()
            val deliveredOn = CopyOnWriteArrayList<String>()
            val sink = targetOf(owner.callbacks).sink(object : HostCallback<IoResult> {
                override fun handle(value: IoResult) {
                    delivered += value
                    deliveredOn += Thread.currentThread().name
                }
            })
            val submission = owner.submit(options(), sink) { IoValue.Text("ok") }
            assertInstanceOf(IoSubmission.Accepted::class.java, submission)

            drainUntil(it) { delivered.size >= 1 }
            assertEquals(IoResult.Completed(IoValue.Text("ok")), delivered.single())
            assertEquals(Thread.currentThread().name, deliveredOn.single())
            assertEquals(
                TaskDeliveryState.EXECUTED,
                (submission as IoSubmission.Accepted).ticket.snapshot().delivery,
            )
            assertEquals(0, it.stats().running)
            assertEquals(0, it.stats().callbackSlots)
            assertEquals(0, it.stats().reservedBytes)
        }
    }

    @Test
    fun `reentrant lease revocation settles an in-flight callback exactly once`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            lateinit var owner: ManagedIoOwner
            owner = it.owner("plugin-a") {
                if (owner.state.inFlightCallbacks.isNotEmpty()) {
                    owner.beginClose()
                    false
                } else {
                    true
                }
            }
            val delivered = CopyOnWriteArrayList<IoResult>()
            owner.submit(options(), collectingSink(targetOf(owner.callbacks), delivered)) { IoValue.Text("late") }

            drainUntil(it) { it.stats().callbackSlots == 0 && it.stats().droppedCallbacks == 1L }
            assertTrue(delivered.isEmpty())
            assertEquals(0, it.stats().callbackSlots)
            assertEquals(0L, it.stats().reservedBytes)
            assertEquals(0, it.stats().running)
            assertEquals(IoOwnerState.CLOSED, owner.pollClose())
        }
    }

    @Test
    fun `queued task can be cancelled before start`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val target = targetOf(owner.callbacks)
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val delivered = CopyOnWriteArrayList<IoResult>()
            val blocker = owner.submit(options("blocker"), collectingSink(target, delivered)) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                IoValue.Text("blocker")
            }
            assertInstanceOf(IoSubmission.Accepted::class.java, blocker)
            assertTrue(started.await(5, TimeUnit.SECONDS))

            val second = owner.submit(options("second"), collectingSink(target, delivered)) {
                IoValue.Text("second")
            } as IoSubmission.Accepted
            assertEquals(CancellationRequest.REQUESTED, second.ticket.requestCancellation())
            assertEquals(TaskExecutionState.FINISHED, second.ticket.snapshot().execution)
            assertEquals(CancellationRequest.ALREADY_TERMINAL, second.ticket.requestCancellation())

            release.countDown()
            drainUntil(it) { delivered.size >= 2 }
            assertEquals(IoResult.CancelledBeforeStart, delivered.first())
            assertEquals(IoResult.Completed(IoValue.Text("blocker")), delivered.last())
            assertEquals(1, it.stats().cancelledBeforeStart)
        }
    }

    @Test
    fun `running task receives a cooperative cancellation signal`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val delivered = CopyOnWriteArrayList<IoResult>()
            val started = CountDownLatch(1)
            val submission = owner.submit(options("spin"), collectingSink(targetOf(owner.callbacks), delivered)) { signal ->
                started.countDown()
                while (!signal.requested) Thread.onSpinWait()
                IoValue.Text("stopped")
            } as IoSubmission.Accepted
            assertTrue(started.await(5, TimeUnit.SECONDS))
            awaitExecution(submission.ticket, TaskExecutionState.RUNNING)

            assertEquals(CancellationRequest.REQUESTED, submission.ticket.requestCancellation())
            drainUntil(it) { delivered.size >= 1 }
            assertEquals(IoResult.Completed(IoValue.Text("stopped")), delivered.single())
            assertEquals(TaskDeliveryState.EXECUTED, submission.ticket.snapshot().delivery)
        }
    }

    @Test
    fun `queued task times out as cancelled before start across nanoTime wraparound`() {
        val now = AtomicLong(Long.MAX_VALUE - 1_000_000)
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1), clock = { now.get() })
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val target = targetOf(owner.callbacks)
            val delivered = CopyOnWriteArrayList<IoResult>()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            owner.submit(options("blocker", timeoutMillis = 60_000), collectingSink(target, delivered)) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                IoValue.Text("blocker")
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))

            owner.submit(options("short", timeoutMillis = 1), collectingSink(target, delivered)) {
                IoValue.Text("never")
            }
            now.addAndGet(5_000_000)

            it.drainCallbacks(maxCallbacks = 32, maxNanos = 50_000_000)
            assertEquals(IoResult.CancelledBeforeStart, delivered.single())
            assertEquals(1, it.stats().timedOutQueued)

            release.countDown()
            drainUntil(it) { delivered.size >= 2 }
            assertEquals(IoResult.Completed(IoValue.Text("blocker")), delivered.last())
        }
    }

    @Test
    fun `timed out running task reports outcome unknown exactly once`() {
        val now = AtomicLong(0)
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1), clock = { now.get() })
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val delivered = CopyOnWriteArrayList<IoResult>()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val submission = owner.submit(
                options("slow", timeoutMillis = 50),
                collectingSink(targetOf(owner.callbacks), delivered),
            ) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                IoValue.Text("late")
            } as IoSubmission.Accepted
            assertTrue(started.await(5, TimeUnit.SECONDS))
            awaitExecution(submission.ticket, TaskExecutionState.RUNNING)
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(500))

            assertEquals(IoRuntimeState.RUNNING, it.advanceLifecycle())
            assertEquals(1, it.stats().timedOutRunning)
            assertTrue(it.stats().reservedBytes > 0)
            it.drainCallbacks(maxCallbacks = 32, maxNanos = 50_000_000)
            assertEquals(IoResult.OutcomeUnknown(submission.ticket.id), delivered.single())

            release.countDown()
            awaitStats(it) { stats -> stats.running == 0 }
            it.drainCallbacks(maxCallbacks = 32, maxNanos = 50_000_000)
            assertEquals(1, delivered.size)
            assertEquals(1, it.stats().lateCompletions)
            assertEquals(0, it.stats().callbackSlots)
            assertEquals(0, it.stats().reservedBytes)
        }
    }

    @Test
    fun `oversized result never reaches the handler as a payload`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val delivered = CopyOnWriteArrayList<IoResult>()
            owner.submit(options(maxResultBytes = 8), collectingSink(targetOf(owner.callbacks), delivered)) {
                IoValue.Text("x".repeat(64))
            }
            drainUntil(it) { delivered.size >= 1 }
            val failure = assertInstanceOf(IoResult.Failed::class.java, delivered.single())
            assertEquals(IoFailure.RESULT_BUDGET_EXCEEDED, failure.reason)
            assertEquals(0, it.stats().reservedBytes)
        }
    }

    @Test
    fun `work failure maps to execution failed and releases budget`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val delivered = CopyOnWriteArrayList<IoResult>()
            owner.submit(options(), collectingSink(targetOf(owner.callbacks), delivered)) { error("boom") }
            drainUntil(it) { delivered.size >= 1 }
            val failure = assertInstanceOf(IoResult.Failed::class.java, delivered.single())
            assertEquals(IoFailure.EXECUTION_FAILED, failure.reason)
            assertEquals(0, it.stats().reservedBytes)
        }
    }

    @Test
    fun `handler failure is contained and later callbacks still run`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val target = targetOf(owner.callbacks)
            val delivered = CopyOnWriteArrayList<IoResult>()
            owner.submit(options("throws"), target.sink(object : HostCallback<IoResult> {
                override fun handle(value: IoResult) = error("handler failed")
            })) { IoValue.Text("first") }
            owner.submit(options("after"), collectingSink(target, delivered)) { IoValue.Text("second") }

            drainUntil(it) { delivered.size >= 1 }
            assertEquals(IoResult.Completed(IoValue.Text("second")), delivered.single())
            assertEquals(1, it.stats().failedCallbacks)
            assertEquals(0, it.stats().callbackSlots)
        }
    }

    @Test
    fun `callback slot rejection does not leak quota`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1, maxCallbacksPerOwner = 2))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val target = targetOf(owner.callbacks)
            val delivered = CopyOnWriteArrayList<IoResult>()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            owner.submit(options("blocker"), collectingSink(target, delivered)) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                owner.submit(options("first"), collectingSink(target, delivered)) { IoValue.Null },
            )
            val rejected = owner.submit(options("second"), collectingSink(target, delivered)) { IoValue.Null }
            assertEquals(IoFailure.QUEUE_FULL, assertInstanceOf(IoSubmission.Rejected::class.java, rejected).reason)

            release.countDown()
            drainUntil(it) { delivered.size >= 2 }
            assertEquals(0, it.stats().callbackSlots)
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                owner.submit(options("third"), collectingSink(target, delivered)) { IoValue.Null },
            )
            drainUntil(it) { delivered.size >= 3 }
            assertEquals(1, it.stats().rejected)
        }
    }

    @Test
    fun `result byte budget is reserved up front and released after delivery`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1, maxReservedBytesPerOwner = 100))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val target = targetOf(owner.callbacks)
            val delivered = CopyOnWriteArrayList<IoResult>()
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                owner.submit(options(maxResultBytes = 60), collectingSink(target, delivered)) { IoValue.Null },
            )
            val rejected = owner.submit(options(maxResultBytes = 60), collectingSink(target, delivered)) {
                IoValue.Null
            }
            assertEquals(
                IoFailure.RESULT_BUDGET_EXCEEDED,
                assertInstanceOf(IoSubmission.Rejected::class.java, rejected).reason,
            )

            drainUntil(it) { delivered.size >= 1 }
            assertEquals(0, it.stats().reservedBytes)
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                owner.submit(options(maxResultBytes = 60), collectingSink(target, delivered)) { IoValue.Null },
            )
        }
    }

    @Test
    fun `callbacks rotate between leases`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(maxCallbacksPerOwnerPerTurn = 1))
        runtime.use {
            val order = CopyOnWriteArrayList<String>()
            val owners = listOf("plugin-a", "plugin-b").map { id -> id to it.owner(id) { true } }
            owners.forEach { (id, owner) ->
                repeat(2) { round ->
                    val queued = owner.post(targetOf(owner.callbacks), IoValue.Text("$id-$round")) { value ->
                        order += (value as IoValue.Text).value
                    }
                    assertInstanceOf(CallbackSubmission.Queued::class.java, queued)
                }
            }
            drainUntil(it) { order.size >= 4 }
            assertEquals(listOf("plugin-a-0", "plugin-b-0", "plugin-a-1", "plugin-b-1"), order.toList())
        }
    }

    @Test
    fun `foreign lease target is rejected`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig())
        runtime.use {
            val ownerA = it.owner("plugin-a") { true }
            val ownerB = it.owner("plugin-b") { true }
            val foreign = targetOf(ownerA.callbacks)
            val submission = ownerB.submit(options(), foreign.sink(object : HostCallback<IoResult> {
                override fun handle(value: IoResult) = Unit
            })) { IoValue.Null }
            assertEquals(IoFailure.STALE_TARGET, assertInstanceOf(IoSubmission.Rejected::class.java, submission).reason)
            assertEquals(1, it.stats().rejected)
        }
    }

    @Test
    fun `capture is rejected on the wrong thread and after revoke`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig())
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val failure = AtomicReference<CallbackTargetResult>()
            Thread { failure.set(owner.callbacks.currentRoom()) }.apply { start(); join(5000) }
            assertEquals(
                CallbackTargetFailure.WRONG_THREAD,
                assertInstanceOf(CallbackTargetResult.Rejected::class.java, failure.get()).reason,
            )

            val sink = targetOf(owner.callbacks).sink(object : HostCallback<IoResult> {
                override fun handle(value: IoResult) = Unit
            })
            assertEquals(IoOwnerState.CLOSED, owner.beginClose())
            assertEquals(
                CallbackTargetFailure.OWNER_CLOSED,
                assertInstanceOf(CallbackTargetResult.Rejected::class.java, owner.callbacks.application()).reason,
            )
            assertEquals(
                IoFailure.OWNER_CLOSED,
                assertInstanceOf(
                    IoSubmission.Rejected::class.java,
                    owner.submit(options(), sink) { IoValue.Null },
                ).reason,
            )
        }
    }

    @Test
    fun `closing drops pending deliveries and reports closed without blocking`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val delivered = CopyOnWriteArrayList<IoResult>()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            owner.submit(options("blocker"), collectingSink(targetOf(owner.callbacks), delivered)) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            owner.submit(options("queued"), collectingSink(targetOf(owner.callbacks), delivered)) { IoValue.Null }

            assertEquals(IoRuntimeState.DRAINING, it.beginClose(deadlineMillis = 5_000))
            it.drainCallbacks(maxCallbacks = 32, maxNanos = 50_000_000)
            assertTrue(delivered.isEmpty())
            assertTrue(it.stats().droppedCallbacks >= 1)

            release.countDown()
            awaitStats(it) { stats -> stats.state == IoRuntimeState.CLOSED }
            it.drainCallbacks(maxCallbacks = 32, maxNanos = 50_000_000)
            assertTrue(delivered.isEmpty())
            assertEquals(IoRuntimeState.CLOSED, it.pollClose())
            assertEquals(0, it.stats().callbackSlots)
            assertEquals(0, it.stats().reservedBytes)
        }
    }

    @Test
    fun `close deadline reports cleanup failed while work is still running`() {
        val now = AtomicLong(0)
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1), clock = { now.get() })
        try {
            val owner = runtime.owner("plugin-a") { true }
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            owner.submit(options("stuck"), collectingSink(targetOf(owner.callbacks), CopyOnWriteArrayList())) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertEquals(IoRuntimeState.DRAINING, runtime.beginClose(deadlineMillis = 10))
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(50))
            assertEquals(IoRuntimeState.CLEANUP_FAILED, runtime.pollClose())
            release.countDown()
            awaitStats(runtime) { stats -> stats.running == 0 }
        } finally {
            runtime.close()
        }
    }

    @Test
    fun `lease revocation drains only its own callbacks`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val ownerA = it.owner("plugin-a") { true }
            val ownerB = it.owner("plugin-b") { true }
            val deliveredA = CopyOnWriteArrayList<IoResult>()
            val deliveredB = CopyOnWriteArrayList<IoResult>()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            ownerA.submit(options("blocker"), collectingSink(targetOf(ownerA.callbacks), deliveredA)) {
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                IoValue.Null
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            ownerA.submit(options("queued-a"), collectingSink(targetOf(ownerA.callbacks), deliveredA)) { IoValue.Null }
            ownerB.submit(options("queued-b"), collectingSink(targetOf(ownerB.callbacks), deliveredB)) {
                IoValue.Text("b")
            }

            assertEquals(IoOwnerState.DRAINING, ownerA.beginClose())
            release.countDown()
            drainUntil(it) { deliveredB.size >= 1 }
            assertEquals(IoResult.Completed(IoValue.Text("b")), deliveredB.single())
            assertTrue(deliveredA.isEmpty())
            assertEquals(IoOwnerState.CLOSED, ownerA.pollClose())
            assertEquals(0, it.stats().reservedBytes)
        }
    }

    private fun options(
        label: String = "task",
        timeoutMillis: Long = 10_000,
        maxResultBytes: Int = 4096,
    ) = IoOptions(label, timeoutMillis, maxResultBytes)

    @Test
    fun `fatal worker error settles internal state before propagating`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val delivered = CopyOnWriteArrayList<IoResult>()
            owner.submit(options("fatal"), collectingSink(targetOf(owner.callbacks), delivered)) {
                throw OutOfMemoryError("fake")
            }

            drainUntil(it) { delivered.size >= 1 }
            val failed = assertInstanceOf(IoResult.Failed::class.java, delivered.single())
            assertEquals(IoFailure.INTERNAL, failed.reason)
            assertEquals(0, it.stats().running)
            assertEquals(0, it.stats().callbackSlots)
        }
    }

    @Test
    fun `lease revocation signals running work before dropping its result`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val started = CountDownLatch(1)
            val stopped = CountDownLatch(1)
            val handled = CopyOnWriteArrayList<IoResult>()
            val submission = owner.submit(options("cooperative-close"), collectingSink(targetOf(owner.callbacks), handled)) { signal ->
                started.countDown()
                while (!signal.requested) Thread.onSpinWait()
                stopped.countDown()
                IoValue.Text("must not be delivered")
            } as IoSubmission.Accepted
            assertTrue(started.await(5, TimeUnit.SECONDS))

            assertEquals(IoOwnerState.DRAINING, owner.beginClose())
            assertTrue(stopped.await(5, TimeUnit.SECONDS))
            awaitStats(it) { stats -> stats.running == 0 }
            assertEquals(IoOwnerState.CLOSED, owner.pollClose())
            assertEquals(TaskExecutionState.FINISHED, submission.ticket.snapshot().execution)
            assertEquals(TaskDeliveryState.DROPPED, submission.ticket.snapshot().delivery)
            assertTrue(handled.isEmpty())
            assertEquals(0, it.stats().reservedBytes)
        }
    }

    @Test
    fun `a lease cannot exceed its callback share in one drain`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(maxCallbacksPerOwnerPerTurn = 2))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val target = targetOf(owner.callbacks)
            val handled = CopyOnWriteArrayList<IoValue>()
            repeat(3) { index ->
                owner.post(target, IoValue.Int64(index.toLong())) { handled += it }
            }

            assertEquals(2, it.drainCallbacks(maxCallbacks = 32, maxNanos = 50_000_000))
            assertEquals(listOf<IoValue>(IoValue.Int64(0), IoValue.Int64(1)), handled.toList())
            assertEquals(1, it.stats().callbackSlots)
            assertEquals(1, it.drainCallbacks(maxCallbacks = 32, maxNanos = 50_000_000))
            assertEquals(3, handled.size)
            assertEquals(0, it.stats().callbackSlots)
        }
    }

    @Test
    fun `close releases queued callback slots without invoking handlers`() {
        val runtime = ManagedIoRuntime(IoRuntimeConfig(workerCount = 1))
        runtime.use {
            val owner = it.owner("plugin-a") { true }
            val handled = CopyOnWriteArrayList<IoValue>()
            assertInstanceOf(
                CallbackSubmission.Queued::class.java,
                owner.post(targetOf(owner.callbacks), IoValue.Int64(1)) { handled += it },
            )

            assertEquals(IoRuntimeState.CLOSED, it.beginClose(deadlineMillis = 5_000))
            assertEquals(0, it.stats().callbackSlots)
            assertEquals(0L, it.stats().reservedBytes)
            assertEquals(1L, it.stats().droppedCallbacks)
            assertEquals(0, it.drainCallbacks())
            assertTrue(handled.isEmpty())
        }
    }

    private fun targetOf(targets: CallbackTargets): CallbackTarget =
        assertInstanceOf(CallbackTargetResult.Captured::class.java, targets.application()).target

    private fun collectingSink(target: CallbackTarget, into: MutableList<IoResult>): CompletionSink<IoResult> =
        target.sink(object : HostCallback<IoResult> {
            override fun handle(value: IoResult) {
                into += value
            }
        })

    private fun drainUntil(
        runtime: ManagedIoRuntime,
        budgetMillis: Long = 5_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        while (System.nanoTime() < deadline) {
            runtime.drainCallbacks(maxCallbacks = 32, maxNanos = 50_000_000)
            if (condition()) return
            Thread.sleep(1)
        }
        fail<Unit>("等待 IO 回投超时")
    }

    private fun awaitExecution(ticket: TaskTicket, state: TaskExecutionState, budgetMillis: Long = 5_000) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        while (System.nanoTime() < deadline) {
            if (ticket.snapshot().execution == state) return
            Thread.sleep(1)
        }
        fail<Unit>("任务未进入 $state")
    }

    private fun awaitStats(
        runtime: ManagedIoRuntime,
        budgetMillis: Long = 5_000,
        condition: (IoRuntimeStats) -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMillis)
        while (System.nanoTime() < deadline) {
            if (condition(runtime.stats())) return
            Thread.sleep(1)
        }
        fail<Unit>("运行时统计未满足条件")
    }
}
