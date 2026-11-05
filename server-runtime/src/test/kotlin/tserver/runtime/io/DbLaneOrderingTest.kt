package tserver.runtime.io

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.io.*
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class DbLaneOrderingTest {
    @Test fun `one lane follows acceptance order across owners and all database workers`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val first = runtime.owner(true, { true })
            val second = runtime.owner(true, { true })
            val third = runtime.owner(true, { true })
            val blockers = fixture.blockDbWorkers(first)
            val order = ConcurrentLinkedQueue<Int>()
            val owners = listOf(first, third, second, first, second, third)
            val tickets = owners.mapIndexed { index, owner ->
                fixture.submit(owner, "shared", work = IoWork { order += index; IoValue.Null })
            }
            assertTrue(tickets.all { it.snapshot().execution == TaskExecution.QUEUED })
            assertTrue(tickets.zipWithNext().all { (before, after) -> before.snapshot().id < after.snapshot().id })

            blockers.forEach { it.gate.open() }
            fixture.awaitState("all same-lane tasks physically finish") {
                tickets.all { it.snapshot().execution == TaskExecution.FINISHED }
            }
            assertEquals(owners.indices.toList(), order.toList())
        } finally { fixture.close() }
    }

    @Test fun `a blocked lane does not hide other lanes even for the same owner`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val first = runtime.owner(true, { true })
            val second = runtime.owner(true, { true })
            val shared = fixture.block(first, "shared")
            val followed = AtomicBoolean(false)
            val follower = fixture.submit(second, "shared", work = IoWork {
                followed.set(true); IoValue.Null
            })
            val other = fixture.block(second, "other")
            val third = fixture.block(first, "third")

            assertEquals(3, runtime.stats().running)
            assertEquals(TaskExecution.QUEUED, follower.snapshot().execution)
            assertFalse(followed.get())
            assertEquals(TaskExecution.RUNNING, other.ticket.snapshot().execution)
            assertEquals(TaskExecution.RUNNING, third.ticket.snapshot().execution)

            shared.gate.open()
            fixture.awaitState("same-lane follower resumes after physical completion") {
                follower.snapshot().execution == TaskExecution.FINISHED
            }
            assertTrue(followed.get())
            assertEquals(TaskExecution.RUNNING, other.ticket.snapshot().execution)
            assertEquals(TaskExecution.RUNNING, third.ticket.snapshot().execution)
        } finally { fixture.close() }
    }

    @Test fun `queued cancellation advances the lane before its callback is drained`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val first = runtime.owner(true, { true })
            val second = runtime.owner(true, { true })
            val blockers = fixture.blockDbWorkers(first)
            val ran = AtomicBoolean(false)
            val replies = mutableListOf<IoResult>()
            val head = fixture.submit(first, "shared", sink = fixture.target(first).sink { replies += it },
                work = IoWork { ran.set(true); IoValue.Null })
            val follower = fixture.submit(second, "shared")

            assertTrue(head.cancel())
            assertEquals(TaskExecution.FINISHED, head.snapshot().execution)
            assertEquals(TaskDelivery.READY, head.snapshot().delivery)
            blockers.first().gate.open()
            fixture.awaitState("cancelled head no longer blocks its lane") {
                follower.snapshot().execution == TaskExecution.FINISHED
            }
            assertFalse(ran.get())
            assertTrue(replies.isEmpty())
            assertEquals(TaskDelivery.READY, head.snapshot().delivery)
            fixture.drainUntil { replies.isNotEmpty() }
            assertSame(IoResult.CancelledBeforeStart, replies.single())
            assertEquals(TaskDelivery.EXECUTED, head.snapshot().delivery)
            assertTrue(head.snapshot().cancellationRequested)
            assertFalse(head.cancel())
        } finally { fixture.close() }
    }

    @Test fun `queued expiry advances the lane without executing the expired work`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val first = runtime.owner(true, { true })
            val second = runtime.owner(true, { true })
            val blockers = fixture.blockDbWorkers(first)
            val ran = AtomicBoolean(false)
            val replies = mutableListOf<IoResult>()
            val head = fixture.submit(first, "shared", options = fixture.ioOptions.copy(timeoutMillis = 1),
                sink = fixture.target(first).sink { replies += it }, work = IoWork { ran.set(true); IoValue.Null })
            val follower = fixture.submit(second, "shared")

            fixture.now.set(2_000_000L)
            runtime.captureBoundary() // Expire without delivering the cancellation result.
            assertEquals(TaskExecution.FINISHED, head.snapshot().execution)
            assertEquals(TaskDelivery.READY, head.snapshot().delivery)
            blockers.first().gate.open()
            fixture.awaitState("expired head no longer blocks its lane") {
                follower.snapshot().execution == TaskExecution.FINISHED
            }
            assertFalse(ran.get())
            assertTrue(replies.isEmpty())
            fixture.drainUntil { replies.isNotEmpty() }
            assertSame(IoResult.CancelledBeforeStart, replies.single())
            assertEquals(TaskDelivery.EXECUTED, head.snapshot().delivery)
            assertTrue(head.snapshot().cancellationRequested)
        } finally { fixture.close() }
    }

    @Test fun `inactive head is dropped and reactivation cannot resurrect it`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val driver = runtime.owner(true, { true })
            val active = AtomicBoolean(true)
            val owner = runtime.owner(true, { active.get() })
            val blockers = fixture.blockDbWorkers(driver)
            val ran = AtomicBoolean(false)
            val replies = mutableListOf<IoResult>()
            val head = fixture.submit(owner, "shared", sink = fixture.target(owner).sink { replies += it },
                work = IoWork { ran.set(true); IoValue.Null })
            val follower = fixture.submit(driver, "shared")
            active.set(false)

            blockers.first().gate.open()
            fixture.awaitState("inactive head is removed and follower finishes") {
                follower.snapshot().execution == TaskExecution.FINISHED
            }
            assertEquals(TaskExecution.FINISHED, head.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, head.snapshot().delivery)
            active.set(true)
            val later = fixture.submit(owner, "shared")
            fixture.awaitState("reactivated owner can submit new work") {
                later.snapshot().execution == TaskExecution.FINISHED
            }
            runtime.drain()
            assertFalse(ran.get())
            assertTrue(replies.isEmpty())
            assertEquals(TaskDelivery.DROPPED, head.snapshot().delivery)
            assertFalse(head.cancel())
        } finally { fixture.close() }
    }

    @Test fun `stale match head is removed using the refreshed host scope`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val driver = runtime.owner(true, { true })
            val scope = AtomicReference(IoScope("room", 1L, 0L))
            val owner = runtime.owner(false, { true }, scope::get)
            val match = (owner.targets.currentMatch() as CallbackTargetResult.Captured).target
            val blockers = fixture.blockDbWorkers(driver)
            val ran = AtomicBoolean(false)
            val replies = mutableListOf<IoResult>()
            val head = fixture.submit(owner, "shared", sink = match.sink { replies += it },
                work = IoWork { ran.set(true); IoValue.Null })
            val follower = fixture.submit(driver, "shared")
            scope.set(IoScope("room", 1L, 1L))
            runtime.drain() // Workers only read the cached scope, never the host callback.

            blockers.first().gate.open()
            fixture.awaitState("current target can pass the stale queued head") {
                follower.snapshot().execution == TaskExecution.FINISHED
            }
            assertEquals(TaskExecution.FINISHED, head.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, head.snapshot().delivery)
            assertFalse(ran.get())
            assertTrue(replies.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun `queued owner revocation is visible before lock free close listeners run`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val driver = runtime.owner(true, { true })
            val owner = runtime.owner(true, { true })
            val blockers = fixture.blockDbWorkers(driver)
            val ran = AtomicBoolean(false)
            val head = fixture.submit(owner, "shared", work = IoWork { ran.set(true); IoValue.Null })
            val followerGate = fixture.gate("follower during close listener")
            val follower = fixture.submit(driver, "shared", work = IoWork { followerGate.block(); IoValue.Null })
            val progressedInListener = AtomicBoolean(false)
            owner.onServiceClose {
                blockers.first().gate.open()
                progressedInListener.set(followerGate.entered.await(5, TimeUnit.SECONDS))
            }

            owner.close()
            assertTrue(progressedInListener.get(), "close listener must not hold the IO lock")
            assertTrue(owner.isDrained())
            assertEquals(TaskExecution.FINISHED, head.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, head.snapshot().delivery)
            assertTrue(head.snapshot().cancellationRequested)
            assertFalse(head.cancel())
            assertFalse(ran.get())
            assertEquals(TaskExecution.RUNNING, follower.snapshot().execution)
            followerGate.open()
            val replacement = runtime.owner(true, { true })
            val later = fixture.submit(replacement, "shared")
            fixture.awaitState("new owner can reuse the revoked owner's lane") {
                later.snapshot().execution == TaskExecution.FINISHED
            }
            assertEquals(TaskDelivery.DROPPED, head.snapshot().delivery)
        } finally { fixture.close() }
    }

    @Test fun `unsampled new owner head blocks a sampled follower`() = assertUnsampledHead(true)

    @Test fun `unsampled existing owner head blocks a sampled follower`() = assertUnsampledHead(false)

    private fun assertUnsampledHead(createOwnerDuringSampling: Boolean) {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val host = Thread.currentThread()
            val headSampled = AtomicBoolean(false)
            fun createHeadOwner() = runtime.owner(true, {
                if (Thread.currentThread() !== host) headSampled.set(true)
                true
            })
            // Exercise both an already-registered older owner with no queued work and a new owner.
            val existingHeadOwner = if (createOwnerDuringSampling) null else createHeadOwner()
            val driver = runtime.owner(true, { true })
            val sampling = fixture.gate("active sampling")
            val sampleNext = AtomicBoolean(false)
            val sampled = runtime.owner(true, {
                if (Thread.currentThread() !== host && sampleNext.compareAndSet(true, false)) sampling.block()
                true
            })
            val sampledTarget = fixture.target(sampled)
            val blockers = fixture.blockDbWorkers(driver)
            // This task only arranges the active-owner snapshot; cancel it while that snapshot is in flight.
            val marker = fixture.submit(sampled, "marker", sink = sampledTarget.sink { })
            sampleNext.set(true)
            blockers.first().gate.open()
            sampling.awaitEntered()

            // These calls acquire the runtime lock while the worker is still inside active().
            assertEquals(2, runtime.stats().running)
            val headOwner = existingHeadOwner ?: createHeadOwner()
            val headGate = fixture.gate("new unsampled lane head")
            val head = fixture.submit(headOwner, "shared", work = IoWork { headGate.block(); IoValue.Null })
            val followerRan = AtomicBoolean(false)
            val follower = fixture.submit(sampled, "shared", sink = sampledTarget.sink { },
                work = IoWork { followerRan.set(true); IoValue.Null })
            assertTrue(head.snapshot().id < follower.snapshot().id)
            assertTrue(marker.cancel())
            sampling.open()

            headGate.awaitEntered()
            assertTrue(headSampled.get(), "an unsampled head must be retried, not run or discarded blindly")
            assertEquals(TaskExecution.RUNNING, head.snapshot().execution)
            assertEquals(TaskExecution.QUEUED, follower.snapshot().execution)
            assertFalse(followerRan.get())
            headGate.open()
            fixture.awaitState("sampled follower runs after the new head") {
                follower.snapshot().execution == TaskExecution.FINISHED
            }
            assertTrue(followerRan.get())
        } finally { fixture.close() }
    }

    @Test fun `worker cleanup after runtime close records cancellation before owner revocation`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val driver = runtime.owner(true, { true })
            val successor = runtime.owner(true, { true })
            val blockers = fixture.blockDbWorkers(driver)
            val ran = AtomicBoolean(false)
            val replied = AtomicBoolean(false)
            val queued = fixture.submit(successor, "shared", sink = fixture.target(successor).sink { replied.set(true) },
                work = IoWork { ran.set(true); IoValue.Null })
            val beforeRevocation = AtomicReference<TaskSnapshot?>()
            val revokedDuringListener = AtomicBoolean(true)
            val listenerFailure = AtomicReference<Throwable?>()
            driver.onServiceClose {
                try {
                    // runtime.closed is already true, but close() has not reached successor.close().
                    // Only this worker can leave its work; the other two remain physically blocked.
                    blockers.first().gate.open()
                    fixture.awaitState("worker removes queued task while the earlier owner close listener is active") {
                        queued.snapshot().execution == TaskExecution.FINISHED
                    }
                    revokedDuringListener.set(successor.revoked)
                    beforeRevocation.set(queued.snapshot())
                } catch (error: Throwable) { listenerFailure.set(error) }
            }

            runtime.close()
            assertNull(listenerFailure.get())
            val historical = requireNotNull(beforeRevocation.get())
            assertFalse(revokedDuringListener.get(), "the test must exercise worker cleanup, not successor.close")
            assertEquals(TaskExecution.FINISHED, historical.execution)
            assertEquals(TaskDelivery.DROPPED, historical.delivery)
            assertTrue(historical.cancellationRequested, "runtime closure must be recorded even before owner revocation")
            assertEquals(historical, queued.snapshot())
            assertTrue(successor.isDrained())
            assertEquals(2, runtime.stats().running)
            assertEquals(2L * fixture.ioOptions.maxResultBytes, runtime.stats().reservedBytes)
            assertFalse(ran.get())
            assertFalse(replied.get())
            assertFalse(queued.cancel())
            blockers.forEach { it.gate.open() }
            assertTrue(runtime.awaitTermination(5_000))
            assertEquals(IoRuntimeStats(0, 0, 0L, 0), runtime.stats())
            assertEquals(historical, queued.snapshot())
        } finally { fixture.close() }
    }

    @Test fun `runtime close preserves running lane resources and final ticket history`() {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val owner = runtime.owner(true, { true })
            val successor = runtime.owner(true, { true })
            val running = fixture.block(owner, "shared")
            val ran = AtomicBoolean(false)
            val replies = mutableListOf<IoResult>()
            val queued = fixture.submit(successor, "shared", sink = fixture.target(successor).sink { replies += it },
                work = IoWork { ran.set(true); IoValue.Null })

            runtime.close()
            assertFalse(runtime.awaitTermination(0))
            assertFalse(owner.isDrained())
            assertTrue(successor.isDrained())
            assertEquals(TaskExecution.RUNNING, running.ticket.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, running.ticket.snapshot().delivery)
            assertTrue(running.ticket.snapshot().cancellationRequested)
            assertEquals(TaskExecution.FINISHED, queued.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, queued.snapshot().delivery)
            assertTrue(queued.snapshot().cancellationRequested)
            assertEquals(1, runtime.stats().outstanding)
            assertEquals(1, runtime.stats().running)
            assertEquals(fixture.ioOptions.maxResultBytes.toLong(), runtime.stats().reservedBytes)
            assertEquals(1, runtime.stats().owners)

            running.gate.open()
            assertTrue(runtime.awaitTermination(5_000))
            assertTrue(owner.isDrained())
            assertEquals(IoRuntimeStats(0, 0, 0L, 0), runtime.stats())
            assertEquals(TaskExecution.FINISHED, running.ticket.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, running.ticket.snapshot().delivery)
            assertEquals(TaskDelivery.DROPPED, queued.snapshot().delivery)
            assertFalse(queued.cancel())
            assertEquals(0, runtime.drain())
            assertFalse(ran.get())
            assertTrue(replies.isEmpty())
        } finally { fixture.close() }
    }

    @Test fun `ordinary IO still rotates owners rather than imposing global FIFO`() = assertOwnerRotation(false)

    @Test fun `independent database lane heads still rotate owners`() = assertOwnerRotation(true)

    private fun assertOwnerRotation(database: Boolean) {
        val fixture = DbLaneTestFixture()
        try {
            val runtime = fixture.runtime
            val first = runtime.owner(true, { true })
            val second = runtime.owner(true, { true })
            val blockers = if (database) fixture.blockDbWorkers(first) else listOf(fixture.block(first, null))
            val order = ConcurrentLinkedQueue<String>()
            val older = fixture.submit(first, if (database) "first-db" else null,
                work = IoWork { order += "first"; IoValue.Null })
            val newer = fixture.submit(second, if (database) "second-db" else null,
                work = IoWork { order += "second"; IoValue.Null })
            blockers.first().gate.open()
            fixture.awaitState("both owners get a worker turn") {
                older.snapshot().execution == TaskExecution.FINISHED && newer.snapshot().execution == TaskExecution.FINISHED
            }
            assertEquals(listOf("second", "first"), order.toList())
        } finally { fixture.close() }
    }
}

/** Shared by scheduler and storage-wire tests; no real database or wall-clock expiry. */
internal class DbLaneTestFixture : AutoCloseable {
    val now = AtomicLong(0L)
    val runtime = PluginIoRuntime(workers = 1, nanoTime = now::get)
    val ioOptions = IoOptions(timeoutMillis = 60_000, maxResultBytes = 1024)
    private val gates = mutableListOf<DbLaneTestGate>()

    fun target(owner: PluginIoRuntime.Owner) = (owner.targets.application() as CallbackTargetResult.Captured).target

    fun accepted(submission: IoSubmission): TaskTicket = when (submission) {
        is IoSubmission.Accepted -> submission.ticket
        is IoSubmission.Rejected -> throw AssertionError("Unexpected rejected test task: ${submission.reason}")
    }

    fun submit(owner: PluginIoRuntime.Owner, lane: String?, sink: CompletionSink<IoResult> = target(owner).sink { },
               options: IoOptions = ioOptions, work: IoWork = IoWork { IoValue.Null }): TaskTicket =
        accepted(owner.submitLane(options, sink, lane, work))

    fun gate(description: String) = DbLaneTestGate(description).also { gates += it }

    fun block(owner: PluginIoRuntime.Owner, lane: String?): DbLaneTestBlocker {
        val gate = gate("worker in lane $lane")
        val ticket = submit(owner, lane, work = IoWork { gate.block(); IoValue.Null })
        gate.awaitEntered()
        return DbLaneTestBlocker(ticket, gate)
    }

    fun blockDbWorkers(owner: PluginIoRuntime.Owner) = (0..2).map { block(owner, "fixture-blocker-$it") }

    fun awaitState(description: String, predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate()) {
            assertTrue(System.nanoTime() - deadline < 0, description)
            Thread.yield() // Watchdog only: ordering comes from gates and ticket states, never elapsed time.
        }
    }

    fun drainUntil(predicate: () -> Boolean) = awaitState("host callbacks are delivered") {
        runtime.drain(maxCallbacks = 32, maxNanos = Long.MAX_VALUE)
        predicate()
    }

    override fun close() {
        gates.forEach { it.open() }
        try { runtime.close() }
        finally { assertTrue(runtime.awaitTermination(5_000), "test workers must be physically drained") }
        gates.forEach { assertFalse(it.timedOut.get(), "gate watchdog expired: ${it.description}") }
    }
}

internal data class DbLaneTestBlocker(val ticket: TaskTicket, val gate: DbLaneTestGate)

internal class DbLaneTestGate(val description: String) {
    val entered = CountDownLatch(1)
    val timedOut = AtomicBoolean(false)
    private val release = CountDownLatch(1)

    fun block() {
        entered.countDown()
        if (!release.await(10, TimeUnit.SECONDS)) {
            timedOut.set(true)
            error("Gate watchdog expired: $description")
        }
    }

    fun awaitEntered() = assertTrue(entered.await(5, TimeUnit.SECONDS), description)
    fun open() = release.countDown()
}
