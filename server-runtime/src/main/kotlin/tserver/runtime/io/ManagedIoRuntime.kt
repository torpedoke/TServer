package tserver.runtime.io

import tserver.api.io.CallbackSubmission
import tserver.api.io.CallbackTarget
import tserver.api.io.CallbackTargetFailure
import tserver.api.io.CallbackTargetResult
import tserver.api.io.CallbackTargets
import tserver.api.io.CancellationRequest
import tserver.api.io.CancellationSignal
import tserver.api.io.CompletionSink
import tserver.api.io.HostCallback
import tserver.api.io.IoFailure
import tserver.api.io.IoOptions
import tserver.api.io.IoResult
import tserver.api.io.IoSubmission
import tserver.api.io.IoValue
import tserver.api.io.IoValueValidation
import tserver.api.io.IoWork
import tserver.api.io.PluginIo
import tserver.api.io.TaskDeliveryState
import tserver.api.io.TaskExecutionState
import tserver.api.io.TaskSnapshot
import tserver.api.io.TaskTicket
import java.util.LinkedHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.withLock

/** 运行时额度。上限分全局与单租约两级，受理时原子预留，终态时一次性结算。 */
data class IoRuntimeConfig(
    val workerCount: Int = 2,
    val maxTasks: Int = 256,
    val maxTasksPerOwner: Int = 32,
    val maxCallbacks: Int = 256,
    val maxCallbacksPerOwner: Int = 32,
    val maxReservedBytes: Long = 32L * 1024 * 1024,
    val maxReservedBytesPerOwner: Long = 4L * 1024 * 1024,
    val maxCallbacksPerTurn: Int = 8,
    val maxCallbacksPerOwnerPerTurn: Int = 2,
    val maxCallbackTurnNanos: Long = 2_000_000,
    val idleWaitMillis: Long = 100,
    val closeWaitMillis: Long = 10_000,
) {
    init {
        require(workerCount > 0) { "workerCount 必须为正数" }
        require(maxTasks > 0 && maxTasksPerOwner > 0) { "任务上限必须为正数" }
        require(maxCallbacks > 0 && maxCallbacksPerOwner > 0) { "回投上限必须为正数" }
        require(maxCallbacksPerTurn > 0 && maxCallbacksPerOwnerPerTurn > 0) { "回投批量必须为正数" }
        require(maxReservedBytes > 0 && maxReservedBytesPerOwner > 0) { "字节预算必须为正数" }
        require(maxCallbackTurnNanos > 0) { "单轮回投时间片必须为正数" }
        require(idleWaitMillis > 0 && closeWaitMillis > 0) { "等待期限必须为正数" }
    }
}

/** 运行时状态；关闭只能从 DRAINING 进入 CLOSED 或 CLEANUP_FAILED。 */
enum class IoRuntimeState { RUNNING, DRAINING, CLEANUP_FAILED, CLOSED }

/** 单租约状态；撤销后不再受理任务，回投槽结算完即关闭。 */
enum class IoOwnerState { DRAINING, CLOSED }

/** 只读诊断快照，不含任务正文。 */
data class IoRuntimeStats(
    val state: IoRuntimeState,
    val queued: Int,
    val running: Int,
    val callbackSlots: Int,
    val reservedBytes: Long,
    val accepted: Long,
    val rejected: Long,
    val cancelledBeforeStart: Long,
    val timedOutQueued: Long,
    val timedOutRunning: Long,
    val droppedCallbacks: Long,
    val failedCallbacks: Long,
    val lateCompletions: Long,
)

/**
 * 有界后台任务运行时。
 *
 * 线程契约：
 * - 插件工作只在固定 worker 池执行，不保证任何特定线程；
 * - 插件 handler 只在调用 [drainCallbacks] 的编排线程执行，因此插件观察到的状态
 *   一致性与现有同步回调相同；
 * - 额度、票据状态和回投邮箱在同一把锁下变更，锁内不调用插件代码。
 */
class ManagedIoRuntime(
    private val config: IoRuntimeConfig = IoRuntimeConfig(),
    private val clock: () -> Long = System::nanoTime,
    private val logger: Logger = Logger.getLogger(ManagedIoRuntime::class.java.name),
) : AutoCloseable {
    private val lock = ReentrantLock()
    private val workAvailable = lock.newCondition()
    private val ownerThread: Thread = Thread.currentThread()
    private val ids = AtomicLong()
    private val tokenIds = AtomicLong()
    private val owners = LinkedHashMap<String, OwnerState>()
    private val readyOwners = ArrayDeque<OwnerState>()
    private val callbackOwners = ArrayDeque<OwnerState>()
    private val executor: ExecutorService

    private var queued = 0
    private var running = 0
    private var callbackSlots = 0
    private var reservedBytes = 0L
    private var accepting = true
    private var closeDeadline: Long? = null

    private var acceptedCount = 0L
    private var rejectedCount = 0L
    private var cancelledCount = 0L
    private var timedOutQueuedCount = 0L
    private var timedOutRunningCount = 0L
    private var droppedCallbackCount = 0L
    private var failedCallbackCount = 0L
    private var lateCompletionCount = 0L

    init {
        executor = Executors.newFixedThreadPool(config.workerCount) { runnable ->
            Thread(runnable, "tserver-io-worker").apply { isDaemon = true }
        }
        repeat(config.workerCount) { executor.execute(::workerLoop) }
    }

    /**
     * 为一次插件启用租约创建 IO 视图，只能在编排线程调用。
     *
     * [active] 由宿主提供，表示租约是否仍然有效。它在锁外调用，
     * 因此实现里不能反过来调用本运行时的方法。
     */
    internal fun owner(ownerId: String, active: () -> Boolean): ManagedIoOwner = lock.withLock {
        checkOrchestrationThread("创建 IO owner")
        check(accepting) { "IO 运行时已停止接收任务" }
        require(ownerId.isNotBlank()) { "IO owner id 不能为空" }
        require(owners[ownerId] == null) { "IO owner 重复：$ownerId" }
        val state = OwnerState(ownerId, ownerThread, active) { target, kind ->
            runtimeCapture(target, kind)
        }
        owners[ownerId] = state
        ManagedIoOwner(this, state)
    }

    /** 编排线程推进超时与关闭状态；关闭阶段用它替代阻塞等待。 */
    internal fun advanceLifecycle(): IoRuntimeState = lock.withLock {
        checkOrchestrationThread("推进 IO 生命周期")
        publishExpiredLocked()
        if (accepting) IoRuntimeState.RUNNING else closeStateLocked()
    }

    /**
     * 编排线程执行一批已就绪回投。每轮受条数与时间片双重限制，
     * 多个租约之间轮转，慢 handler 不会独占整轮。
     */
    internal fun drainCallbacks(
        maxCallbacks: Int = config.maxCallbacksPerTurn,
        maxNanos: Long = config.maxCallbackTurnNanos,
    ): Int {
        checkOrchestrationThread("执行 IO 回调")
        if (maxCallbacks <= 0 || maxNanos <= 0) return 0
        lock.withLock { publishExpiredLocked() }
        val started = clock()
        var count = 0
        val served = mutableMapOf<OwnerState, Int>()
        while (count < maxCallbacks && clock() - started < maxNanos) {
            val entry = takeCallback(served) ?: break
            dispatchCallback(entry)
            count++
        }
        return count
    }

    /** 开始关闭：撤销全部回投目标，取消排队任务，不再受理新任务。 */
    internal fun beginClose(deadlineMillis: Long = config.closeWaitMillis): IoRuntimeState =
        lock.withLock {
            checkOrchestrationThread("开始关闭 IO 运行时")
            if (closeDeadline == null) {
                closeDeadline = clock() + TimeUnit.MILLISECONDS.toNanos(deadlineMillis)
            }
            accepting = false
            owners.values.toList().forEach { revokeLocked(it) }
            workAvailable.signalAll()
            closeStateLocked()
        }

    /** 非阻塞推进关闭；清空回投槽后返回 CLOSED，超过期限返回 CLEANUP_FAILED。 */
    internal fun pollClose(): IoRuntimeState = lock.withLock {
        checkOrchestrationThread("推进 IO 关闭")
        publishExpiredLocked()
        closeStateLocked()
    }

    internal fun stats(): IoRuntimeStats = lock.withLock {
        IoRuntimeStats(
            state = if (accepting) IoRuntimeState.RUNNING else closeStateLocked(),
            queued = queued,
            running = running,
            callbackSlots = callbackSlots,
            reservedBytes = reservedBytes,
            accepted = acceptedCount,
            rejected = rejectedCount,
            cancelledBeforeStart = cancelledCount,
            timedOutQueued = timedOutQueuedCount,
            timedOutRunning = timedOutRunningCount,
            droppedCallbacks = droppedCallbackCount,
            failedCallbacks = failedCallbackCount,
            lateCompletions = lateCompletionCount,
        )
    }

    /** 尽力关闭：撤销入口、中断 worker 并等待其终止，不等待插件任务自然结束。 */
    override fun close() {
        beginClose()
        executor.shutdownNow()
        if (!executor.awaitTermination(config.closeWaitMillis, TimeUnit.MILLISECONDS)) {
            logger.warning("IO worker 未在期限内终止")
        }
    }

    internal fun submit(
        owner: OwnerState,
        options: IoOptions,
        completion: CompletionSink<IoResult>,
        work: IoWork,
    ): IoSubmission {
        val target = completion.target as? ManagedTarget
            ?: return reject(IoFailure.STALE_TARGET)
        if (target.owner !== owner) return reject(IoFailure.STALE_TARGET)
        if (!owner.isActive()) return reject(IoFailure.OWNER_CLOSED)
        return lock.withLock {
            when {
                !accepting -> reject(IoFailure.SERVICE_CLOSED)
                owner.revoked || !target.valid -> reject(IoFailure.OWNER_CLOSED)
                owner.queued + owner.running >= config.maxTasksPerOwner ||
                    queued + running >= config.maxTasks -> reject(IoFailure.QUEUE_FULL)
                owner.callbackSlots >= config.maxCallbacksPerOwner ||
                    callbackSlots >= config.maxCallbacks -> reject(IoFailure.QUEUE_FULL)
                owner.reservedBytes + options.maxResultBytes > config.maxReservedBytesPerOwner ||
                    reservedBytes + options.maxResultBytes > config.maxReservedBytes ->
                    reject(IoFailure.RESULT_BUDGET_EXCEEDED)
                else -> {
                    val task = ManagedTask(
                        id = "io-" + ids.incrementAndGet(),
                        label = options.label,
                        owner = owner,
                        target = target,
                        options = options,
                        work = work,
                        acceptedNanos = clock(),
                        timeoutNanos = TimeUnit.MILLISECONDS.toNanos(options.responseTimeoutMillis),
                        deliver = { result -> completion.handler.handle(result) },
                        cancelAction = ::requestCancellation,
                    )
                    owner.tasks[task.id] = task
                    owner.queue.addLast(task)
                    owner.queued++
                    reserveCallbackSlotLocked(owner, options.maxResultBytes.toLong())
                    queued++
                    acceptedCount++
                    if (readyOwners.none { it === owner }) readyOwners.addLast(owner)
                    workAvailable.signal()
                    IoSubmission.Accepted(task)
                }
            }
        }
    }

    internal fun post(
        owner: OwnerState,
        target: CallbackTarget,
        value: IoValue,
        handler: HostCallback<IoValue>,
    ): CallbackSubmission {
        val managed = target as? ManagedTarget
            ?: return rejectCallback(IoFailure.STALE_TARGET)
        if (managed.owner !== owner) return rejectCallback(IoFailure.STALE_TARGET)
        val bytes = when (val validation = IoValue.validate(value)) {
            is IoValueValidation.Valid -> validation.encodedBytes.toLong()
            is IoValueValidation.Rejected -> return rejectCallback(validation.reason)
        }
        if (!owner.isActive()) return rejectCallback(IoFailure.OWNER_CLOSED)
        val callbackId = "cb-" + ids.incrementAndGet()
        lock.withLock {
            when {
                !accepting -> return rejectCallback(IoFailure.SERVICE_CLOSED)
                owner.revoked || !managed.valid -> return rejectCallback(IoFailure.OWNER_CLOSED)
                owner.callbackSlots >= config.maxCallbacksPerOwner ||
                    callbackSlots >= config.maxCallbacks -> return rejectCallback(IoFailure.QUEUE_FULL)
                owner.reservedBytes + bytes > config.maxReservedBytesPerOwner ||
                    reservedBytes + bytes > config.maxReservedBytes ->
                    return rejectCallback(IoFailure.RESULT_BUDGET_EXCEEDED)
                else -> {
                    reserveCallbackSlotLocked(owner, bytes)
                    enqueueCallbackLocked(
                        owner,
                        CallbackEntry(null, managed, bytes, callbackId) { handler.handle(value) },
                    )
                }
            }
        }
        return CallbackSubmission.Queued(callbackId)
    }

    private fun reject(reason: IoFailure): IoSubmission = lock.withLock {
        rejectedCount++
        IoSubmission.Rejected(reason)
    }

    private fun rejectCallback(reason: IoFailure): CallbackSubmission = lock.withLock {
        rejectedCount++
        CallbackSubmission.Rejected(reason)
    }

    private fun reserveCallbackSlotLocked(owner: OwnerState, bytes: Long) {
        owner.callbackSlots++
        owner.callbacksOutstanding++
        owner.reservedBytes += bytes
        callbackSlots++
        reservedBytes += bytes
    }

    private fun releaseCallbackSlotLocked(owner: OwnerState, bytes: Long) {
        callbackSlots--
        reservedBytes -= bytes
        owner.callbackSlots--
        owner.callbacksOutstanding--
        owner.reservedBytes -= bytes
    }

    private fun enqueueCallbackLocked(owner: OwnerState, entry: CallbackEntry) {
        owner.callbacks.addLast(entry)
        if (callbackOwners.none { it === owner }) callbackOwners.addLast(owner)
    }

    private fun takeCallback(served: MutableMap<OwnerState, Int>): CallbackEntry? = lock.withLock {
        val deferred = mutableListOf<OwnerState>()
        while (callbackOwners.isNotEmpty()) {
            val owner = callbackOwners.removeFirst()
            if ((served[owner] ?: 0) >= config.maxCallbacksPerOwnerPerTurn) {
                if (owner.callbacks.isNotEmpty()) deferred += owner
                continue
            }
            val entry = owner.callbacks.removeFirstOrNull()
            if (entry == null) continue
            served[owner] = (served[owner] ?: 0) + 1
            if (owner.callbacks.isNotEmpty()) callbackOwners.addLast(owner)
            callbackOwners.addAll(deferred)
            return@withLock entry
        }
        callbackOwners.addAll(deferred)
        null
    }

    private fun dispatchCallback(entry: CallbackEntry) {
        val owner = entry.target.owner
        val routable = lock.withLock {
            if (owners[owner.ownerId] !== owner || owner.revoked || !entry.target.valid) {
                false
            } else {
                owner.inFlightCallbacks += entry
                true
            }
        }
        // 若撤约在登记之后发生，revokeLocked 已按一次结算原子地丢弃该条目；
        // 此后的 finishCallback 会因 entry.settled 直接返回，不会二次释放额度。
        if (!routable || !owner.isActive()) {
            finishCallback(entry, TaskDeliveryState.DROPPED)
            return
        }
        try {
            entry.deliver()
            finishCallback(entry, TaskDeliveryState.EXECUTED)
        } catch (error: Throwable) {
            logger.log(Level.WARNING, "IO 回调失败：${entry.label}", error)
            finishCallback(entry, TaskDeliveryState.FAILED)
            if (error is VirtualMachineError || error is ThreadDeath) throw error
        }
    }

    /** 一次性结算：回投槽、字节预算和任务登记都只在这里释放。 */
    private fun finishCallback(entry: CallbackEntry, delivery: TaskDeliveryState) {
        lock.withLock {
            entry.target.owner.inFlightCallbacks.remove(entry)
            finishCallbackLocked(entry, delivery)
        }
    }

    private fun finishCallbackLocked(entry: CallbackEntry, delivery: TaskDeliveryState) {
        if (entry.settled) return
        entry.settled = true
        releaseCallbackSlotLocked(entry.target.owner, entry.bytes)
        entry.task?.let { task ->
            task.delivery = delivery
            task.result = null
            task.owner.tasks.remove(task.id)
        }
        if (delivery == TaskDeliveryState.DROPPED) droppedCallbackCount++
        if (delivery == TaskDeliveryState.FAILED) failedCallbackCount++
        workAvailable.signalAll()
    }

    private fun workerLoop() {
        while (true) {
            val task = takeTask() ?: return
            val result = try {
                val value = task.work.run(task.cancellation)
                when (val validation = IoValue.validate(value, maxBytes = task.options.maxResultBytes)) {
                    is IoValueValidation.Valid -> IoResult.Completed(value)
                    is IoValueValidation.Rejected -> IoResult.Failed(validation.reason, task.id)
                }
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                IoResult.Failed(IoFailure.INTERRUPTED, task.id)
            } catch (error: VirtualMachineError) {
                abortTask(task, error)
                throw error
            } catch (error: ThreadDeath) {
                abortTask(task, error)
                throw error
            } catch (error: Throwable) {
                logger.log(Level.WARNING, "IO 任务失败：${task.label}", error)
                IoResult.Failed(IoFailure.EXECUTION_FAILED, task.id)
            }
            finishTask(task, result)
        }
    }

    private fun takeTask(): ManagedTask? = lock.withLock {
        while (true) {
            if (!accepting && queued == 0) return@withLock null
            while (readyOwners.isNotEmpty()) {
                val owner = readyOwners.removeFirst()
                val task = owner.queue.removeFirstOrNull()
                if (task == null) continue
                owner.queued--
                queued--
                owner.running++
                running++
                task.execution = TaskExecutionState.RUNNING
                if (owner.queue.isNotEmpty()) readyOwners.addLast(owner)
                return@withLock task
            }
            try {
                workAvailable.await(config.idleWaitMillis, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@withLock null
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    /** 致命错误路径：物理槽结算后让 worker 退出，避免额度被永久占用。 */
    private fun abortTask(task: ManagedTask, error: Throwable) {
        lock.withLock {
            task.execution = TaskExecutionState.FINISHED
            running--
            task.owner.running--
            if (task.delivery == TaskDeliveryState.RESERVED) {
                publishTaskLocked(task, IoResult.Failed(IoFailure.INTERNAL, task.id))
            }
            workAvailable.signalAll()
        }
        logger.log(Level.SEVERE, "IO worker 因致命错误终止：${task.label}", error)
    }

    private fun finishTask(task: ManagedTask, result: IoResult) {
        lock.withLock {
            task.execution = TaskExecutionState.FINISHED
            running--
            task.owner.running--
            if (task.delivery == TaskDeliveryState.RESERVED) {
                publishTaskLocked(task, result)
            } else {
                lateCompletionCount++
            }
            workAvailable.signalAll()
        }
    }

    /** 把任务结果登记成一次回投；回投槽与字节预算已在受理时预留。 */
    private fun publishTaskLocked(task: ManagedTask, result: IoResult) {
        if (task.delivery != TaskDeliveryState.RESERVED) return
        val owner = task.owner
        // 租约已撤销或目标失效时直接结算，不留无人认领的回投槽。
        if (owner.revoked || !task.target.valid) {
            releaseCallbackSlotLocked(owner, task.options.maxResultBytes.toLong())
            task.delivery = TaskDeliveryState.DROPPED
            task.result = null
            owner.tasks.remove(task.id)
            droppedCallbackCount++
            workAvailable.signalAll()
            return
        }
        task.result = result
        task.delivery = TaskDeliveryState.READY
        enqueueCallbackLocked(
            owner,
            CallbackEntry(task, task.target, task.options.maxResultBytes.toLong(), task.id) {
                task.deliver(result)
            },
        )
        workAvailable.signalAll()
    }

    private fun requestCancellation(task: ManagedTask): CancellationRequest = lock.withLock {
        when (task.execution) {
            TaskExecutionState.QUEUED -> {
                task.owner.queue.remove(task)
                task.owner.queued--
                queued--
                task.execution = TaskExecutionState.FINISHED
                cancelledCount++
                publishTaskLocked(task, IoResult.CancelledBeforeStart)
                workAvailable.signalAll()
                CancellationRequest.REQUESTED
            }
            TaskExecutionState.RUNNING -> {
                task.cancellation.requested = true
                CancellationRequest.REQUESTED
            }
            TaskExecutionState.FINISHED -> CancellationRequest.ALREADY_TERMINAL
        }
    }

    /** 推进已超时任务；每个任务只会在这里产生一次终态。 */
    private fun publishExpiredLocked() {
        val now = clock()
        owners.values.toList().forEach { owner ->
            owner.tasks.values.toList().forEach { task ->
                if (task.delivery != TaskDeliveryState.RESERVED) return@forEach
                if (now - task.acceptedNanos < task.timeoutNanos) return@forEach
                when (task.execution) {
                    TaskExecutionState.QUEUED -> {
                        owner.queue.remove(task)
                        owner.queued--
                        queued--
                        task.execution = TaskExecutionState.FINISHED
                        timedOutQueuedCount++
                        publishTaskLocked(task, IoResult.CancelledBeforeStart)
                    }
                    TaskExecutionState.RUNNING -> {
                        timedOutRunningCount++
                        publishTaskLocked(task, IoResult.OutcomeUnknown(task.id))
                    }
                    TaskExecutionState.FINISHED -> Unit
                }
            }
        }
    }

    private fun revokeLocked(owner: OwnerState) {
        owner.revoked = true
        owner.targets.values.forEach { it.valid = false }
        owner.targets.clear()
        owner.inFlightCallbacks.toList().forEach { entry ->
            finishCallbackLocked(entry, TaskDeliveryState.DROPPED)
        }
        owner.inFlightCallbacks.clear()
        readyOwners.remove(owner)
        owner.tasks.values.forEach { task -> task.cancellation.requested = true }
        while (owner.queue.isNotEmpty()) {
            val task = owner.queue.removeFirst()
            owner.queued--
            queued--
            task.execution = TaskExecutionState.FINISHED
            cancelledCount++
            publishTaskLocked(task, IoResult.CancelledBeforeStart)
        }
        // 已就绪但还没执行的回投不再调用插件 handler，直接结算，避免关闭期限被回投槽拖住。
        while (owner.callbacks.isNotEmpty()) {
            val entry = owner.callbacks.removeFirst()
            releaseCallbackSlotLocked(owner, entry.bytes)
            entry.task?.let { task ->
                task.delivery = TaskDeliveryState.DROPPED
                task.result = null
                owner.tasks.remove(task.id)
            }
            droppedCallbackCount++
        }
        callbackOwners.remove(owner)
    }

    private fun closeStateLocked(): IoRuntimeState {
        if (running == 0 && callbackSlots == 0 && queued == 0) return IoRuntimeState.CLOSED
        val deadline = closeDeadline ?: return IoRuntimeState.DRAINING
        return if (clock() - deadline >= 0) IoRuntimeState.CLEANUP_FAILED else IoRuntimeState.DRAINING
    }

    private fun checkOrchestrationThread(action: String) {
        check(Thread.currentThread() === ownerThread) { "$action 只能在创建 IO 运行时的编排线程执行" }
    }

    internal class CancellationSignalImpl : CancellationSignal {
        @Volatile override var requested: Boolean = false
    }

    internal class CallbackEntry(
        val task: ManagedTask?,
        val target: ManagedTarget,
        val bytes: Long,
        val label: String,
        val deliver: () -> Unit,
    ) {
        var settled = false
    }

    internal class ManagedTask(
        override val id: String,
        val label: String,
        val owner: OwnerState,
        val target: ManagedTarget,
        val options: IoOptions,
        val work: IoWork,
        val acceptedNanos: Long,
        val timeoutNanos: Long,
        val deliver: (IoResult) -> Unit,
        private val cancelAction: (ManagedTask) -> CancellationRequest,
    ) : TaskTicket {
        @Volatile var execution: TaskExecutionState = TaskExecutionState.QUEUED
        @Volatile var delivery: TaskDeliveryState = TaskDeliveryState.RESERVED
        @Volatile var result: IoResult? = null
        val cancellation: CancellationSignalImpl = CancellationSignalImpl()

        override fun snapshot(): TaskSnapshot = TaskSnapshot(id, label, execution, delivery)

        override fun requestCancellation(): CancellationRequest = cancelAction(this)
    }

    /**
     * 单次插件启用租约的可变状态。除额度计数外，还保存该租约签发的目标表；
     * 撤销租约时目标立即失效，之后到达的回投一律丢弃。
     */
    internal class OwnerState(
        val ownerId: String,
        val ownerThread: Thread,
        private val activeCheck: () -> Boolean,
        private val captureAction: (OwnerState, TargetKind) -> CallbackTargetResult,
    ) : CallbackTargets {
        val tasks = LinkedHashMap<String, ManagedTask>()
        val targets = LinkedHashMap<String, ManagedTarget>()
        val queue = ArrayDeque<ManagedTask>()
        val callbacks = ArrayDeque<CallbackEntry>()
        val inFlightCallbacks = mutableSetOf<CallbackEntry>()
        @Volatile var revoked = false
        var queued = 0
        var running = 0
        var callbackSlots = 0
        var callbacksOutstanding = 0
        var reservedBytes = 0L

        /** 宿主回调，锁外调用；抛异常视为租约失效。 */
        fun isActive(): Boolean = try { activeCheck() } catch (_: Exception) { false }

        override fun application(): CallbackTargetResult = capture(TargetKind.APPLICATION)

        override fun currentRoom(): CallbackTargetResult = capture(TargetKind.ROOM)

        override fun currentMatch(): CallbackTargetResult = capture(TargetKind.MATCH)

        private fun capture(kind: TargetKind): CallbackTargetResult {
            if (Thread.currentThread() !== ownerThread) {
                return CallbackTargetResult.Rejected(CallbackTargetFailure.WRONG_THREAD)
            }
            if (!isActive()) return CallbackTargetResult.Rejected(CallbackTargetFailure.OWNER_CLOSED)
            return captureAction(this, kind)
        }
    }

    internal enum class TargetKind { APPLICATION, ROOM, MATCH }

    internal class ManagedTarget(
        val owner: OwnerState,
        val kind: TargetKind,
        val token: String,
    ) : CallbackTarget {
        @Volatile var valid: Boolean = true
    }

    private fun runtimeCapture(owner: OwnerState, kind: TargetKind): CallbackTargetResult = lock.withLock {
        if (owners[owner.ownerId] !== owner || owner.revoked) {
            return@withLock CallbackTargetResult.Rejected(CallbackTargetFailure.OWNER_CLOSED)
        }
        val target = ManagedTarget(owner, kind, owner.ownerId + "-" + tokenIds.incrementAndGet())
        owner.targets[target.token] = target
        CallbackTargetResult.Captured(target)
    }

    internal fun beginOwnerClose(owner: OwnerState): IoOwnerState = lock.withLock {
        checkOrchestrationThread("撤销 IO 租约")
        if (!owner.revoked) revokeLocked(owner)
        workAvailable.signalAll()
        ownerStateLocked(owner)
    }

    internal fun pollOwnerClose(owner: OwnerState): IoOwnerState = lock.withLock {
        checkOrchestrationThread("推进 IO 租约关闭")
        ownerStateLocked(owner)
    }

    private fun ownerStateLocked(owner: OwnerState): IoOwnerState {
        if (owner.running == 0 && owner.callbackSlots == 0) {
            if (owners[owner.ownerId] === owner) owners.remove(owner.ownerId)
            callbackOwners.remove(owner)
            readyOwners.remove(owner)
            return IoOwnerState.CLOSED
        }
        return IoOwnerState.DRAINING
    }
}

/** 一次插件启用租约的 PluginIo 视图；租约撤销后所有入口返回明确失败。 */
class ManagedIoOwner internal constructor(
    private val runtime: ManagedIoRuntime,
    internal val state: ManagedIoRuntime.OwnerState,
) : PluginIo {
    override val callbacks: CallbackTargets = state

    val ownerId: String get() = state.ownerId

    override fun submit(
        options: IoOptions,
        completion: CompletionSink<IoResult>,
        work: IoWork,
    ): IoSubmission = runtime.submit(state, options, completion, work)

    override fun post(
        target: CallbackTarget,
        value: IoValue,
        handler: HostCallback<IoValue>,
    ): CallbackSubmission = runtime.post(state, target, value, handler)

    /** 撤销本租约：后续 submit/post 与旧目标全部失效，在途任务由回投阶段丢弃。 */
    fun beginClose(): IoOwnerState = runtime.beginOwnerClose(state)

    fun pollClose(): IoOwnerState = runtime.pollOwnerClose(state)
}
