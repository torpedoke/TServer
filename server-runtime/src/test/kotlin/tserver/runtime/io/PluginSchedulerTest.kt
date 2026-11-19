package tserver.runtime.io

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.io.CallbackTargetResult
import tserver.api.schedule.*

class PluginSchedulerTest {
    @Test fun newlySubmittedTimersNeverJoinCurrentDrain() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            val target = owner.roomTarget()
            val called = mutableListOf<String>()
            owner.scheduler.after(target, 0) {
                called += "outer"
                owner.scheduler.after(target, 0) { called += "inner" }
                assertThrows(IllegalStateException::class.java) { runtime.drain() }
            }
            assertEquals(1, runtime.drain())
            assertEquals(listOf("outer"), called)
            assertEquals(1, runtime.drain())
            assertEquals(listOf("outer", "inner"), called)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test fun roundRobinPersistsAcrossDrainsEvenWhenOnlyOneCallbackFits() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            val seen = mutableListOf<Int>()
            repeat(5) { i ->
                val owner = runtime.owner(false, { true }) { IoScope("room") }
                repeat(3) { owner.scheduler.after(owner.roomTarget(), 0) { seen += i } }
            }
            repeat(5) { assertEquals(1, runtime.drain(maxCallbacks = 1)) }
            assertEquals(listOf(0, 1, 2, 3, 4), seen)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test fun `due siblings rotate across drains while each lease keeps its quota`() {
        var now = 0L
        val runtime = PluginIoRuntime(nanoTime = { now })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            val other = runtime.owner(false, { true }) { IoScope("room") }
            val target = owner.roomTarget()
            val calls = mutableListOf<String>()
            owner.scheduler.every(target, 100) { calls += "first" }.ticket()
            owner.scheduler.every(target, 100) { calls += "second" }.ticket()
            val once = owner.scheduler.after(target, 100) { calls += "once" }.ticket()
            owner.scheduler.every(target, 100) { calls += "third" }.ticket()
            other.scheduler.every(other.roomTarget(), 100) { calls += "other" }.ticket()

            fun nextDrain(): List<String> {
                calls.clear()
                now += 100_000_000L
                assertEquals(3, runtime.drain())
                return calls.toList()
            }
            assertEquals(listOf("first", "other", "second"), nextDrain())
            assertEquals(listOf("other", "once", "third"), nextDrain())
            assertEquals(ScheduledTaskState.FINISHED, once.snapshot().state)
            assertEquals(listOf("other", "first", "second"), nextDrain())
            assertEquals(listOf("other", "third", "first"), nextDrain())
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun capturedCutIsSingleUseAndDoesNotIncludeLaterTimers() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            val cut = runtime.captureBoundary()
            var seen = 0
            owner.scheduler.after(owner.roomTarget(), 0) { seen++ }
            assertEquals(0, runtime.drain(cut))
            assertThrows(IllegalStateException::class.java) { runtime.drain(cut) }
            assertEquals(1, runtime.drain())
            assertEquals(1, seen)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test fun `owner close during one shot holds scheduled callback until physical return`() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            var calls = 0
            var drainedBeforeClose = true
            var drainedInCallback = true
            var ownersInCallback = -1
            val ticket = owner.scheduler.after(owner.roomTarget(), 0) {
                calls++
                drainedBeforeClose = owner.isDrained()
                owner.close()
                drainedInCallback = owner.isDrained()
                ownersInCallback = runtime.stats().owners
                owner.close() // Reentrant/idempotent close must not wait for this callback.
            }.ticket()

            assertEquals(1, runtime.drain())
            assertEquals(1, calls)
            assertFalse(drainedBeforeClose)
            assertFalse(drainedInCallback)
            assertEquals(1, ownersInCallback)
            assertTrue(owner.isDrained())
            assertEquals(0, runtime.stats().owners)
            assertEquals(ScheduledTaskState.CANCELLED, ticket.snapshot().state)
            assertEquals(0, runtime.drain())
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 5, unit = java.util.concurrent.TimeUnit.SECONDS,
        threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SAME_THREAD)
    fun `runtime close inside periodic callback cannot await itself or fire queued siblings`() {
        var now = 0L
        val runtime = PluginIoRuntime(nanoTime = { now })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            val target = owner.roomTarget()
            var calls = 0
            var siblingCalls = 0
            var drainedInside = true
            var terminationInside = true
            var ownersInside = -1
            val periodic = owner.scheduler.every(target, 100) {
                calls++
                runtime.close()
                drainedInside = owner.isDrained()
                ownersInside = runtime.stats().owners
                // Long budget is deliberate: a self-wait would hang instead of returning false immediately.
                terminationInside = runtime.awaitTermination(60_000)
            }.ticket()
            val sibling = owner.scheduler.after(target, 100) { siblingCalls++ }.ticket()
            now = 100_000_000L

            assertEquals(1, runtime.drain())
            assertFalse(drainedInside)
            assertFalse(terminationInside)
            assertEquals(1, ownersInside)
            assertTrue(owner.isDrained())
            assertTrue(runtime.awaitTermination(1_000))
            assertEquals(ScheduledTaskState.CANCELLED, periodic.snapshot().state)
            assertEquals(ScheduledTaskState.CANCELLED, sibling.snapshot().state)
            now = 1_000_000_000L
            assertEquals(0, runtime.drain())
            assertEquals(1, calls)
            assertEquals(0, siblingCalls)
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `self cancelled periodic task remains in flight but never rearms`() {
        var now = 0L
        val runtime = PluginIoRuntime(nanoTime = { now })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            lateinit var periodic: ScheduledTicket
            var calls = 0
            var drainedInside = true
            periodic = owner.scheduler.every(owner.roomTarget(), 100) {
                calls++
                periodic.close()
                drainedInside = owner.isDrained()
            }.ticket()
            now = 100_000_000L
            assertEquals(1, runtime.drain())
            assertFalse(drainedInside)
            assertTrue(owner.isDrained())
            assertEquals(ScheduledTaskState.CANCELLED, periodic.snapshot().state)
            now = 3_000_000_000L
            assertEquals(0, runtime.drain())
            assertEquals(1, calls)
            owner.close()
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `last IO release cannot remove an owner with a scheduled callback still on stack`() {
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val workTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val runtime = PluginIoRuntime(workers = 1, nanoTime = { 0L })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            val target = owner.roomTarget()
            val io = (owner.submit(sink = target.sink<tserver.api.io.IoResult> { }, work = tserver.api.io.IoWork {
                entered.countDown()
                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    workTimedOut.set(true)
                    error("IO gate watchdog expired")
                }
                tserver.api.io.IoValue.Null
            }) as tserver.api.io.IoSubmission.Accepted).ticket
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            var ioFinishedInside = false
            var drainedInside = true
            var ownersInside = -1
            owner.scheduler.after(target, 0) {
                owner.close()
                release.countDown()
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (io.snapshot().execution != tserver.api.io.TaskExecution.FINISHED && System.nanoTime() - deadline < 0) {
                    Thread.yield()
                }
                ioFinishedInside = io.snapshot().execution == tserver.api.io.TaskExecution.FINISHED
                drainedInside = owner.isDrained()
                ownersInside = runtime.stats().owners
            }.ticket()
            assertEquals(1, runtime.drain())
            assertTrue(ioFinishedInside, "worker completion is the synchronization point, not elapsed time")
            assertFalse(workTimedOut.get(), "gate expiry cannot establish the tested ordering")
            assertFalse(drainedInside)
            assertEquals(1, ownersInside)
            assertTrue(owner.isDrained())
            assertEquals(0, runtime.stats().owners)
            assertEquals(0, runtime.stats().outstanding)
        } finally { release.countDown(); runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `ordinary callback failure releases scheduler in flight occupation`() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            var drainedInside = true
            val timer = owner.scheduler.after(owner.roomTarget(), 0) {
                drainedInside = owner.isDrained()
                error("scheduler failure fixture")
            }.ticket()
            assertEquals(1, runtime.drain())
            assertFalse(drainedInside)
            assertTrue(owner.isDrained())
            assertEquals(ScheduledTaskState.FAILED, timer.snapshot().state)
            owner.close()
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `close and failure inside callback retains cancellation then releases owner`() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            var drainedInside = true
            val timer = owner.scheduler.after(owner.roomTarget(), 0) {
                owner.close()
                drainedInside = owner.isDrained()
                throw AssertionError("callback failed after revocation")
            }.ticket()
            assertEquals(1, runtime.drain())
            assertFalse(drainedInside)
            assertTrue(owner.isDrained())
            assertEquals(ScheduledTaskState.CANCELLED, timer.snapshot().state)
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `selected timer closed during scope refresh releases selection without entering callback`() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            lateinit var owner: PluginIoRuntime.Owner
            lateinit var timer: ScheduledTicket
            var inspectSelection = false
            var drainedAtClose = true
            var calls = 0
            owner = runtime.owner(false, { true }) {
                if (inspectSelection && timer.snapshot().state == ScheduledTaskState.RUNNING) {
                    owner.close()
                    drainedAtClose = owner.isDrained()
                }
                IoScope("room")
            }
            timer = owner.scheduler.after(owner.roomTarget(), 0) { calls++ }.ticket()
            inspectSelection = true
            assertEquals(1, runtime.drain())
            assertFalse(drainedAtClose, "selection must hold the owner before external scope callbacks")
            assertEquals(0, calls)
            assertTrue(owner.isDrained())
            assertEquals(ScheduledTaskState.CANCELLED, timer.snapshot().state)
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `post callback liveness close is held through scheduled finalization`() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            lateinit var owner: PluginIoRuntime.Owner
            var closeDuringFinalSample = false
            var drainedDuringSample = true
            owner = runtime.owner(false, {
                if (closeDuringFinalSample) {
                    owner.close()
                    drainedDuringSample = owner.isDrained()
                }
                true
            }) { IoScope("room") }
            val timer = owner.scheduler.after(owner.roomTarget(), 0) { closeDuringFinalSample = true }.ticket()
            assertEquals(1, runtime.drain())
            assertFalse(drainedDuringSample)
            assertTrue(owner.isDrained())
            assertEquals(ScheduledTaskState.CANCELLED, timer.snapshot().state)
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `post callback liveness error cannot leak RUNNING timer or owner occupancy`() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            var failFinalSample = false
            val owner = runtime.owner(false, {
                if (failFinalSample) throw AssertionError("post callback liveness failure")
                true
            }) { IoScope("room") }
            val timer = owner.scheduler.after(owner.roomTarget(), 0) { failFinalSample = true }.ticket()
            assertThrows(AssertionError::class.java) { runtime.drain() }
            assertTrue(owner.isDrained())
            assertEquals(ScheduledTaskState.FAILED, timer.snapshot().state)
            owner.close()
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `drain start clock failure releases reentry barrier without reusing consumed boundary`() {
        val host = Thread.currentThread()
        var failNextHostSample = false
        val runtime = PluginIoRuntime(nanoTime = {
            if (Thread.currentThread() === host && failNextHostSample) {
                failNextHostSample = false
                throw IllegalStateException("drain start clock failure")
            }
            0L
        })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            var calls = 0
            val ticket = owner.scheduler.after(owner.roomTarget(), 0) { calls++ }.ticket()
            val boundary = runtime.captureBoundary()
            failNextHostSample = true
            assertThrows(IllegalStateException::class.java) { runtime.drain(boundary) }
            assertFalse(failNextHostSample, "The injected failure must actually execute on the host")
            assertEquals(0, calls)
            assertEquals(ScheduledTaskState.SCHEDULED, ticket.snapshot().state)
            assertThrows(IllegalStateException::class.java) { runtime.drain(boundary) }
            assertEquals(1, runtime.drain())
            assertEquals(1, calls)
            assertEquals(ScheduledTaskState.FINISHED, ticket.snapshot().state)
            assertEquals(0, runtime.drain())
            owner.close()
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    @Test fun `periodic rearm clock failure finalizes in flight and permits later timers`() {
        val host = Thread.currentThread()
        var now = 0L
        var failNextHostSample = false
        val runtime = PluginIoRuntime(nanoTime = {
            if (Thread.currentThread() === host && failNextHostSample) {
                failNextHostSample = false
                throw IllegalStateException("periodic rearm clock failure")
            }
            now
        })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room") }
            var calls = 0
            val ticket = owner.scheduler.every(owner.roomTarget(), 100) {
                calls++
                failNextHostSample = true
            }.ticket()
            now = 100_000_000
            assertThrows(IllegalStateException::class.java) { runtime.drain() }
            assertEquals(1, calls)
            assertFalse(failNextHostSample)
            assertEquals(ScheduledTaskState.FAILED, ticket.snapshot().state)
            assertTrue(owner.isDrained())
            owner.scheduler.after(owner.roomTarget(), 0) { calls++ }
            assertEquals(1, runtime.drain())
            assertEquals(2, calls)
            assertEquals(0, runtime.drain())
            owner.close()
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1_000)) }
    }

    private fun PluginIoRuntime.Owner.roomTarget() =
        (targets.currentRoom() as CallbackTargetResult.Captured).target
    private fun PluginIoRuntime.Owner.matchTarget() =
        (targets.currentMatch() as CallbackTargetResult.Captured).target
    private fun ScheduleSubmission.ticket() = (this as ScheduleSubmission.Accepted).ticket

    @Test
    fun `one shot and fixed cadence use monotonic time without replaying missed intervals`() {
        var now = 0L
        val runtime = PluginIoRuntime(nanoTime = { now })
        try {
            val owner = runtime.owner(false, { true }) { IoScope("room", 1, 1) }
            val seen = mutableListOf<ScheduledFire>()
            val repeating = owner.scheduler.every(owner.roomTarget(), 100) { seen += it }.ticket()
            val once = owner.scheduler.after(owner.roomTarget(), 250) { seen += it }.ticket()
            assertEquals(0, runtime.drain())
            now = 550_000_000
            assertEquals(2, runtime.drain())
            assertEquals(listOf(1L, 1L), seen.map { it.sequence })
            assertEquals(450L, seen.first().latenessMillis)
            assertEquals(ScheduledTaskState.FINISHED, once.snapshot().state)
            assertEquals(ScheduledTaskState.SCHEDULED, repeating.snapshot().state)
            assertEquals(0, runtime.drain())
            now = 600_000_000
            assertEquals(1, runtime.drain())
            assertEquals(2L, seen.last().sequence)
            repeating.close()
            assertEquals(ScheduledTaskState.CANCELLED, repeating.snapshot().state)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test
    fun `target expiry cancellation and owner close prevent callbacks`() {
        var now = 0L
        var scope = IoScope("room", 1, 1)
        val runtime = PluginIoRuntime(nanoTime = { now })
        try {
            val owner = runtime.owner(false, { true }) { scope }
            var calls = 0
            val oldMatch = owner.scheduler.after(owner.matchTarget(), 100) { calls++ }.ticket()
            val cancelled = owner.scheduler.after(owner.roomTarget(), 100) { calls++ }.ticket()
            cancelled.close()
            scope = IoScope("room", 1, 2)
            now = 200_000_000
            assertEquals(0, runtime.drain())
            assertEquals(ScheduledTaskState.TARGET_EXPIRED, oldMatch.snapshot().state)
            assertEquals(ScheduledTaskState.CANCELLED, cancelled.snapshot().state)
            val pending = owner.scheduler.after(owner.roomTarget(), 0) { calls++ }.ticket()
            owner.close()
            assertEquals(ScheduledTaskState.CANCELLED, pending.snapshot().state)
            assertEquals(0, runtime.drain())
            assertEquals(0, calls)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test
    fun `scope is refreshed between callbacks in the same drain`() {
        var scope = IoScope("room", 1, 1)
        val runtime = PluginIoRuntime()
        try {
            val owner = runtime.owner(false, { true }) { scope }
            val target = owner.matchTarget()
            var staleCalls = 0
            owner.scheduler.after(target, 0) { scope = IoScope("room", 1, 2) }
            val stale = owner.scheduler.after(target, 0) { staleCalls++ }.ticket()
            runtime.drain()
            assertEquals(0, staleCalls)
            assertEquals(ScheduledTaskState.TARGET_EXPIRED, stale.snapshot().state)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test
    fun `rejects another owner target, invalid periods and quota overflow`() {
        val runtime = PluginIoRuntime(maxTasks = 3, perOwner = 1)
        try {
            val first = runtime.owner(false, { true }) { IoScope("room") }
            val second = runtime.owner(false, { true }) { IoScope("room") }
            val target = first.roomTarget()
            assertEquals(ScheduleFailure.STALE_TARGET,
                (second.scheduler.after(target, 0) {} as ScheduleSubmission.Rejected).reason)
            assertEquals(ScheduleFailure.INVALID_ARGUMENT,
                (first.scheduler.every(target, 99) {} as ScheduleSubmission.Rejected).reason)
            first.scheduler.after(target, 1000) {}.ticket()
            assertEquals(ScheduleFailure.QUEUE_FULL,
                (first.scheduler.after(target, 0) {} as ScheduleSubmission.Rejected).reason)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }

    @Test
    fun `callback failures are isolated and a lease cannot monopolize a drain`() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            val first = runtime.owner(false, { true }) { IoScope("room") }
            val second = runtime.owner(false, { true }) { IoScope("room") }
            val target1 = first.roomTarget()
            val failed = first.scheduler.after(target1, 0) { error("fixture") }.ticket()
            var firstCalls = 0
            repeat(3) { first.scheduler.after(target1, 0) { firstCalls++ } }
            var secondCalls = 0
            second.scheduler.after(second.roomTarget(), 0) { secondCalls++ }
            assertEquals(3, runtime.drain())
            assertEquals(ScheduledTaskState.FAILED, failed.snapshot().state)
            assertEquals(1, firstCalls)
            assertEquals(1, secondCalls)
            assertEquals(2, runtime.drain())
            assertEquals(3, firstCalls)
        } finally { runtime.close(); runtime.awaitTermination(1000) }
    }
}
