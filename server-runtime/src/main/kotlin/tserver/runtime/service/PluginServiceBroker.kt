package tserver.runtime.service

import tserver.api.Registration
import tserver.api.io.CancellationSignal
import tserver.api.io.CompletionSink
import tserver.api.io.IoFailure
import tserver.api.io.IoOptions
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.io.TaskDelivery
import tserver.api.io.TaskExecution
import tserver.api.io.TaskSnapshot
import tserver.api.io.TaskTicket
import tserver.api.service.PluginService
import tserver.api.service.PluginServiceCall
import tserver.api.service.PluginServiceCallContext
import tserver.api.service.PluginServiceHandler
import tserver.api.service.PluginServiceId
import tserver.api.service.PluginServiceRegistry
import tserver.runtime.io.PluginIoRuntime
import tserver.runtime.io.ServiceSinkKind
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap
import java.util.logging.Level
import java.util.logging.Logger

data class PluginServiceDrainResult(val handled: Int, val delivered: Int)

/**
 * 单进程宿主内的官方服务注册表和宿主线程调度器。
 *
 * 请求先在调用方 IO 租约中排队；只有 [drain] 会在宿主线程从有界队列取出请求并调用
 * provider handler。handler 必须立即提交异步宿主工作并返回，完成后调用 completion。
 * completion 被 broker 放入有界完成队列，下一次 [drain] 在宿主线程投递给消费者。
 */
class PluginServiceBroker(
    private val maxRequestBytes: Int = MAX_REQUEST_BYTES,
    private val maxPendingRequests: Int = MAX_PENDING_REQUESTS,
    private val maxPendingPerConsumer: Int = MAX_PENDING_PER_CONSUMER,
    private val maxPendingBytes: Long = MAX_PENDING_BYTES,
    private val maxPendingBytesPerConsumer: Long = MAX_PENDING_BYTES_PER_CONSUMER,
    private val maxHandlersPerDrain: Int = 16,
    private val maxCompletionsPerDrain: Int = 32,
    private val drainBudgetNanos: Long = 2_000_000L,
    private val hostThread: Thread = Thread.currentThread(),
    private val nanoTime: () -> Long = System::nanoTime,
    private val maxPublicationsPerOwner: Int = MAX_PUBLICATIONS_PER_OWNER,
) {
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private val logger = Logger.getLogger(javaClass.name)
    private val publications = LinkedHashMap<PluginServiceId, Publication>()
    private val handlers = ArrayDeque<Pending>()
    private val ready = ArrayDeque<Pending>()
    private val pending = LinkedHashMap<Long, Pending>()
    private val consumerBudgets = IdentityHashMap<PluginIoRuntime.Owner, ConsumerBudget>()
    private val consumerCloseHooks = IdentityHashMap<PluginIoRuntime.Owner, tserver.api.Registration>()
    private val publishersByOwner = IdentityHashMap<PluginIoRuntime.Owner, MutableSet<Publisher>>()
    private val monitoredConsumers = IdentityHashMap<PluginIoRuntime.Owner, Unit>()
    private var nextRequestId = 0L
    private var reservedBytes = 0L
    private var draining = false
    private var closed = false
    private var submissionsPaused = false

    init {
        require(maxRequestBytes in 1..MAX_REQUEST_BYTES)
        require(maxPendingRequests > 0 && maxPendingPerConsumer in 1..maxPendingRequests)
        require(maxPendingBytes > 0 && maxPendingBytesPerConsumer in 1..maxPendingBytes)
        require(maxHandlersPerDrain > 0 && maxCompletionsPerDrain > 0 && drainBudgetNanos > 0)
        require(maxPublicationsPerOwner in 1..MAX_PUBLICATIONS_PER_OWNER)
    }

    /** 为一个插件租约创建统一 registry；owner 关闭时撤销发现句柄和全部发布。 */
    fun registry(ownerId: String, owner: PluginIoRuntime.Owner, active: () -> Boolean): Publisher {
        require(ownerId.isNotBlank() && ownerId.length <= 128)
        monitorConsumer(owner)
        return synchronized(lock) {
            check(!closed) { "插件服务 broker 已关闭" }
            Publisher(ownerId, owner, active).also {
                publishersByOwner.getOrPut(owner) { Collections.newSetFromMap(IdentityHashMap()) }.add(it)
            }
        }.also { it.attachOwnerClose() }
    }

    fun revokeOwner(ownerId: String) {
        synchronized(lock) {
            publications.values.filter { it.ownerId == ownerId }.forEach { revokeLocked(it) }
        }
    }


    fun publishedServiceIds(): Set<PluginServiceId> = synchronized(lock) {
        Collections.unmodifiableSet(LinkedHashSet(publications.keys))
    }

    /**
     * 宿主线程调用。先投递已完成的响应，再从请求队列调用 handler；两者均受数量与时间预算限制。
     */
    internal class DrainBoundary internal constructor(
        internal val broker: PluginServiceBroker,
        internal val readyIds: Set<Long>,
        internal val handlerIds: Set<Long>,
    ) { internal var consumed = false }

    internal fun captureBoundary(): DrainBoundary {
        check(Thread.currentThread() === hostThread && !draining)
        expire(nanoTime())
        return synchronized(lock) { DrainBoundary(this,
            ready.filter { it.state == State.READY }.mapTo(linkedSetOf()) { it.id },
            handlers.filter { it.state == State.QUEUED }.mapTo(linkedSetOf()) { it.id }) }
    }

    fun drain(
        maxHandlers: Int = maxHandlersPerDrain,
        maxCompletions: Int = maxCompletionsPerDrain,
        maxNanos: Long = drainBudgetNanos,
    ): PluginServiceDrainResult = drain(captureBoundary(), maxHandlers, maxCompletions, maxNanos)

    internal fun drain(
        boundary: DrainBoundary,
        maxHandlers: Int = maxHandlersPerDrain,
        maxCompletions: Int = maxCompletionsPerDrain,
        maxNanos: Long = drainBudgetNanos,
    ): PluginServiceDrainResult {
        check(boundary.broker === this && !boundary.consumed) { "Service boundary must belong to this broker and be single use" }
        boundary.consumed = true
        check(Thread.currentThread() === hostThread) { "插件服务只能在宿主线程 drain" }
        check(!draining) { "插件服务 drain 不可重入" }
        require(maxHandlers > 0 && maxCompletions > 0 && maxNanos >= 0)
        draining = true
        val started = nanoTime()
        try {
            expire(nanoTime())
            val delivered = deliverReady(maxCompletions, started + maxNanos, boundary.readyIds)
            val handled = invokeHandlers(maxHandlers, started + maxNanos, boundary.handlerIds)
            return PluginServiceDrainResult(handled, delivered)
        } finally {
            draining = false
        }
    }

    internal fun pauseSubmissionsIfDrained(): Boolean = synchronized(lock) {
        check(Thread.currentThread() === hostThread)
        if (closed || draining || submissionsPaused || pending.isNotEmpty()) return@synchronized false
        submissionsPaused = true
        true
    }

    internal fun resumeSubmissions() = synchronized(lock) {
        check(Thread.currentThread() === hostThread)
        submissionsPaused = false
    }

    /** 撤销所有发布并丢弃未完成请求；已有消费者的过期代理会保持失效。 */
    fun close() {
        val hooks = synchronized(lock) {
            if (closed) return
            closed = true
            publications.values.toList().forEach { publication ->
                publication.revoked = true
                publication.handler = null
                publication.publisher.removeOwned(publication)
            }
            pending.values.toList().forEach { finalizeLocked(it, TaskDelivery.DROPPED) }
            val currentHooks = consumerCloseHooks.values.toList()
            consumerCloseHooks.clear()
            publishersByOwner.values.flatten().forEach { publisher ->
                publisher.revokedForBrokerClose()
            }
            publishersByOwner.clear()
            monitoredConsumers.clear()
            consumerBudgets.clear()
            publications.clear()
            handlers.clear()
            pending.clear()
            reservedBytes = 0
            currentHooks
        }
        hooks.forEach { hook ->
            try {
                hook.close()
            } catch (_: Exception) {
                // Broker 已关闭；失效 hook 不阻断其余清理。
            }
        }
    }

    inner class Publisher internal constructor(
        private val ownerId: String,
        private val owner: PluginIoRuntime.Owner,
        private val active: () -> Boolean,
    ) : PluginServiceRegistry, AutoCloseable {
        private val owned = LinkedHashSet<Publication>()
        private var revoked = false
        private var ownerCloseHook: tserver.api.Registration? = null

        internal fun attachOwnerClose() {
            ownerCloseHook = owner.onServiceClose { close() }
        }

        internal fun revokedForBrokerClose() {
            revoked = true
            owned.clear()
            ownerCloseHook = null
        }

        override fun publish(id: PluginServiceId, handler: PluginServiceHandler): Registration {
            check(Thread.currentThread() === hostThread) { "插件服务注册必须在宿主线程执行" }
            check(activeSafely()) { "插件服务租约已撤销" }
            val publication = synchronized(lock) {
                check(!closed) { "插件服务 broker 已关闭" }
                check(!revoked) { "插件服务租约已撤销" }
                check(id.value == ownerId || id.value.startsWith("$ownerId.")) {
                    "插件服务 ID 必须位于 owner 命名空间：${id.value}"
                }
                check(publishersByOwner[owner].orEmpty().sumOf { it.ownedCount() } < maxPublicationsPerOwner) { "插件服务 owner 发布数量超限" }
                check(publications[id] == null) { "插件服务 ID 已注册：${id.value}" }
                Publication(id, ownerId, handler, this).also {
                    publications[id] = it
                    owned += it
                }
            }
            return Registration {
                synchronized(lock) {
                    if (publication.revoked || revoked) return@Registration
                    revokeLocked(publication)
                }
            }
        }

        override fun find(id: PluginServiceId): PluginService? {
            if (!activeSafely()) return null
            val publication = synchronized(lock) {
                if (closed || revoked) return null
                publications[id]
            } ?: return null
            return publication.takeIf(Publication::isActive)?.let {
                LookupHandle(it, owner, ownerId, active)
            }
        }

        override fun close() {
            val hook = synchronized(lock) {
                if (revoked) return
                revoked = true
                owned.toList().forEach(::revokeLocked)
                owned.clear()
                publishersByOwner[owner]?.remove(this)
                if (publishersByOwner[owner].isNullOrEmpty()) publishersByOwner.remove(owner)
                ownerCloseHook.also { ownerCloseHook = null }
            }
            hook?.close()
        }

        internal fun activeSafely(): Boolean = activeSafely(active)

        internal fun ownedCount(): Int = owned.size

        internal fun removeOwned(publication: Publication) {
            owned.remove(publication)
        }
    }

    private inner class LookupHandle(
        private val publication: Publication,
        private val consumer: PluginIoRuntime.Owner,
        private val callerId: String,
        private val consumerActive: () -> Boolean,
    ) : PluginService {
        override fun request(
            call: PluginServiceCall,
            sink: CompletionSink<IoResult>,
            options: IoOptions,
        ): IoSubmission {
            if (call.service != publication.id) return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            if (options.timeoutMillis !in 1..60000 ||
                options.maxResultBytes !in 1..4 * 1024 * 1024) {
                return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
            if (!publication.isActive()) return IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
            if (!activeSafely(consumerActive)) return IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
            val prepared = copy(call) ?: return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            val sinkInfo = consumer.serviceSinkInfo(sink) ?: return IoSubmission.Rejected(IoFailure.STALE_TARGET)
            if (Thread.currentThread() !== hostThread && sinkInfo.kind != ServiceSinkKind.APPLICATION) {
                return IoSubmission.Rejected(IoFailure.WRONG_THREAD)
            }
            if (!sinkInfo.valid) return IoSubmission.Rejected(IoFailure.STALE_TARGET)
            return synchronized(lock) {
                if (closed || !monitoredConsumers.containsKey(consumer) ||
                    publication.revoked || publication.handler == null) {
                    return@synchronized IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
                }
                if (submissionsPaused) return@synchronized IoSubmission.Rejected(IoFailure.UNAVAILABLE)
                val budget = consumerBudgets.getOrPut(consumer) { ConsumerBudget() }
                val reservation = prepared.bytes.toLong() + options.maxResultBytes
                if (pending.size >= maxPendingRequests ||
                    budget.requests >= maxPendingPerConsumer ||
                    reservedBytes + reservation > maxPendingBytes ||
                    budget.bytes + reservation > maxPendingBytesPerConsumer) {
                    return@synchronized IoSubmission.Rejected(IoFailure.QUEUE_FULL)
                }
                val now = nanoTime()
                val request = Pending(
                    id = ++nextRequestId,
                    call = prepared.call,
                    inputBytes = prepared.bytes,
                    publication = publication,
                    consumer = consumer,
                    callerId = callerId,
                    consumerActive = consumerActive,
                    sink = sink,
                    options = options,
                    acceptedAt = now,
                    deadline = now + options.timeoutMillis * 1_000_000,
                    reservedBytes = reservation,
                )
                budget.requests += 1
                budget.bytes += reservation
                reservedBytes += reservation
                pending[request.id] = request
                handlers += request
                IoSubmission.Accepted(ServiceTicket(request))
            }
        }
    }

    internal inner class Publication(
        val id: PluginServiceId,
        val ownerId: String,
        handler: PluginServiceHandler,
        internal val publisher: Publisher,
    ) {
        @Volatile internal var handler: PluginServiceHandler? = handler
        @Volatile internal var revoked = false

        fun isActive(): Boolean = !revoked && handler != null && publisher.activeSafely()

        fun revoke() {
            synchronized(lock) {
                revokeLocked(this)
            }
        }
    }

    private inner class Pending(
        val id: Long,
        call: PluginServiceCall,
        val inputBytes: Int,
        publication: Publication,
        consumer: PluginIoRuntime.Owner,
        val callerId: String,
        consumerActive: () -> Boolean,
        sink: CompletionSink<IoResult>,
        val options: IoOptions,
        val acceptedAt: Long,
        val deadline: Long,
        var reservedBytes: Long,
    ) {
        val serviceId = call.service
        var call: PluginServiceCall? = call
        var publication: Publication? = publication
        var consumer: PluginIoRuntime.Owner? = consumer
        var consumerActive: (() -> Boolean)? = consumerActive
        var sink: CompletionSink<IoResult>? = sink
        var state = State.QUEUED
        var cancellationRequested = false
        var outcome: IoResult? = null
        var delivery = TaskDelivery.RESERVED

        val cancellation = CancellationSignal { synchronized(lock) { cancellationRequested } }
    }

    private enum class State { QUEUED, HANDLING, READY, DELIVERING, FINISHED }

    private inner class ServiceTicket(private val request: Pending) : TaskTicket {
        override fun snapshot(): TaskSnapshot = synchronized(lock) {
            val execution = when (request.state) {
                State.QUEUED -> TaskExecution.QUEUED
                State.HANDLING -> TaskExecution.RUNNING
                else -> TaskExecution.FINISHED
            }
            val delivery = when (request.state) {
                State.READY, State.DELIVERING -> TaskDelivery.READY
                State.FINISHED -> request.delivery
                else -> TaskDelivery.RESERVED
            }
            TaskSnapshot(request.id, execution, delivery, request.cancellationRequested)
        }

        override fun cancel(): Boolean = synchronized(lock) {
            when (request.state) {
                State.QUEUED -> {
                    request.cancellationRequested = true
                    handlers.remove(request)
                    finishLocked(request, IoResult.CancelledBeforeStart)
                    true
                }
                State.HANDLING -> {
                    request.cancellationRequested = true
                    finishLocked(request, IoResult.OutcomeUnknown(request.id))
                    true
                }
                else -> false
            }
        }
    }

    private inner class CallContext(private val request: Pending) : PluginServiceCallContext {
        override val callerId: String get() = request.callerId
        override val cancellation: CancellationSignal get() = request.cancellation

        override fun complete(value: IoValue): Boolean = complete(request) {
            val copied = copyValue(value, request.options.maxResultBytes)
            IoResult.Completed(copied.value)
        }

        override fun fail(reason: IoFailure): Boolean = complete(request) {
            logger.log(Level.FINE, "provider 报告失败，结果保守标记未知：service=${request.serviceId.value}, reason=$reason")
            IoResult.OutcomeUnknown(request.id)
        }
    }

    private inline fun complete(request: Pending, result: () -> IoResult): Boolean {
        if (Thread.currentThread() !== hostThread) return false
        if (synchronized(lock) { request.state != State.HANDLING }) return false
        val consumerActive = request.consumerActive
        if (consumerActive == null || !activeSafely(consumerActive)) {
            drop(request, TaskDelivery.DROPPED)
            return false
        }
        if (nanoTime() >= request.deadline) {
            return synchronized(lock) {
                if (request.state != State.HANDLING) return@synchronized false
                request.cancellationRequested = true
                finishLocked(request, IoResult.OutcomeUnknown(request.id))
                false
            }
        }
        if (request.publication?.isActive() != true) {
            return synchronized(lock) {
                if (request.state != State.HANDLING) return@synchronized false
                finishLocked(request, IoResult.OutcomeUnknown(request.id))
                true
            }
        }
        val outcome = try {
            result()
        } catch (_: ServicePayloadLimit) {
            IoResult.OutcomeUnknown(request.id)
        }
        return synchronized(lock) {
            if (request.state != State.HANDLING) return@synchronized false
            if (nanoTime() >= request.deadline) {
                request.cancellationRequested = true
                finishLocked(request, IoResult.OutcomeUnknown(request.id))
                return@synchronized false
            }
            finishLocked(request, outcome)
            true
        }
    }

    private fun deliverReady(maxCompletions: Int, deadline: Long, eligible: Set<Long>): Int {
        var delivered = 0
        while (delivered < maxCompletions && nanoTime() < deadline) {
            val request = synchronized(lock) {
                ready.removeIf { it.state != State.READY }
                ready.firstOrNull { it.id in eligible }?.also { ready.remove(it) }
            } ?: break
            val outcome = request.outcome
            if (outcome == null) {
                finishDelivery(request, TaskDelivery.DROPPED)
                continue
            }
            val consumerActive = request.consumerActive
            if (consumerActive == null || !activeSafely(consumerActive)) {
                finishDelivery(request, TaskDelivery.DROPPED)
                continue
            }
            synchronized(lock) {
                if (request.state != State.READY) return@synchronized
                request.state = State.DELIVERING
            }
            val sink = request.sink
            if (sink == null) {
                finishDelivery(request, TaskDelivery.DROPPED)
                continue
            }
            val consumer = request.consumer
            if (consumer == null) {
                finishDelivery(request, TaskDelivery.DROPPED)
                continue
            }
            val delivery = try {
                if (consumer.deliverServiceResult(sink, outcome)) {
                    TaskDelivery.EXECUTED
                } else {
                    TaskDelivery.DROPPED
                }
            } catch (error: Throwable) {
                rethrowFatal(error)
                logger.log(Level.WARNING, "插件服务结果回调失败：service=${request.serviceId.value}", error)
                TaskDelivery.FAILED
            }
            finishDelivery(request, delivery)
            if (delivery == TaskDelivery.EXECUTED) delivered += 1
        }
        return delivered
    }

    private fun finishDelivery(request: Pending, delivery: TaskDelivery) {
        synchronized(lock) { finalizeLocked(request, delivery) }
    }

    private fun invokeHandlers(maxHandlers: Int, deadline: Long, eligible: Set<Long>): Int {
        var handled = 0
        while (handled < maxHandlers && nanoTime() < deadline) {
            val request = synchronized(lock) {
                handlers.removeIf { it.state != State.QUEUED }
                handlers.firstOrNull { it.id in eligible }?.also { handlers.remove(it) }
            } ?: break
            if (synchronized(lock) { request.state != State.QUEUED }) continue
            val consumerActive = request.consumerActive
            if (consumerActive == null || !activeSafely(consumerActive)) {
                drop(request, TaskDelivery.DROPPED)
                continue
            }
            if (request.publication?.isActive() != true) {
                synchronized(lock) {
                    if (request.state == State.QUEUED) {
                        finishLocked(request, IoResult.Failed(IoFailure.OWNER_CLOSED))
                    }
                }
                continue
            }
            if (nanoTime() >= request.deadline) {
                synchronized(lock) {
                    if (request.state == State.QUEUED) {
                        finishLocked(request, IoResult.CancelledBeforeStart)
                    }
                }
                continue
            }
            val (handler, call) = synchronized(lock) {
                if (request.state != State.QUEUED) return@synchronized null
                request.state = State.HANDLING
                val currentHandler = request.publication?.handler
                val currentCall = request.call
                if (currentHandler == null || currentCall == null) null else currentHandler to currentCall
            } ?: continue
            handled += 1
            try {
                handler.handle(call, CallContext(request))
            } catch (error: Throwable) {
                synchronized(lock) {
                    if (request.state == State.HANDLING) {
                        finishLocked(request, IoResult.OutcomeUnknown(request.id))
                    }
                }
                rethrowFatal(error)
                logger.log(Level.WARNING, "插件服务 handler 异常：service=${request.serviceId.value}", error)
            }
        }
        return handled
    }

    private fun expire(now: Long) = synchronized(lock) {
        pending.values.forEach { request ->
            if (now < request.deadline) return@forEach
            when (request.state) {
                State.QUEUED -> {
                    handlers.remove(request)
                    finishLocked(request, IoResult.CancelledBeforeStart)
                }
                State.HANDLING -> {
                    request.cancellationRequested = true
                    finishLocked(request, IoResult.OutcomeUnknown(request.id))
                }
                else -> Unit
            }
        }
    }

    /** Caller must hold [lock]. */
    private fun finishLocked(request: Pending, result: IoResult) {
        if (request.state != State.QUEUED && request.state != State.HANDLING) return
        request.state = State.READY
        request.outcome = result
        request.call = null
        if (result is IoResult.Completed) {
            releaseLocked(request, request.inputBytes.toLong())
        } else {
            releaseAllLocked(request)
        }
        ready += request
    }

    private fun drop(request: Pending, delivery: TaskDelivery = TaskDelivery.DROPPED) {
        synchronized(lock) { finalizeLocked(request, delivery) }
    }

    /** Caller must hold [lock]. */
    private fun finalizeLocked(request: Pending, delivery: TaskDelivery) {
        if (request.state == State.FINISHED) return
        if (request.state == State.HANDLING) request.cancellationRequested = true
        handlers.remove(request)
        ready.remove(request)
        request.outcome = null
        request.call = null
        request.sink = null
        request.state = State.FINISHED
        request.delivery = delivery
        pending.remove(request.id, request)
        val consumer = request.consumer
        val budget = consumer?.let(consumerBudgets::get)
        if (budget != null && budget.requests > 0) budget.requests -= 1
        releaseAllLocked(request)
        if (consumer != null) removeEmptyBudgetLocked(consumer)
        request.publication = null
        request.consumer = null
        request.consumerActive = null
    }

    /** Caller must hold [lock]. */
    private fun releaseLocked(request: Pending, requested: Long) {
        val release = minOf(requested.coerceAtLeast(0), request.reservedBytes)
        if (release == 0L) return
        request.reservedBytes -= release
        reservedBytes -= release
        val budget = request.consumer?.let(consumerBudgets::get) ?: return
        budget.bytes = (budget.bytes - release).coerceAtLeast(0)
    }

    /** Caller must hold [lock]. */
    private fun releaseAllLocked(request: Pending) {
        releaseLocked(request, request.reservedBytes)
    }

    /** Caller must hold [lock]. */
    private fun removeEmptyBudgetLocked(consumer: PluginIoRuntime.Owner) {
        val budget = consumerBudgets[consumer] ?: return
        if (budget.requests == 0 && budget.bytes == 0L) consumerBudgets.remove(consumer)
    }

    private fun monitorConsumer(owner: PluginIoRuntime.Owner) {
        synchronized(lock) {
            if (closed || monitoredConsumers.containsKey(owner)) return
            monitoredConsumers[owner] = Unit
        }
        val hook = owner.onServiceClose { consumerClosed(owner) } ?: return
        val closeImmediately = synchronized(lock) {
            if (closed || !monitoredConsumers.containsKey(owner)) {
                true
            } else {
                consumerCloseHooks[owner] = hook
                false
            }
        }
        if (closeImmediately) hook.close()
    }

    private fun consumerClosed(owner: PluginIoRuntime.Owner) {
        synchronized(lock) {
            monitoredConsumers.remove(owner)
            consumerCloseHooks.remove(owner)
            pending.values.toList().filter { it.consumer === owner }.forEach {
                finalizeLocked(it, TaskDelivery.DROPPED)
            }
            consumerBudgets.remove(owner)
        }
    }

    /** Caller must hold [lock]. */
    private fun revokeLocked(publication: Publication) {
        if (publication.revoked) return
        publication.revoked = true
        publication.handler = null
        publications.remove(publication.id, publication)
        pending.values.toList().filter { it.publication === publication }.forEach {
            handlers.remove(it)
            when (it.state) {
                State.QUEUED -> finishLocked(it, IoResult.Failed(IoFailure.OWNER_CLOSED))
                State.HANDLING -> {
                    it.cancellationRequested = true
                    finishLocked(it, IoResult.OutcomeUnknown(it.id))
                }
                else -> Unit
            }
        }
        publication.publisher.removeOwned(publication)
    }

    private fun activeSafely(active: () -> Boolean): Boolean = try {
        active()
    } catch (_: Exception) {
        false
    }

    private fun rethrowFatal(error: Throwable) {
        if (error is VirtualMachineError || error is ThreadDeath) throw error
    }

    private fun copy(call: PluginServiceCall): PreparedCall? = try {
        val copied = copyValue(call.payload, maxRequestBytes)
        PreparedCall(call.copy(payload = copied.value), copied.bytes)
    } catch (_: ServicePayloadLimit) {
        null
    }

    private data class PreparedCall(val call: PluginServiceCall, val bytes: Int)
    private class ConsumerBudget(var requests: Int = 0, var bytes: Long = 0)

    companion object {
        const val MAX_REQUEST_BYTES = 1024 * 1024
        const val MAX_PENDING_REQUESTS = 256
        const val MAX_PENDING_PER_CONSUMER = 32
        const val MAX_PENDING_BYTES = 32L * 1024 * 1024
        const val MAX_PENDING_BYTES_PER_CONSUMER = 8L * 1024 * 1024
        const val MAX_PUBLICATIONS_PER_OWNER = 32
    }
}

private class ServicePayloadLimit : IllegalArgumentException()

private data class CopiedValue(val value: IoValue, val bytes: Int)

/** Bounded deep copy matching the public IO value constraints. */
private fun copyValue(value: IoValue, maxBytes: Int): CopiedValue {
    var bytes = 0L
    var elements = 0

    fun add(count: Long) {
        bytes += count
        if (bytes > maxBytes || bytes > Int.MAX_VALUE) throw ServicePayloadLimit()
    }

    fun text(value: String): String {
        if (value.length.toLong() + bytes > maxBytes ||
            !StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw ServicePayloadLimit()
        }
        add(value.toByteArray(StandardCharsets.UTF_8).size.toLong())
        return value
    }

    fun visit(value: IoValue, depth: Int): IoValue {
        if (depth > 16 || ++elements > 4096) throw ServicePayloadLimit()
        add(8)
        return when (value) {
            IoValue.Null -> IoValue.Null
            is IoValue.Bool -> value
            is IoValue.Number -> value.also {
                if (!it.value.isFinite()) throw ServicePayloadLimit()
            }
            is IoValue.Text -> IoValue.Text(text(value.value))
            is IoValue.Bytes -> {
                add(value.size.toLong())
                IoValue.Bytes(value.value)
            }
            is IoValue.Array -> {
                if (value.values.size + elements > 4096) throw ServicePayloadLimit()
                IoValue.Array(value.values.map { visit(it, depth + 1) })
            }
            is IoValue.Record -> {
                if (value.values.size + elements > 4096) throw ServicePayloadLimit()
                IoValue.Record(value.values.mapKeys { text(it.key) }.mapValues { visit(it.value, depth + 1) })
            }
        }
    }

    return CopiedValue(visit(value, 0), bytes.toInt())
}
