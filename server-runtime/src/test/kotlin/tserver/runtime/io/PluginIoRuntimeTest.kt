package tserver.runtime.io

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.io.*
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class PluginIoRuntimeTest {
    @Test fun newlyCompletedIoDoesNotEnterAnAlreadyCapturedDrain() {
        val runtime = PluginIoRuntime(workers = 1, nanoTime = { 0L })
        val release = CountDownLatch(1)
        try {
            val owner = runtime.owner(true, { true })
            val entered = CountDownLatch(1)
            var delivered = 0
            val accepted = owner.submit(sink = target(owner).sink<IoResult> { delivered++ }, work = IoWork {
                entered.countDown(); check(release.await(3, TimeUnit.SECONDS)); IoValue.Null
            }) as IoSubmission.Accepted
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            val boundary = runtime.captureBoundary()
            release.countDown()
            until { accepted.ticket.snapshot().execution == TaskExecution.FINISHED }
            assertEquals(0, runtime.drain(boundary))
            assertEquals(0, delivered)
            assertEquals(1, runtime.drain())
            assertEquals(1, delivered)
        } finally { release.countDown(); runtime.close(); runtime.awaitTermination(1000) }
    }

    private fun target(owner: PluginIoRuntime.Owner) =
        (owner.targets.application() as CallbackTargetResult.Captured).target
    private fun until(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + 3_000_000_000L
        while (!predicate() && System.nanoTime() - deadline < 0) Thread.sleep(1)
        assertTrue(predicate(), "后台任务未在测试期限内到达预期状态")
    }

    @Test fun `work runs off host and callbacks only run when host drains`() {
        val runtime = PluginIoRuntime(workers = 1)
        try {
            val owner = runtime.owner(true, { true })
            val workThread = AtomicReference<Thread>()
            val replies = mutableListOf<IoResult>()
            val host = Thread.currentThread()
            val submission = owner.submit(sink = target(owner).sink {
                assertSame(host, Thread.currentThread()); replies += it
            }, work = IoWork { workThread.set(Thread.currentThread()); IoValue.Text("ok") }) as IoSubmission.Accepted
            until { submission.ticket.snapshot().execution == TaskExecution.FINISHED }
            assertNotSame(host, workThread.get())
            assertTrue(replies.isEmpty())
            assertEquals(1, runtime.stats().outstanding)
            runtime.drain()
            assertEquals("ok", ((replies.single() as IoResult.Completed).value as IoValue.Text).value)
            assertEquals(TaskDelivery.EXECUTED, submission.ticket.snapshot().delivery)
            assertEquals(0, runtime.stats().outstanding)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `foreign targets wrong thread and room scope cannot grant application capability`() {
        val runtime = PluginIoRuntime()
        try {
            val one = runtime.owner(true, { true })
            val two = runtime.owner(true, { true })
            val foreign = target(one).sink<IoResult> { }
            assertEquals(IoFailure.STALE_TARGET, (two.submit(sink = foreign, work = IoWork { IoValue.Null }) as IoSubmission.Rejected).reason)
            val fromWorker = AtomicReference<CallbackTargetResult>()
            Thread { fromWorker.set(one.targets.application()) }.apply { start(); join() }
            assertEquals(CallbackTargetFailure.WRONG_THREAD, (fromWorker.get() as CallbackTargetResult.Rejected).reason)
            val room = runtime.owner(false, { true }, { IoScope("room") })
            assertEquals(CallbackTargetFailure.UNAVAILABLE, (room.targets.application() as CallbackTargetResult.Rejected).reason)
            assertEquals(CallbackTargetFailure.NO_MATCH, (room.targets.currentMatch() as CallbackTargetResult.Rejected).reason)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `active probe can reenter the runtime without the io lock`() {
        val runtime = PluginIoRuntime(nanoTime = { 0L })
        try {
            val activeEntered = CountDownLatch(1)
            val probeDone = CountDownLatch(1)
            val probeActive = AtomicBoolean(false)
            val probeFailure = AtomicReference<Throwable?>()
            val owner = runtime.owner(false, {
                if (probeActive.compareAndSet(true, false)) {
                    activeEntered.countDown()
                    if (!probeDone.await(1, TimeUnit.SECONDS)) {
                        probeFailure.compareAndSet(null, AssertionError("active callback 在持有 IO 锁时等待"))
                    }
                }
                true
            }) { IoScope("room") }
            val room = (owner.targets.currentRoom() as CallbackTargetResult.Captured).target
            owner.scheduler.after(room, 0) { }
            probeActive.set(true)
            val probe = Thread {
                try {
                    if (!activeEntered.await(1, TimeUnit.SECONDS)) {
                        probeFailure.compareAndSet(null, AssertionError("active callback 未执行"))
                    }
                    runtime.stats()
                } catch (error: Throwable) {
                    probeFailure.compareAndSet(null, error)
                } finally {
                    probeDone.countDown()
                }
            }.apply { start() }

            assertTimeout(Duration.ofSeconds(2)) {
                runtime.drain(maxNanos = 1_000_000_000)
            }
            probe.join(TimeUnit.SECONDS.toMillis(2))
            assertFalse(probe.isAlive)
            assertNull(probeFailure.get())
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `scope source can reenter the runtime without the io lock`() {
        val runtime = PluginIoRuntime()
        try {
            val scopeEntered = CountDownLatch(1)
            val probeDone = CountDownLatch(1)
            val probeScope = AtomicBoolean(false)
            val probeFailure = AtomicReference<Throwable?>()
            runtime.owner(false, { true }) {
                if (probeScope.compareAndSet(true, false)) {
                    scopeEntered.countDown()
                    if (!probeDone.await(1, TimeUnit.SECONDS)) {
                        probeFailure.compareAndSet(null, AssertionError("scopeSource 在持有 IO 锁时等待"))
                    }
                }
                IoScope("room")
            }
            probeScope.set(true)
            val probe = Thread {
                try {
                    if (!scopeEntered.await(1, TimeUnit.SECONDS)) {
                        probeFailure.compareAndSet(null, AssertionError("scopeSource 未执行"))
                    }
                    runtime.stats()
                } catch (error: Throwable) {
                    probeFailure.compareAndSet(null, error)
                } finally {
                    probeDone.countDown()
                }
            }.apply { start() }

            assertTimeout(Duration.ofSeconds(2)) {
                runtime.drain(maxNanos = 1_000_000_000)
            }
            probe.join(TimeUnit.SECONDS.toMillis(2))
            assertFalse(probe.isAlive)
            assertNull(probeFailure.get())
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `owner construction scope source can reenter the runtime without the io lock`() {
        val runtime = PluginIoRuntime()
        try {
            val scopeEntered = CountDownLatch(1)
            val probeDone = CountDownLatch(1)
            val probeScope = AtomicBoolean(true)
            val probeFailure = AtomicReference<Throwable?>()
            val probe = Thread {
                try {
                    if (!scopeEntered.await(1, TimeUnit.SECONDS)) {
                        probeFailure.compareAndSet(null, AssertionError("构造期 scopeSource 未执行"))
                    }
                    runtime.stats()
                } catch (error: Throwable) {
                    probeFailure.compareAndSet(null, error)
                } finally {
                    probeDone.countDown()
                }
            }.apply { start() }

            assertTimeout(Duration.ofSeconds(2)) {
                runtime.owner(true, { true }) {
                    if (probeScope.compareAndSet(true, false)) {
                        scopeEntered.countDown()
                        if (!probeDone.await(1, TimeUnit.SECONDS)) {
                            probeFailure.compareAndSet(null, AssertionError("owner 构造在持有 IO 锁时等待 scopeSource"))
                        }
                    }
                    IoScope()
                }
            }
            probe.join(TimeUnit.SECONDS.toMillis(2))
            assertFalse(probe.isAlive)
            assertNull(probeFailure.get())
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `runtime closed during owner construction rejects registration`() {
        val runtime = PluginIoRuntime()
        try {
            assertThrows(IllegalStateException::class.java) {
                runtime.owner(true, { true }) {
                    runtime.close()
                    IoScope()
                }
            }
            assertEquals(0, runtime.stats().owners)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `background submitLane uses the cached scope`() {
        val runtime = PluginIoRuntime(workers = 1)
        try {
            val host = Thread.currentThread()
            val wrongScopeThread = AtomicBoolean(false)
            val owner = runtime.owner(true, { true }) {
                if (Thread.currentThread() !== host) wrongScopeThread.set(true)
                IoScope()
            }
            val sink = target(owner).sink<IoResult> { }
            val result = AtomicReference<IoSubmission?>()
            val failure = AtomicReference<Throwable?>()
            val caller = Thread {
                try {
                    result.set(owner.submitLane(
                        options = IoOptions(),
                        sink = sink,
                        lane = null,
                        work = IoWork { IoValue.Null },
                    ))
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }.apply { start() }

            caller.join(TimeUnit.SECONDS.toMillis(2))
            assertFalse(caller.isAlive)
            assertNull(failure.get())
            assertTrue(result.get() is IoSubmission.Accepted)
            assertFalse(wrongScopeThread.get())
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `active callback can close its owner and submission rechecks revocation`() {
        val runtime = PluginIoRuntime()
        try {
            lateinit var owner: PluginIoRuntime.Owner
            var closeOnActive = false
            owner = runtime.owner(true, {
                if (closeOnActive) owner.close()
                true
            })
            val sink = target(owner).sink<IoResult> { }
            closeOnActive = true

            val submission = assertTimeout<IoSubmission>(Duration.ofSeconds(2)) {
                owner.submit(sink = sink, work = IoWork { IoValue.Null })
            }

            assertEquals(IoFailure.OWNER_CLOSED, (submission as IoSubmission.Rejected).reason)
            assertEquals(0, runtime.stats().outstanding)
            assertEquals(0, runtime.drain())
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `queued work is dropped when its owner becomes inactive before starting`() {
        val runtime = PluginIoRuntime(workers = 1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val blocker = runtime.owner(true, { true })
            blocker.submit(
                sink = target(blocker).sink<IoResult> { },
                work = IoWork { entered.countDown(); release.await(); IoValue.Null },
            )
            assertTrue(entered.await(1, TimeUnit.SECONDS))

            val active = AtomicBoolean(true)
            val queuedOwner = runtime.owner(true, { active.get() })
            var executed = false
            var delivered = false
            val queued = queuedOwner.submit(
                sink = target(queuedOwner).sink { delivered = true },
                work = IoWork { executed = true; IoValue.Null },
            ) as IoSubmission.Accepted
            active.set(false)
            release.countDown()

            until { queued.ticket.snapshot().execution == TaskExecution.FINISHED }
            assertEquals(TaskDelivery.DROPPED, queued.ticket.snapshot().delivery)
            runtime.drain()
            assertFalse(executed)
            assertFalse(delivered)
        } finally { release.countDown(); runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `new owner queued during active sampling is retried instead of dropped`() {
        val runtime = PluginIoRuntime(workers = 1)
        val blockerEntered = CountDownLatch(1)
        val blockerRelease = CountDownLatch(1)
        val sampling = CountDownLatch(1)
        val samplingRelease = CountDownLatch(1)
        try {
            val blocker = runtime.owner(true, { true })
            blocker.submit(
                sink = target(blocker).sink<IoResult> { },
                work = IoWork { blockerEntered.countDown(); blockerRelease.await(); IoValue.Null },
            )
            assertTrue(blockerEntered.await(1, TimeUnit.SECONDS))

            val delaySample = AtomicBoolean(false)
            val sampledOwner = runtime.owner(true, {
                if (delaySample.compareAndSet(true, false)) {
                    sampling.countDown()
                    samplingRelease.await()
                }
                true
            })
            var sampledExecuted = false
            val sampledTicket = (sampledOwner.submit(
                sink = target(sampledOwner).sink<IoResult> { },
                work = IoWork { sampledExecuted = true; IoValue.Null },
            ) as IoSubmission.Accepted).ticket
            delaySample.set(true)
            blockerRelease.countDown()
            assertTrue(sampling.await(1, TimeUnit.SECONDS))

            val newOwner = runtime.owner(true, { true })
            var newExecuted = false
            val newTicket = (newOwner.submit(
                sink = target(newOwner).sink<IoResult> { },
                work = IoWork { newExecuted = true; IoValue.Null },
            ) as IoSubmission.Accepted).ticket
            samplingRelease.countDown()

            until {
                sampledTicket.snapshot().execution == TaskExecution.FINISHED &&
                    newTicket.snapshot().execution == TaskExecution.FINISHED
            }
            assertTrue(sampledExecuted)
            assertTrue(newExecuted)
        } finally {
            blockerRelease.countDown()
            samplingRelease.countDown()
            runtime.close()
            assertTrue(runtime.awaitTermination(1000))
        }
    }

    @Test fun `queued cancellation proves work was not started`() {
        val runtime = PluginIoRuntime(workers = 1)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            val owner = runtime.owner(true, { true })
            val sink = target(owner).sink<IoResult> { }
            owner.submit(sink = sink, work = IoWork { entered.countDown(); release.await(); IoValue.Null })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            var executed = false
            val reply = mutableListOf<IoResult>()
            val queued = owner.submit(sink = target(owner).sink { reply += it },
                work = IoWork { executed = true; IoValue.Null }) as IoSubmission.Accepted
            assertTrue(queued.ticket.cancel())
            runtime.drain()
            assertSame(IoResult.CancelledBeforeStart, reply.single())
            assertFalse(executed)
        } finally { release.countDown(); runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `running timeout delivers unknown once and retains physical budget`() {
        var now = 0L
        val runtime = PluginIoRuntime(workers = 1, maxTasks = 1, nanoTime = { now })
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            val owner = runtime.owner(true, { true })
            val replies = mutableListOf<IoResult>()
            val sink = target(owner).sink<IoResult> { replies += it }
            val accepted = owner.submit(IoOptions(timeoutMillis = 1), sink, IoWork {
                entered.countDown(); release.await(); IoValue.Text("late")
            }) as IoSubmission.Accepted
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            now = 2_000_000
            runtime.drain()
            assertTrue(replies.single() is IoResult.OutcomeUnknown)
            assertEquals(TaskExecution.RUNNING, accepted.ticket.snapshot().execution)
            assertTrue(runtime.stats().reservedBytes > 0)
            assertEquals(IoFailure.QUEUE_FULL, (owner.submit(sink = sink, work = IoWork { IoValue.Null }) as IoSubmission.Rejected).reason)
            release.countDown()
            until { runtime.stats().outstanding == 0 }
            runtime.drain()
            assertEquals(1, replies.size)
        } finally { release.countDown(); runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `result awaiting delivery still consumes capacity and stale match result is dropped`() {
        var scope = IoScope("room", 1, 0)
        val runtime = PluginIoRuntime(workers = 1, maxTasks = 1)
        try {
            val owner = runtime.owner(false, { true }, { scope })
            val match = (owner.targets.currentMatch() as CallbackTargetResult.Captured).target
            var delivered = false
            val accepted = owner.submit(sink = match.sink { delivered = true }, work = IoWork { IoValue.Null }) as IoSubmission.Accepted
            until { accepted.ticket.snapshot().execution == TaskExecution.FINISHED }
            assertEquals(1, runtime.stats().outstanding)
            scope = scope.copy(epoch = 1)
            runtime.drain()
            assertFalse(delivered)
            assertEquals(TaskDelivery.DROPPED, accepted.ticket.snapshot().delivery)
            assertEquals(0, runtime.stats().outstanding)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `revocation is nonblocking and keeps running task until physically ended`() {
        val runtime = PluginIoRuntime(workers = 1)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            val owner = runtime.owner(true, { true })
            var callback = false
            owner.submit(sink = target(owner).sink { callback = true },
                work = IoWork { entered.countDown(); release.await(); IoValue.Null })
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            owner.close()
            assertFalse(owner.isDrained())
            runtime.drain()
            assertFalse(callback)
            assertEquals(1, runtime.stats().outstanding)
            release.countDown()
            until { owner.isDrained() }
            assertEquals(0, runtime.stats().reservedBytes)
        } finally { release.countDown(); runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `closing owner inside callback cannot release the callback stack early`() {
        val runtime = PluginIoRuntime()
        try {
            val owner = runtime.owner(true, { true })
            var drainedInside = true
            val accepted = owner.submit(sink = target(owner).sink {
                owner.close()
                drainedInside = owner.isDrained()
            }, work = IoWork { IoValue.Null }) as IoSubmission.Accepted
            until { accepted.ticket.snapshot().execution == TaskExecution.FINISHED }
            runtime.drain()
            assertFalse(drainedInside)
            assertTrue(owner.isDrained())
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `runtime close rejects new owners from close listeners`() {
        val runtime = PluginIoRuntime()
        try {
            val owner = runtime.owner(true, { true })
            var newOwner: PluginIoRuntime.Owner? = null
            var closeCalls = 0
            owner.onServiceClose {
                closeCalls++
                assertThrows(IllegalStateException::class.java) {
                    newOwner = runtime.owner(true, { true })
                }
            }
            runtime.close()
            assertEquals(1, closeCalls)
            assertNull(newOwner)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `oversized invalid Unicode nonfinite and deep results are rejected whole`() {
        val runtime = PluginIoRuntime()
        try {
            val owner = runtime.owner(true, { true })
            val values = listOf(IoValue.Text("x".repeat(1000)), IoValue.Text("\uD800"), IoValue.Number(Double.NaN),
                (1..20).fold<Int, IoValue>(IoValue.Null) { previous, _ -> IoValue.Array(listOf(previous)) })
            val replies = mutableListOf<IoResult>()
            val tickets = values.map { value ->
                (owner.submit(IoOptions(maxResultBytes = 64), target(owner).sink { replies += it },
                    IoWork { value }) as IoSubmission.Accepted).ticket
            }
            until { tickets.all { it.snapshot().execution == TaskExecution.FINISHED } }
            until {
                runtime.drain()
                replies.size == values.size
            }
            assertEquals(values.size, replies.size)
            assertTrue(replies.all { it == IoResult.Failed(IoFailure.RESULT_TOO_LARGE) })
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `one plugin cannot monopolize callbacks and callback failure does not stop others`() {
        val runtime = PluginIoRuntime(workers = 1)
        try {
            val one = runtime.owner(true, { true }); val two = runtime.owner(true, { true })
            val replies = mutableListOf<String>()
            val tickets = listOf(one, one, one, two, two).mapIndexed { index, owner ->
                (owner.submit(sink = target(owner).sink<IoResult> {
                    replies += if (owner === one) "one" else "two"
                    if (index == 0) error("test callback failure")
                }, work = IoWork { IoValue.Null }) as IoSubmission.Accepted).ticket
            }
            until { tickets.all { it.snapshot().execution == TaskExecution.FINISHED } }
            runtime.drain(maxNanos = 1_000_000_000)
            assertEquals(2, replies.count { it == "one" })
            assertEquals(2, replies.count { it == "two" })
            assertEquals(TaskDelivery.FAILED, tickets.first().snapshot().delivery)
            runtime.drain()
            assertEquals(5, replies.size)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `capture factories cannot forge host ownership and room targets survive match changes`() {
        val runtime = PluginIoRuntime()
        try {
            val forged = object : CallbackTargets() {
                override fun application() = CallbackTargetResult.Captured(issueTarget())
                override fun currentRoom() = application()
                override fun currentMatch() = application()
            }
            val owner = runtime.owner(true, { true })
            val fake = (forged.application() as CallbackTargetResult.Captured).target
            assertEquals(IoFailure.STALE_TARGET, (owner.submit(sink = fake.sink { }, work = IoWork { IoValue.Null }) as IoSubmission.Rejected).reason)
            var scope = IoScope("room", 1, 0)
            val room = runtime.owner(false, { true }, { scope })
            val before = (room.targets.currentRoom() as CallbackTargetResult.Captured).target
            scope = IoScope("room", 2, 0)
            val after = (room.targets.currentRoom() as CallbackTargetResult.Captured).target
            assertSame(before, after)
        } finally { runtime.close(); assertTrue(runtime.awaitTermination(1000)) }
    }

    @Test fun `slow database close is outside host lock shares deadline and is not repeated`() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        var closes = 0
        val backend = object : tserver.runtime.storage.StorageBackend {
            override fun prepare(descriptor: tserver.runtime.plugin.PluginDescriptor) = null
            override fun close() { closes++; entered.countDown(); release.await() }
        }
        val native = PluginNativeServices(backend)
        try {
            val start = System.nanoTime()
            assertFalse(native.finishClose(100))
            assertTrue(System.nanoTime() - start < 1_000_000_000)
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            assertFalse(native.finishClose(5000), "重复调用不得重置总期限")
            assertEquals(1, closes)
            release.countDown()
            until { native.finishClose(1) }
            assertEquals(1, closes)
        } finally { release.countDown(); native.close() }
    }
}
