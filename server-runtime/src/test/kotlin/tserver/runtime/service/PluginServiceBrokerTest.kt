package tserver.runtime.service

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.io.CallbackTargetResult
import tserver.api.io.CancellationSignal
import tserver.api.io.CompletionSink
import tserver.api.io.IoFailure
import tserver.api.io.IoOptions
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.io.TaskDelivery
import tserver.api.io.TaskExecution
import tserver.api.io.TaskTicket
import tserver.api.service.PluginServiceCall
import tserver.api.service.PluginServiceCallContext
import tserver.api.service.PluginServiceHandler
import tserver.api.service.PluginServiceId
import tserver.runtime.io.IoScope
import tserver.runtime.io.PluginIoRuntime
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class PluginServiceBrokerTest {
    @TempDir lateinit var root: Path

    @Test fun nestedServiceRequestsWaitForTheNextBoundary() {
        val broker = PluginServiceBroker(nanoTime = { 0L })
        val runtime = runtime()
        try {
            val owner = appOwner(runtime)
            val publisher = broker.registry("application-owner", owner) { true }
            val consumer = roomOwner(runtime)
            val registry = broker.registry("room-consumer", consumer) { true }
            var handled = 0
            publisher.publish(id, PluginServiceHandler { call, context ->
                handled++
                if (handled == 1) requireNotNull(registry.find(id)).request(
                    PluginServiceCall(id, "nested", IoValue.Text("inner")), roomSink(consumer).sink { })
                context.complete(call.payload)
            })
            requireNotNull(registry.find(id)).request(PluginServiceCall(id, "outer", IoValue.Text("outer")), roomSink(consumer).sink { })
            assertEquals(1, broker.drain().handled)
            assertEquals(1, handled)
            assertEquals(1, broker.drain().handled)
            assertEquals(2, handled)
        } finally { broker.close(); runtime.close(); runtime.awaitTermination(2000) }
    }


    private val id = PluginServiceId("application-owner.ledger", apiVersion = 1)
    private val consumerId = PluginServiceId("room-consumer.lookup", apiVersion = 1)

    @Test
    fun `handler runs only on host drain and response is delivered on a later drain`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            val handlerThread = AtomicReference<Thread>()
            val handled = AtomicInteger()
            publisher.publish(id, PluginServiceHandler { call, context ->
                handlerThread.set(Thread.currentThread())
                handled.incrementAndGet()
                context.complete(call.payload)
            })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val delivered = AtomicReference<IoResult>()
            val original = byteArrayOf(1, 2, 3)
            val submission = service.request(
                PluginServiceCall(id, "query", IoValue.Bytes(original)),
                roomSink(consumer).sink { delivered.set(it) },
            )

            val accepted = assertInstanceOf(IoSubmission.Accepted::class.java, submission)
            assertEquals(0, handled.get())
            original[0] = 9

            val first = broker.drain()
            assertEquals(1, first.handled)
            assertEquals(0, first.delivered)
            assertEquals(Thread.currentThread(), handlerThread.get())
            assertNull(delivered.get())

            val second = broker.drain()
            assertEquals(1, second.delivered)
            val result = assertInstanceOf(IoResult.Completed::class.java, delivered.get())
            val copied = assertInstanceOf(IoValue.Bytes::class.java, result.value)
            assertArrayEquals(byteArrayOf(1, 2, 3), copied.value)
            assertTicketDetached(accepted.ticket)
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `worker thread enqueues with captured target and host async storage replies`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisherOwner = appOwner(runtime)
            val publisher = broker.registry("application-owner", publisherOwner) { true }
            val applicationTarget = captured(publisherOwner.targets.application())
            val observedThread = AtomicReference<Thread>()
            publisher.publish(id, PluginServiceHandler { _, context ->
                observedThread.set(Thread.currentThread())
                val submission = publisherOwner.submit(
                    IoOptions(timeoutMillis = 2000),
                    applicationTarget.sink<IoResult> { result ->
                        assertEquals(IoResult.Completed(IoValue.Text("async")), result)
                        context.complete((result as IoResult.Completed).value)
                    },
                ) {
                    IoValue.Text("async")
                }
                assertInstanceOf(IoSubmission.Accepted::class.java, submission)
            })

            val consumer = appOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val consumerTarget = applicationSink(consumer)
            val delivered = AtomicReference<IoResult>()
            val callbackThread = AtomicReference<Thread>()
            val workerThread = AtomicReference<Thread>()
            val submission = AtomicReference<IoSubmission>()
            val worker = Thread {
                workerThread.set(Thread.currentThread())
                submission.set(service.request(
                    PluginServiceCall(id, "settle"),
                    consumerTarget.sink<IoResult> {
                        callbackThread.set(Thread.currentThread())
                        delivered.set(it)
                    },
                ))
            }
            worker.start()
            worker.join(2000)

            assertInstanceOf(IoSubmission.Accepted::class.java, submission.get())
            assertNotSame(Thread.currentThread(), workerThread.get())
            assertNull(observedThread.get())
            assertEquals(1, broker.drain().handled)
            assertEquals(Thread.currentThread(), observedThread.get())
            drainUntil(runtime) { delivered.get() == null && runtime.stats().outstanding == 0 }
            assertNull(delivered.get())

            assertEquals(1, broker.drain().delivered)
            assertEquals(IoValue.Text("async"), (delivered.get() as IoResult.Completed).value)
            assertEquals(Thread.currentThread(), callbackThread.get())
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `concurrent application requests are each delivered once while the host drains`() {
        val count = 256
        val broker = PluginServiceBroker(maxPendingPerConsumer = count, nanoTime = { 0L })
        val runtime = runtime()
        val worker = Executors.newSingleThreadExecutor()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { call, context -> context.complete(call.payload) })
            val consumer = appOwner(runtime)
            val service = requireNotNull(broker.registry("consumer", consumer) { true }.find(id))
            val target = applicationSink(consumer)
            val deliveries = IntArray(count)
            val receipts = worker.submit<List<TaskTicket>> {
                List(count) { index ->
                    val call = PluginServiceCall(id, "echo", IoValue.Text(index.toString()))
                    val submission = service.request(call, target.sink<IoResult> { result ->
                        assertEquals(IoResult.Completed(call.payload), result)
                        deliveries[index]++
                    }, IoOptions(maxResultBytes = 64))
                    (submission as IoSubmission.Accepted).ticket
                }
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!receipts.isDone && System.nanoTime() < deadline) broker.drain()
            val tickets = receipts.get(5, TimeUnit.SECONDS)
            while (broker.drain().let { it.handled + it.delivered > 0 }) { /* drain the last batch */ }
            assertTrue(deliveries.all { it == 1 })
            assertTrue(tickets.all { it.snapshot().delivery == TaskDelivery.EXECUTED })
        } finally {
            worker.shutdownNow()
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `worker thread rejects room and match targets before stale scope can be accepted`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { _, context -> context.complete(IoValue.Null) })
            val scope = AtomicReference(IoScope(room = "room-a", generation = 1, epoch = 1))
            val consumer = runtime.owner(false, { true }) { scope.get() }
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val roomTarget = roomSink(consumer)
            val matchTarget = matchSink(consumer)
            scope.set(IoScope(room = "room-b", generation = 2, epoch = 2))
            val results = AtomicReference<List<IoSubmission>>(emptyList())
            val worker = Thread {
                results.set(listOf(
                    service.request(PluginServiceCall(id, "room"), roomTarget.sink<IoResult> { }),
                    service.request(PluginServiceCall(id, "match"), matchTarget.sink<IoResult> { }),
                ))
            }
            worker.start()
            worker.join(2000)

            assertEquals(
                listOf(
                    IoSubmission.Rejected(IoFailure.WRONG_THREAD),
                    IoSubmission.Rejected(IoFailure.WRONG_THREAD),
                ),
                results.get(),
            )
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `queued and running cancellation return bounded outcomes`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            val contexts = mutableListOf<PluginServiceCallContext>()
            val calls = AtomicInteger()
            publisher.publish(id, PluginServiceHandler { _, context ->
                calls.incrementAndGet()
                contexts += context
            })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val queuedResult = AtomicReference<IoResult>()

            val queued = service.request(
                PluginServiceCall(id, "queued"),
                roomSink(consumer).sink { queuedResult.set(it) },
            ) as IoSubmission.Accepted
            assertTrue(queued.ticket.cancel())
            broker.drain()
            assertEquals(IoResult.CancelledBeforeStart, queuedResult.get())
            assertEquals(0, calls.get())

            val runningResult = AtomicReference<IoResult>()
            val running = service.request(
                PluginServiceCall(id, "running"),
                roomSink(consumer).sink { runningResult.set(it) },
            ) as IoSubmission.Accepted
            broker.drain()
            assertEquals(1, calls.get())
            assertEquals("room-consumer", contexts.single().callerId)
            assertFalse(contexts.single().cancellation.isCancellationRequested())
            assertTrue(running.ticket.cancel())
            assertTrue(contexts.single().cancellation.isCancellationRequested())
            broker.drain()
            assertEquals(IoResult.OutcomeUnknown(running.ticket.snapshot().id), runningResult.get())
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `consumer close prevents a late completion from invoking its callback`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            val context = AtomicReference<PluginServiceCallContext>()
            publisher.publish(id, PluginServiceHandler { _, callContext -> context.set(callContext) })
            val active = java.util.concurrent.atomic.AtomicBoolean(true)
            val consumer = runtime.owner(false, active::get) { IoScope(room = "room-1") }
            val service = requireNotNull(broker.registry("room-consumer", consumer, active = active::get).find(id))
            val callbacks = AtomicInteger()
            service.request(
                PluginServiceCall(id, "settle"),
                roomSink(consumer).sink { callbacks.incrementAndGet() },
            )
            broker.drain()

            active.set(false)
            consumer.close()
            assertTrue(context.get().cancellation.isCancellationRequested())
            assertFalse(context.get().complete(IoValue.Text("late")))
            broker.drain()

            assertEquals(0, callbacks.get())
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `provider close after committed async work returns unknown and revokes handles`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisherOwner = appOwner(runtime)
            val publisher = broker.registry("application-owner", publisherOwner) { true }
            val applicationTarget = captured(publisherOwner.targets.application())
            val context = AtomicReference<PluginServiceCallContext>()
            val committed = CountDownLatch(1)
            val registration = publisher.publish(id, PluginServiceHandler { _, callContext ->
                context.set(callContext)
                publisherOwner.submit(
                    IoOptions(timeoutMillis = 2000),
                    applicationTarget.sink<IoResult> { result ->
                        assertFalse(callContext.complete((result as IoResult.Completed).value))
                    },
                ) {
                    committed.countDown()
                    IoValue.Null
                }
            })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val delivered = AtomicReference<IoResult>()
            val accepted = service.request(
                PluginServiceCall(id, "settle"),
                roomSink(consumer).sink { delivered.set(it) },
            ) as IoSubmission.Accepted
            broker.drain()
            assertTrue(committed.await(2, TimeUnit.SECONDS))

            registration.close()
            assertTrue(context.get().cancellation.isCancellationRequested())
            assertNull(broker.registry("room-consumer", consumer) { true }.find(id))
            assertFalse(context.get().complete(IoValue.Null))
            drainUntil(runtime) { runtime.stats().outstanding == 0 }
            broker.drain()

            assertEquals(IoResult.OutcomeUnknown(accepted.ticket.snapshot().id), delivered.get())
            assertEquals(
                IoSubmission.Rejected(IoFailure.OWNER_CLOSED),
                service.request(PluginServiceCall(id, "late"), roomSink(consumer).sink { }),
            )
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `queued request revoked before handler returns explicit owner closed`() {
        val broker = PluginServiceBroker(maxPendingBytes = 70, maxPendingBytesPerConsumer = 70)
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            val calls = AtomicInteger()
            val registration = publisher.publish(id, PluginServiceHandler { _, context ->
                calls.incrementAndGet()
                context.complete(IoValue.Null)
            })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val delivered = AtomicReference<IoResult>()
            service.request(
                PluginServiceCall(id, "queued", IoValue.Text("x".repeat(50))),
                roomSink(consumer).sink { delivered.set(it) },
                IoOptions(maxResultBytes = 4),
            )

            registration.close()
            val replacementPublisher = broker.registry("application-owner", appOwner(runtime)) { true }
            replacementPublisher.publish(id, PluginServiceHandler { _, context -> context.complete(IoValue.Null) })
            val replacementService = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                replacementService.request(
                    PluginServiceCall(id, "replacement", IoValue.Text("x".repeat(50))),
                    roomSink(consumer).sink { },
                    IoOptions(maxResultBytes = 4),
                ),
            )
            broker.drain()

            assertEquals(IoResult.Failed(IoFailure.OWNER_CLOSED), delivered.get())
            assertEquals(0, calls.get())
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `handler exceptions and bounded request queues have deterministic outcomes`() {
        val broker = PluginServiceBroker(maxPendingRequests = 2, maxPendingPerConsumer = 1)
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { _, _ -> throw IllegalStateException("boom") })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val failure = AtomicReference<IoResult>()
            val sink: CompletionSink<IoResult> = roomSink(consumer).sink { failure.set(it) }

            val accepted = assertInstanceOf(
                IoSubmission.Accepted::class.java,
                service.request(PluginServiceCall(id, "fail"), sink),
            )
            assertEquals(
                IoSubmission.Rejected(IoFailure.QUEUE_FULL),
                service.request(PluginServiceCall(id, "full"), sink),
            )
            broker.drain()
            broker.drain()
            assertEquals(IoResult.OutcomeUnknown(accepted.ticket.snapshot().id), failure.get())

            val otherConsumer = roomOwner(runtime)
            val otherService = requireNotNull(broker.registry("room-consumer", otherConsumer) { true }.find(id))
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                otherService.request(PluginServiceCall(id, "fail"), roomSink(otherConsumer).sink { }),
            )
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `completion format size and declared failure are conservatively unknown`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { call, context ->
                when (call.method) {
                    "large" -> context.complete(IoValue.Text("x".repeat(128)))
                    "invalid" -> context.complete(IoValue.Text("\uD800"))
                    "failed" -> context.fail(IoFailure.EXECUTION_FAILED)
                    else -> context.complete(IoValue.Null)
                }
            })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))

            listOf("large", "invalid", "failed").forEach { method ->
                val delivered = AtomicReference<IoResult>()
                val accepted = service.request(
                    PluginServiceCall(id, method),
                    roomSink(consumer).sink { delivered.set(it) },
                    IoOptions(maxResultBytes = 16),
                ) as IoSubmission.Accepted
                broker.drain()
                broker.drain()
                assertEquals(IoResult.OutcomeUnknown(accepted.ticket.snapshot().id), delivered.get())
            }
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `completion after deadline is rejected and reported unknown`() {
        val now = AtomicLong(0)
        val broker = PluginServiceBroker(nanoTime = now::get)
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            val context = AtomicReference<PluginServiceCallContext>()
            publisher.publish(id, PluginServiceHandler { _, callContext -> context.set(callContext) })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val delivered = AtomicReference<IoResult>()
            val accepted = service.request(
                PluginServiceCall(id, "late"),
                roomSink(consumer).sink { delivered.set(it) },
                IoOptions(timeoutMillis = 10),
            ) as IoSubmission.Accepted
            broker.drain()

            now.set(11_000_000)
            assertFalse(context.get().complete(IoValue.Text("too late")))
            broker.drain()

            assertEquals(IoResult.OutcomeUnknown(accepted.ticket.snapshot().id), delivered.get())
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `delivery refreshes consumer scope and ticket reports dropped`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { _, context -> context.complete(IoValue.Null) })
            val scope = AtomicReference(IoScope(room = "room-a"))
            val consumer = runtime.owner(false, { true }) { scope.get() }
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val callbacks = AtomicInteger()
            val accepted = service.request(
                PluginServiceCall(id, "read"),
                roomSink(consumer).sink { callbacks.incrementAndGet() },
            ) as IoSubmission.Accepted
            broker.drain()

            scope.set(IoScope(room = "room-b"))
            broker.drain()

            assertEquals(0, callbacks.get())
            assertEquals(TaskDelivery.DROPPED, accepted.ticket.snapshot().delivery)
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `request rejects sink from another consumer lease before enqueue`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { _, context -> context.complete(IoValue.Null) })
            val sinkOwner = roomOwner(runtime)
            val requestOwner = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", requestOwner) { true }.find(id))

            assertEquals(
                IoSubmission.Rejected(IoFailure.STALE_TARGET),
                service.request(PluginServiceCall(id, "read"), roomSink(sinkOwner).sink { }),
            )

            val expiringSink: CompletionSink<IoResult> = roomSink(sinkOwner).sink { }
            sinkOwner.close()
            assertEquals(
                IoSubmission.Rejected(IoFailure.STALE_TARGET),
                service.request(PluginServiceCall(id, "read"), expiringSink),
            )
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `consumer owner close and broker close finalize tickets without drain`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { _, context -> context.complete(IoValue.Null) })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val first = service.request(
                PluginServiceCall(id, "owner-close"),
                roomSink(consumer).sink { },
            ) as IoSubmission.Accepted

            consumer.close()
            assertEquals(TaskExecution.FINISHED, first.ticket.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, first.ticket.snapshot().delivery)

            val secondConsumer = roomOwner(runtime)
            val secondService = requireNotNull(broker.registry("room-consumer", secondConsumer) { true }.find(id))
            val second = secondService.request(
                PluginServiceCall(id, "broker-close"),
                roomSink(secondConsumer).sink { },
            ) as IoSubmission.Accepted

            broker.close()
            assertEquals(TaskExecution.FINISHED, second.ticket.snapshot().execution)
            assertEquals(TaskDelivery.DROPPED, second.ticket.snapshot().delivery)
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `request byte budgets bound global and per consumer reservations`() {
        val broker = PluginServiceBroker(
            maxPendingRequests = 10,
            maxPendingPerConsumer = 10,
            maxPendingBytes = 130,
            maxPendingBytesPerConsumer = 70,
        )
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { _, context -> context.complete(IoValue.Null) })
            val firstConsumer = roomOwner(runtime)
            val secondConsumer = roomOwner(runtime)
            val thirdConsumer = roomOwner(runtime)
            val firstService = requireNotNull(broker.registry("room-consumer", firstConsumer) { true }.find(id))
            val secondService = requireNotNull(broker.registry("room-consumer", secondConsumer) { true }.find(id))
            val thirdService = requireNotNull(broker.registry("room-consumer", thirdConsumer) { true }.find(id))
            val call = PluginServiceCall(id, "reserve", IoValue.Text("x".repeat(50)))
            val options = IoOptions(maxResultBytes = 4)

            val first = firstService.request(
                call,
                roomSink(firstConsumer).sink { },
                options,
            ) as IoSubmission.Accepted
            assertEquals(
                IoSubmission.Rejected(IoFailure.QUEUE_FULL),
                firstService.request(call, roomSink(firstConsumer).sink { }, options),
            )
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                secondService.request(call, roomSink(secondConsumer).sink { }, options),
            )
            assertEquals(
                IoSubmission.Rejected(IoFailure.QUEUE_FULL),
                thirdService.request(call, roomSink(thirdConsumer).sink { }, options),
            )

            assertTrue(first.ticket.cancel())
            broker.drain()
            assertInstanceOf(
                IoSubmission.Accepted::class.java,
                thirdService.request(call, roomSink(thirdConsumer).sink { }, options),
            )
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `oversized and over deep request values are rejected before acceptance`() {
        val broker = PluginServiceBroker(maxRequestBytes = 128)
        val runtime = runtime()
        try {
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, PluginServiceHandler { _, context -> context.complete(IoValue.Null) })
            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))
            val sink: CompletionSink<IoResult> = roomSink(consumer).sink { }

            assertEquals(
                IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT),
                service.request(PluginServiceCall(id, "write", IoValue.Text("x".repeat(256))), sink),
            )
            var nested: IoValue = IoValue.Null
            repeat(18) { nested = IoValue.Array(listOf(nested)) }
            assertEquals(
                IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT),
                service.request(PluginServiceCall(id, "write", nested), sink),
            )
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `lookup returns a host proxy instead of provider implementation`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        val jar = root.resolve("service-handler.jar")
        writeHandlerJar(jar)
        val loader = FixtureClassLoader(jar)
        try {
            val provider = Class.forName(ServiceHandlerFixture::class.java.name, true, loader)
                .getConstructor()
                .newInstance() as PluginServiceHandler
            assertNotSame(ServiceHandlerFixture::class.java.classLoader, provider.javaClass.classLoader)
            val publisher = broker.registry("application-owner", appOwner(runtime)) { true }
            publisher.publish(id, provider)
            val consumer = roomOwner(runtime)
            val proxy = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(id))

            assertNotSame(provider.javaClass, proxy.javaClass)
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
            loader.close()
        }
    }

    @Test
    fun `publication owner enforces namespace and quota and owner close clears pending`() {
        val broker = PluginServiceBroker(maxPublicationsPerOwner = 2)
        val runtime = runtime()
        try {
            val providerOwner = appOwner(runtime)
            val registry = broker.registry("application-owner", providerOwner) { true }
            assertThrows(IllegalStateException::class.java) {
                registry.publish(PluginServiceId("other-owner.ledger", 1)) { _, _ -> }
            }
            registry.publish(PluginServiceId("application-owner", 1)) { _, _ -> }
            registry.publish(PluginServiceId("application-owner.audit", 1)) { _, _ -> }
            assertThrows(IllegalStateException::class.java) {
                registry.publish(PluginServiceId("application-owner.extra", 1)) { _, _ -> }
            }

            val consumer = roomOwner(runtime)
            val service = requireNotNull(broker.registry("room-consumer", consumer) { true }.find(
                PluginServiceId("application-owner", 1),
            ))
            val accepted = service.request(
                PluginServiceCall(PluginServiceId("application-owner", 1), "pending"),
                roomSink(consumer).sink { },
            ) as IoSubmission.Accepted
            providerOwner.close()

            assertNull(registry.find(PluginServiceId("application-owner", 1)))
            assertEquals(TaskExecution.FINISHED, accepted.ticket.snapshot().execution)
            assertTrue(broker.publishedServiceIds().isEmpty())
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `owner quota spans every registry handle of the same lease`() {
        val broker = PluginServiceBroker(maxPublicationsPerOwner = 2)
        val runtime = runtime()
        try {
            val providerOwner = appOwner(runtime)
            val first = broker.registry("application-owner", providerOwner) { true }
            val second = broker.registry("application-owner", providerOwner) { true }
            first.publish(PluginServiceId("application-owner.one", 1)) { _, _ -> }

            // 同一 owner 租约再开一个 registry 句柄不能绕过上限。
            second.publish(PluginServiceId("application-owner.two", 1)) { _, _ -> }
            assertThrows(IllegalStateException::class.java) {
                broker.registry("application-owner", providerOwner) { true }
                    .publish(PluginServiceId("application-owner.three", 1)) { _, _ -> }
            }

            // 撤销其中一个句柄后配额随之释放，另一个句柄的发布仍计入总量。
            first.close()
            second.publish(PluginServiceId("application-owner.three", 1)) { _, _ -> }
            assertThrows(IllegalStateException::class.java) {
                second.publish(PluginServiceId("application-owner.four", 1)) { _, _ -> }
            }
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    @Test
    fun `broker drain enforces owner thread`() {
        val broker = PluginServiceBroker()
        val runtime = runtime()
        try {
            val drainError = AtomicReference<Throwable>()
            val thread = Thread {
                drainError.set(runCatching { broker.drain() }.exceptionOrNull())
            }
            thread.start()
            thread.join(2000)

            assertInstanceOf(IllegalStateException::class.java, drainError.get())
        } finally {
            broker.close()
            runtime.close()
            runtime.awaitTermination(2000)
        }
    }

    private fun runtime() = PluginIoRuntime(workers = 1, maxTasks = 16, perOwner = 8)

    private fun appOwner(runtime: PluginIoRuntime) = runtime.owner(true, { true })

    private fun roomOwner(runtime: PluginIoRuntime) =
        runtime.owner(false, { true }) { IoScope(room = "room-1") }

    private fun roomSink(owner: PluginIoRuntime.Owner): tserver.api.io.CallbackTarget =
        captured(owner.targets.currentRoom())

    private fun matchSink(owner: PluginIoRuntime.Owner): tserver.api.io.CallbackTarget =
        captured(owner.targets.currentMatch())

    private fun applicationSink(owner: PluginIoRuntime.Owner): tserver.api.io.CallbackTarget =
        captured(owner.targets.application())

    private fun captured(result: CallbackTargetResult): tserver.api.io.CallbackTarget =
        assertInstanceOf(CallbackTargetResult.Captured::class.java, result).target

    private fun drainUntil(runtime: PluginIoRuntime, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!condition() && System.nanoTime() < deadline) {
            runtime.drain()
            if (!condition()) Thread.sleep(1)
        }
        assertTrue(condition())
    }

    private fun writeHandlerJar(file: Path) {
        val classFile = ServiceHandlerFixture::class.java.name.replace('.', '/') + ".class"
        val bytes = requireNotNull(ServiceHandlerFixture::class.java.getResourceAsStream("/$classFile"))
            .use { it.readBytes() }
        JarOutputStream(Files.newOutputStream(file)).use { jar ->
            jar.putNextEntry(JarEntry(classFile))
            jar.write(bytes)
            jar.closeEntry()
        }
    }

    private fun assertTicketDetached(ticket: TaskTicket) {
        val snapshot = ticket.snapshot()
        assertEquals(TaskExecution.FINISHED, snapshot.execution)
        assertEquals(TaskDelivery.EXECUTED, snapshot.delivery)
        val requestField = ticket.javaClass.declaredFields.single { it.name == "request" }
            .apply { isAccessible = true }
        val pending = requestField.get(ticket)
        listOf("call", "sink", "publication", "consumer", "consumerActive").forEach { name ->
            assertNull(pending.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(pending), name)
        }
    }
}

/** Loaded from a separate jar by the classloader-isolation test. */
class ServiceHandlerFixture : PluginServiceHandler {
    override fun handle(call: PluginServiceCall, context: PluginServiceCallContext) {
        context.complete(IoValue.Null)
    }
}

private class FixtureClassLoader(file: Path) : URLClassLoader(
    arrayOf(file.toUri().toURL()),
    PluginServiceHandler::class.java.classLoader,
) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (name == ServiceHandlerFixture::class.java.name) {
            synchronized(getClassLoadingLock(name)) {
                val loaded = findLoadedClass(name) ?: runCatching { findClass(name) }.getOrNull()
                if (loaded != null) {
                    if (resolve) resolveClass(loaded)
                    return loaded
                }
            }
        }
        return super.loadClass(name, resolve)
    }
}
