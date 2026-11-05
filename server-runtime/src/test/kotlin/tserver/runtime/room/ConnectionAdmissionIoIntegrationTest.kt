package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.io.*
import tserver.api.policy.*
import tserver.room.*
import tserver.runtime.io.IoScope
import tserver.runtime.io.PluginIoRuntime
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Real bounded PluginIo workers and host drain, not manually completed admission callbacks. */
class ConnectionAdmissionIoIntegrationTest {
    private val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
    private fun request(id: String, timeout: Duration = Duration.ofSeconds(3)) = ConnectionAdmissionRequest(
        id, room, connection = ConnectionRef(room, ConnectionId(id)), stage = ConnectionAdmissionStage.DIRECT,
        identity = AdmissionIdentity(declaredName = id, trust = AdmissionIdentityTrust.CLIENT_DECLARED), timeout = timeout)
    private fun until(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!predicate() && System.nanoTime() < deadline) Thread.sleep(1)
        assertTrue(predicate(), "IO worker did not reach expected state")
    }
    private inner class Fixture(maxTasks: Int = 8) : AutoCloseable {
        val clock = AtomicLong()
        val io = PluginIoRuntime(workers = 1, maxTasks = maxTasks, perOwner = maxTasks, nanoTime = clock::get)
        val admission = ConnectionAdmissionRuntime(room, ConnectionAdmissionSelection(setOf(PolicyId("plugin", "check"))),
            supported = true, nanoTime = clock::get)
        var active = true
        val owner = io.owner(false, { active }, { IoScope(room.instance.value, 1) })
        val target = (owner.targets.currentRoom() as CallbackTargetResult.Captured).target
        val host = Thread.currentThread()
        val replies = mutableListOf<IoResult>()
        val acceptedCompletions = mutableListOf<Boolean>()
        val tickets = mutableListOf<TaskTicket>()
        val submissions = mutableListOf<IoSubmission>()
        init { admission.attach(MessageScope("session", "instance", 1, RoomPhase.LOBBY), GamePhase.LOBBY,
            RoomSampleQuality.FRESH, 1) }
        fun policy(options: IoOptions = IoOptions(), work: (ConnectionAdmissionFacts, CancellationSignal) -> IoValue) {
            admission.forOwner("plugin") { active }.register("check") { facts, completion ->
                assertSame(host, Thread.currentThread())
                val submission = owner.submit(options, target.sink { reply: IoResult ->
                    assertSame(host, Thread.currentThread())
                    replies += reply
                    val decision = if (reply is IoResult.Completed && reply.value == IoValue.Bool(true))
                        ConnectionAdmissionDecision.Allow else ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.POLICY)
                    acceptedCompletions += completion.complete(decision)
                }, IoWork { signal ->
                    assertNotSame(host, Thread.currentThread())
                    work(facts, signal)
                })
                submissions += submission
                when (submission) {
                    is IoSubmission.Accepted -> tickets += submission.ticket
                    is IoSubmission.Rejected -> completion.complete(ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.QUEUE_FULL))
                }
            }
        }
        fun network(vararg requests: ConnectionAdmissionRequest) {
            val failure = AtomicReference<Throwable?>()
            val network = Thread {
                try { requests.forEach { admission.submit(it) } } catch (error: Throwable) { failure.set(error) }
            }.apply { start() }
            network.join(1000)
            assertFalse(network.isAlive, "Network admission enqueue must not await IO")
            failure.get()?.let { throw it }
        }
        fun drain() { io.drain(maxNanos = TimeUnit.SECONDS.toNanos(1)) }
        override fun close() {
            admission.close(); io.close()
            assertTrue(io.awaitTermination(1000), "Test must release all blocked workers")
        }
    }
    @Test fun twoNetworkApplicantsReachRealIoWorkersAndOnlyHostDrainCanAllow() {
        Fixture().use { f ->
            f.policy { facts, _ ->
                assertNull(facts.identity.verifiedSubject)
                IoValue.Bool(facts.requestId == "allow")
            }
            val yes = request("allow"); val no = request("deny")
            f.network(yes, no)
            assertTrue(f.submissions.isEmpty())
            f.admission.step()
            until { f.tickets.all { it.snapshot().execution == TaskExecution.FINISHED } }
            assertTrue(f.replies.isEmpty())
            assertEquals(ConnectionAdmissionState.WAITING, f.admission.status("allow")!!.state)
            f.drain()
            assertEquals(2, f.replies.size)
            assertEquals(listOf(true, true), f.acceptedCompletions)
            assertEquals(ConnectionAdmissionState.WAITING, f.admission.status("allow")!!.state)
            f.admission.step()
            assertEquals(ConnectionAdmissionState.ALLOWED, f.admission.status("allow")!!.state)
            assertEquals(ConnectionAdmissionState.DENIED, f.admission.status("deny")!!.state)
            assertTrue(f.admission.consume(yes)); assertFalse(f.admission.consume(no))
        }
    }
    @Test fun fullIoQueueFailsClosedWithoutBlockingNetworkOrHostStep() {
        val release = CountDownLatch(1)
        Fixture(maxTasks = 1).use { f ->
            try {
                val started = CountDownLatch(1)
                val blocker = f.owner.submit(sink = f.target.sink<IoResult> {}, work = IoWork {
                    started.countDown(); check(release.await(3, TimeUnit.SECONDS)); IoValue.Null
                }) as IoSubmission.Accepted
                assertTrue(started.await(1, TimeUnit.SECONDS))
                var workCalls = 0
                f.policy { _, _ -> workCalls++; IoValue.Bool(true) }
                f.network(request("one"))
                assertTimeout(Duration.ofSeconds(1)) { f.admission.step(); f.drain(); f.admission.step() }
                assertEquals(IoFailure.QUEUE_FULL, (f.submissions.single() as IoSubmission.Rejected).reason)
                assertEquals(ConnectionAdmissionReason.QUEUE_FULL, f.admission.status("one")!!.reason)
                assertEquals(0, workCalls)
                assertEquals(TaskExecution.RUNNING, blocker.ticket.snapshot().execution)
            } finally { release.countDown() }
        }
    }
    @Test fun runningIoTimeoutReturnsUnknownOnHostAndNeverRetriesOrAllowsLateSuccess() {
        val release = CountDownLatch(1)
        Fixture().use { f ->
            try {
                val started = CountDownLatch(1)
                f.policy(IoOptions(timeoutMillis = 100)) { _, _ ->
                    started.countDown(); check(release.await(3, TimeUnit.SECONDS)); IoValue.Bool(true)
                }
                f.network(request("one")); f.admission.step(); assertTrue(started.await(1, TimeUnit.SECONDS))
                f.clock.set(Duration.ofMillis(100).toNanos())
                assertTimeout(Duration.ofSeconds(1)) { f.drain(); f.admission.step() }
                assertTrue(f.replies.single() is IoResult.OutcomeUnknown)
                assertEquals(ConnectionAdmissionState.DENIED, f.admission.status("one")!!.state)
                assertEquals(TaskExecution.RUNNING, f.tickets.single().snapshot().execution)
                assertEquals(1, f.submissions.size)
                release.countDown()
                until { f.tickets.single().snapshot().execution == TaskExecution.FINISHED }
                f.drain(); f.admission.step()
                assertEquals(1, f.replies.size)
                assertEquals(1, f.submissions.size)
                assertFalse(f.admission.validate(request("one")))
            } finally { release.countDown() }
        }
    }
    @Test fun ownerRevokeDropsRealIoDeliveryAndDoesNotWaitForRunningWork() {
        val release = CountDownLatch(1)
        Fixture().use { f ->
            try {
                val started = CountDownLatch(1)
                f.policy { _, _ -> started.countDown(); check(release.await(3, TimeUnit.SECONDS)); IoValue.Bool(true) }
                val req = request("one"); f.network(req); f.admission.step(); assertTrue(started.await(1, TimeUnit.SECONDS))
                assertTimeout(Duration.ofSeconds(1)) {
                    f.active = false; f.admission.revokeOwner("plugin"); f.owner.close()
                    f.admission.step(); f.drain()
                }
                assertFalse(f.admission.validate(req))
                assertEquals(ConnectionAdmissionState.STALE, f.admission.status("one")!!.state)
                assertTrue(f.replies.isEmpty())
                release.countDown(); until { f.tickets.single().snapshot().execution == TaskExecution.FINISHED }
                f.drain(); assertTrue(f.replies.isEmpty())
                assertEquals(TaskDelivery.DROPPED, f.tickets.single().snapshot().delivery)
            } finally { release.countDown() }
        }
    }
    @Test fun admissionDeadlineOrFactGapRejectsActualLateIoCallback() {
        for (gap in listOf(false, true)) {
            val release = CountDownLatch(1)
            Fixture().use { f ->
                try {
                    val started = CountDownLatch(1)
                    f.policy(IoOptions(timeoutMillis = 4000)) { _, _ ->
                        started.countDown(); check(release.await(3, TimeUnit.SECONDS)); IoValue.Bool(true)
                    }
                    val req = request("one", Duration.ofMillis(100)); f.network(req); f.admission.step()
                    assertTrue(started.await(1, TimeUnit.SECONDS))
                    if (gap) f.admission.invalidateFacts() else f.clock.set(Duration.ofMillis(100).toNanos())
                    assertFalse(f.admission.validate(req))
                    release.countDown(); until { f.tickets.single().snapshot().execution == TaskExecution.FINISHED }
                    f.drain(); f.admission.step()
                    assertTrue(f.replies.single() is IoResult.Completed)
                    assertEquals(listOf(false), f.acceptedCompletions)
                    assertFalse(f.admission.consume(req))
                    assertEquals(if (gap) ConnectionAdmissionState.DENIED else ConnectionAdmissionState.EXPIRED,
                        f.admission.status("one")!!.state)
                } finally { release.countDown() }
            }
        }
    }
}
