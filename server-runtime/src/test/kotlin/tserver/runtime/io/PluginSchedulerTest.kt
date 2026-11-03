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
