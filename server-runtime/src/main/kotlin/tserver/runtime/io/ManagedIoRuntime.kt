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
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.concurrent.withLock

/**
 * I1 有界后台 IO 运行时：额度、任务账本与回投邮箱共用一个锁和一份状态，
 * 所以合成一个类而不是拆成互相加锁的多个对象；额度计算单独交给 [IoQuota]，
 * 而任务与回投的原子竞争必须留在同一临界区内。
 *
 * 线程模型：
 * - [owner]、[drainCallbacks]、[pollLifecycle] 只能在创建运行时的编排线程调用；
 * - 任务闭包只在固定 worker 池执行，不使用 caller-runs；
 * - 插件 handler 只在 [drainCallbacks] 内、编排线程上执行，执行时已释放内部锁；
 * - 宿主传入的活性探测（`active`）也只在锁外调用，锁内只读运行时自己的标志位；
 * - 超时只发布一次终态，物理任务继续占用执行预算直到自己结束。
 *
 * 每次受理任务的预留（任务槽、回投槽、结果字节）只有三种归宿：
 * 任务自身持有 → 回投条目持有 → 已结算。任何路径都不允许结算两次。
 */
class ManagedIoRuntime(
    private val config: IoRuntimeConfig = IoRuntimeConfig(),
    private val clock: () -> Long = System::nanoTime,
    private val logger: Logger = Logger.getLogger(ManagedIoRuntime::class.java.name),
) : AutoCloseable {
    private val lock = ReentrantLock()
    private val workAvailable = lock.newCondition()
    private val coordinatorThread: Thread = Thread.currentThread()
    private val quota = IoQuota(config)
    private val owners = LinkedHashMap<String, OwnerState>()

    /** 任务与回投各自按租约轮转，避免一个租约占满整轮。 */
    private val taskOwners = ArrayDeque<OwnerState>()
    private val callbackOwners = ArrayDeque<OwnerState>()
    private val taskIds = AtomicLong()
    private val callbackIds = AtomicLong()
    private val executor: ExecutorService

    /** 只读预检用 volatile：关服后的拒绝不必先抢锁，锁内仍会再核一次。 */
    @Volatile
    private var accepting = true
    private var shutdownDeadlineNanos: Long? = null
    private var draining = false
    private var acceptedTasks = 0L
    private var rejectedSubmissions = 0L
    private var completedTasks = 0L
    private var timedOutRunningTasks = 0L
    private var cancelledBeforeStartTasks = 0L
    private var droppedDeliveries = 0L
    private var failedCallbacks = 0L
    private var longestQueueWaitNanos = 0L
    private var longestExecutionNanos = 0L

    init {
        executor = Executors.newFixedThreadPool(config.workerCount) { runnable ->
            Thread(runnable, "tserver-io-worker").apply { isDaemon = true }
        }
        repeat(config.workerCount) { executor.execute { workerLoop() } }
    }

    /**
     * 注册一个插件启用租约。`active` 由宿主提供，撤销后不再接受任务、
     * 不再投递回调；它只做本地状态判断，不允许在这里调用插件代码。
     */
    fun owner(ownerId: String, active: () -> Boolean = { true }): ManagedIoOwner = lock.withLock {
        check(Thread.currentThread() === coordinatorThread) { "IO owner 必须在编排线程创建" }
        check(accepting) { "IO 运行时已停止接收" }
        require(ownerId.isNotBlank() && ownerId.length <= MAX_OWNER_ID_LENGTH) { "IO owner ID 无效" }
        require(owners[ownerId] == null) { "IO owner 重复：$ownerId" }
        quota.tryAddOwner()?.let { failure -> error("IO owner 额度已满：$failure") }
        val state = OwnerState(ownerId, coordinatorThread, active)
        owners[ownerId] = state
        ManagedIoOwner(this, state)
    }

    /**
     * 编排线程推进一次：结算到期任务，然后按固定批量与时限执行已到达的回投。
     * 每轮最多 `maxCallbacks` 个或 `maxCallbackTurnNanos`，并按租约轮转。
     */
    fun drainCallbacks(
        maxCallbacks: Int = config.maxCallbacksPerTurn,
        maxNanos: Long = config.maxCallbackTurnNanos,
    ): Int {
        check(Thread.currentThread() === coordinatorThread) { "IO 回调只能在编排线程执行" }
        check(!draining) { "IO 回调不允许重入" }
        if (maxCallbacks <= 0 || maxNanos <= 0) return 0
        draining = true
        try {
            pollLifecycle()
            lock.withLock { owners.values.forEach { it.servedThisTurn = 0 } }
            val started = clock()
            var executed = 0
            while (executed < maxCallbacks && clock() - started < maxNanos) {
                val entry = lock.withLock { takeCallbackLocked() } ?: break
                executeCallback(entry)
                executed++
            }
            return executed
        } finally {
            draining = false
        }
    }

    /** 只结算超时，不执行回调；用于没有回投额度可用的轮次。 */
    fun pollLifecycle() {
        check(Thread.currentThread() === coordinatorThread) { "IO 生命周期只能在编排线程推进" }
        lock.withLock { publishExpiredLocked(clock()) }
    }

    /**
     * 停止接收新任务并撤销全部租约。不阻塞、不等待运行中的闭包，
     * 由 [pollClose] 在后续轮次继续确认；不得在应用锁内调用 [close]。
     */
    fun beginClose(deadlineMillis: Long = config.closeWaitMillis): IoCloseState = lock.withLock {
        accepting = false
        if (shutdownDeadlineNanos == null) {
            shutdownDeadlineNanos = saturatedAdd(clock(), TimeUnit.MILLISECONDS.toNanos(deadlineMillis))
        }
        owners.values.toList().forEach { closeOwnerLocked(it) }
        workAvailable.signalAll()
        closeStateLocked()
    }

    fun pollClose(): IoCloseState = lock.withLock {
        publishExpiredLocked(clock())
        closeStateLocked()
    }

    /**
     * 关闭捷径：先撤销入口，再中断 worker 并等待固定期限。
     * 调用方必须保证不在应用锁内、不在编排线程的回调内调用。
     */
    override fun close() {
        val state = beginClose()
        if (state == IoCloseState.CLOSED) {
            executor.shutdown()
        } else {
            executor.shutdownNow()
        }
        if (!executor.awaitTermination(config.closeWaitMillis, TimeUnit.MILLISECONDS)) {
            logger.warning("IO worker 未在期限内终止，保留 CLEANUP_FAILED 诊断")
        }
    }

    /** 测试与关服协调器使用：确认线程池已终止。 */
    internal fun awaitTermination(millis: Long): Boolean =
        executor.awaitTermination(millis, TimeUnit.MILLISECONDS)

    fun snapshot(): IoRuntimeSnapshot = lock.withLock {
        val now = clock()
        var oldest = 0L
        owners.values.forEach { owner ->
            owner.tasks.values.forEach { task ->
                if (task.execution == TaskExecutionState.QUEUED) {
                    val age = now - task.acceptedNanos
                    if (age > oldest) oldest = age
                }
            }
        }
        IoRuntimeSnapshot(
            accepting = accepting,
            ownerCount = quota.ownerCount,
            queuedTasks = quota.queuedTasks,
            runningTasks = quota.runningTasks,
            reservedCallbacks = quota.reservedCallbacks,
            reservedBytes = quota.reservedBytes,
            acceptedTasks = acceptedTasks,
            rejectedSubmissions = rejectedSubmissions,
            completedTasks = completedTasks,
            timedOutRunningTasks = timedOutRunningTasks,
            cancelledBeforeStartTasks = cancelledBeforeStartTasks,
            droppedDeliveries = droppedDeliveries,
            failedCallbacks = failedCallbacks,
            oldestQueuedNanos = oldest,
            longestQueueWaitNanos = longestQueueWaitNanos,
            longestExecutionNanos = longestExecutionNanos,
        )
    }

    // ---------------------------------------------------------------- 提交

    internal fun submit(
        state: OwnerState,
        options: IoOptions,
        completion: CompletionSink<IoResult>,
        work: IoWork,
    ): IoSubmission {
        val target = completion.target as? ManagedTarget ?: return reject(IoFailure.STALE_TARGET)
        if (target.owner !== state) return reject(IoFailure.STALE_TARGET)
        // 关服优先于租约状态；活性探测在锁外执行，锁内只复核运行时自己的标志。
        if (!accepting) return reject(IoFailure.SERVICE_CLOSED)
        if (!state.activeSafely() || !target.isCurrent()) return reject(IoFailure.OWNER_CLOSED)
        lock.withLock {
            if (!accepting) return rejectLocked(IoFailure.SERVICE_CLOSED)
            if (state.closed || !target.isCurrent()) return rejectLocked(IoFailure.OWNER_CLOSED)
            quota.tryReserveTask(state.usage, options.maxResultBytes)?.let { return rejectLocked(it) }
            val task = ManagedTask(
                id = "io-" + taskIds.incrementAndGet(),
                label = options.label,
                owner = state,
                target = target,
                options = options,
                work = work,
                handler = completion.handler,
                acceptedNanos = clock(),
                timeoutNanos = TimeUnit.MILLISECONDS.toNanos(options.responseTimeoutMillis),
            )
            task.cancelAction = { cancelled -> cancelTask(cancelled) }
            state.tasks[task.id] = task
            state.queue.addLast(task)
            quota.enqueueTask(state.usage)
            acceptedTasks++
            if (taskOwners.none { it === state }) taskOwners.addLast(state)
            workAvailable.signal()
            return IoSubmission.Accepted(task)
        }
    }

    internal fun post(
        state: OwnerState,
        target: CallbackTarget,
        value: IoValue,
        handler: HostCallback<IoValue>,
    ): CallbackSubmission {
        val managed = target as? ManagedTarget ?: return rejectCallback(IoFailure.STALE_TARGET)
        if (managed.owner !== state) return rejectCallback(IoFailure.STALE_TARGET)
        val bytes = when (val validation = IoValue.validate(value)) {
            is IoValueValidation.Valid -> validation.encodedBytes.toLong()
            is IoValueValidation.Rejected -> return rejectCallback(validation.reason)
        }
        if (!accepting) return rejectCallback(IoFailure.SERVICE_CLOSED)
        if (!state.activeSafely() || !managed.isCurrent()) return rejectCallback(IoFailure.OWNER_CLOSED)
        lock.withLock {
            if (!accepting) return rejectCallbackLocked(IoFailure.SERVICE_CLOSED)
            if (state.closed || !managed.isCurrent()) return rejectCallbackLocked(IoFailure.OWNER_CLOSED)
            quota.tryReserveCallback(state.usage, bytes)?.let { return rejectCallbackLocked(it) }
            enqueueCallbackLocked(
                state,
                CallbackEntry(
                    task = null,
                    owner = state,
                    target = managed,
                    bytes = bytes,
                    label = "post",
                    deliver = { handler.handle(value) },
                ),
            )
        }
        return CallbackSubmission.Queued("cb-" + callbackIds.incrementAndGet())
    }

    // ------------------------------------------------------------ 租约关闭

    /** 撤销租约：停止投递、作废目标、取消排队任务；运行中的闭包保留到自然结束。 */
    internal fun closeOwner(state: OwnerState) {
        lock.withLock {
            if (owners[state.ownerId] === state) owners.remove(state.ownerId)
            closeOwnerLocked(state)
            workAvailable.signalAll()
        }
    }

    private fun closeOwnerLocked(state: OwnerState) {
        if (state.closed) return
        state.closed = true
        quota.removeOwner()
        taskOwners.remove(state)
        callbackOwners.remove(state)
        while (true) {
            val task = state.queue.pollFirst() ?: break
            quota.taskLeftQueue(state.usage)
            task.execution = TaskExecutionState.FINISHED
            task.delivery = TaskDeliveryState.DROPPED
            state.tasks.remove(task.id)
            quota.releaseReservation(state.usage, task.reservationBytes)
            droppedDeliveries++
        }
        while (true) {
            val entry = state.callbacks.pollFirst() ?: break
            settleEntryLocked(entry, TaskDeliveryState.DROPPED)
        }
    }

    // ---------------------------------------------------------------- 任务

    private fun workerLoop() {
        while (true) {
            val task = takeTask() ?: break
            val signal = CancellationSignalImpl()
            task.signal = signal
            val started = clock()
            val result = try {
                val value = task.work.run(signal)
                when (val validation = IoValue.validate(value, maxBytes = task.options.maxResultBytes)) {
                    is IoValueValidation.Valid -> IoResult.Completed(value)
                    is IoValueValidation.Rejected -> IoResult.Failed(validation.reason, task.id)
                }
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                IoResult.Failed(IoFailure.INTERRUPTED, task.id)
            } catch (error: Throwable) {
                if (isFatal(error)) {
                    finishTask(task, IoResult.Failed(IoFailure.EXECUTION_FAILED, task.id), started)
                    throw error
                }
                logger.log(Level.WARNING, "IO 任务失败：${task.label}", error)
                IoResult.Failed(IoFailure.EXECUTION_FAILED, task.id)
            }
            finishTask(task, result, started)
        }
    }

    private fun takeTask(): ManagedTask? = lock.withLock {
        while (true) {
            if (!accepting) return null
            while (taskOwners.isNotEmpty()) {
                val owner = taskOwners.removeFirst()
                val task = owner.queue.pollFirst()
                if (task != null) {
                    quota.taskStarted(owner.usage)
                    task.execution = TaskExecutionState.RUNNING
                    task.startedNanos = clock()
                    val wait = task.startedNanos - task.acceptedNanos
                    if (wait > longestQueueWaitNanos) longestQueueWaitNanos = wait
                    if (owner.queue.isNotEmpty()) taskOwners.addLast(owner)
                    return task
                }
            }
            try {
                workAvailable.await(50, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun finishTask(task: ManagedTask, result: IoResult, started: Long) {
        lock.withLock {
            val elapsed = clock() - started
            if (elapsed > longestExecutionNanos) longestExecutionNanos = elapsed
            quota.taskFinished(task.owner.usage)
            task.execution = TaskExecutionState.FINISHED
            if (task.delivery == TaskDeliveryState.RESERVED) {
                publishOrDropLocked(task, result)
            }
            workAvailable.signalAll()
        }
    }

    /**
     * 取消竞争的全部出口。排队中取消发布 [IoResult.CancelledBeforeStart]；
     * 运行中只置协作信号，物理任务继续占用任务槽直到自己结束。
     */
    private fun cancelTask(task: ManagedTask): CancellationRequest = lock.withLock {
        when (task.execution) {
            TaskExecutionState.QUEUED -> {
                if (task.delivery != TaskDeliveryState.RESERVED) {
                    return@withLock CancellationRequest.ALREADY_TERMINAL
                }
                task.owner.queue.remove(task)
                quota.taskLeftQueue(task.owner.usage)
                task.execution = TaskExecutionState.FINISHED
                cancelledBeforeStartTasks++
                publishOrDropLocked(task, IoResult.CancelledBeforeStart)
                workAvailable.signalAll()
                CancellationRequest.REQUESTED
            }
            TaskExecutionState.RUNNING -> {
                task.signal?.requested = true
                CancellationRequest.REQUESTED
            }
            TaskExecutionState.FINISHED -> CancellationRequest.ALREADY_TERMINAL
        }
    }

    // ---------------------------------------------------------------- 超时

    private fun publishExpiredLocked(now: Long) {
        owners.values.toList().forEach { owner ->
            owner.tasks.values.toList().forEach { task ->
                if (task.delivery != TaskDeliveryState.RESERVED) return@forEach
                if (now - task.acceptedNanos < task.timeoutNanos) return@forEach
                when (task.execution) {
                    TaskExecutionState.QUEUED -> {
                        owner.queue.remove(task)
                        quota.taskLeftQueue(owner.usage)
                        task.execution = TaskExecutionState.FINISHED
                        cancelledBeforeStartTasks++
                        publishOrDropLocked(task, IoResult.CancelledBeforeStart)
                    }
                    TaskExecutionState.RUNNING -> {
                        // 物理任务仍在运行并继续占用任务槽；这里只发布一次终态。
                        timedOutRunningTasks++
                        publishOrDropLocked(task, IoResult.OutcomeUnknown(task.id))
                    }
                    TaskExecutionState.FINISHED -> Unit
                }
            }
        }
    }

    /** 终态发布：目标仍有效就进回投邮箱，否则立即结算并按丢弃计数。 */
    private fun publishOrDropLocked(task: ManagedTask, result: IoResult) {
        if (task.delivery != TaskDeliveryState.RESERVED) return
        val owner = task.owner
        if (!accepting || owner.closed || !task.target.isCurrent()) {
            task.delivery = TaskDeliveryState.DROPPED
            task.result = null
            owner.tasks.remove(task.id)
            quota.releaseReservation(owner.usage, task.reservationBytes)
            completedTasks++
            droppedDeliveries++
            return
        }
        task.delivery = TaskDeliveryState.READY
        task.result = result
        enqueueCallbackLocked(
            owner,
            CallbackEntry(
                task = task,
                owner = owner,
                target = task.target,
                bytes = task.reservationBytes,
                label = task.label,
                deliver = { task.handler.handle(result) },
            ),
        )
    }

    // ---------------------------------------------------------------- 邮箱

    private fun enqueueCallbackLocked(owner: OwnerState, entry: CallbackEntry) {
        owner.callbacks.addLast(entry)
        if (callbackOwners.none { it === owner }) callbackOwners.addLast(owner)
    }

    /**
     * 取一项待执行回投：租约轮转 + 每租约每轮上限。
     * 达到上限的租约留在队列尾部，下一轮重新计数，不会丢件。
     */
    private fun takeCallbackLocked(): CallbackEntry? {
        var scanned = callbackOwners.size
        while (scanned-- > 0) {
            val owner = callbackOwners.pollFirst() ?: return null
            if (owner.callbacks.isEmpty()) {
                owner.servedThisTurn = 0
                continue
            }
            if (owner.servedThisTurn >= config.maxCallbacksPerOwnerPerTurn) {
                callbackOwners.addLast(owner)
                continue
            }
            val entry = owner.callbacks.pollFirst() ?: continue
            owner.servedThisTurn++
            if (owner.callbacks.isNotEmpty()) callbackOwners.addLast(owner)
            return entry
        }
        return null
    }

    /**
     * 执行前再核一次目标与租约：capture、入队、执行三处都可能失效。
     * handler 在锁外执行，异常只记录并结算，不中断整轮。
     */
    private fun executeCallback(entry: CallbackEntry) {
        val runtimeAllows = lock.withLock {
            owners[entry.owner.ownerId] === entry.owner && accepting && !entry.owner.closed && entry.target.isCurrent()
        }
        val valid = runtimeAllows && entry.owner.activeSafely()
        if (!valid) {
            settleEntry(entry, TaskDeliveryState.DROPPED)
            return
        }
        var fatal: Throwable? = null
        try {
            entry.deliver()
            settleEntry(entry, TaskDeliveryState.EXECUTED)
        } catch (error: Throwable) {
            if (isFatal(error)) fatal = error
            logger.log(Level.WARNING, "IO 回调失败：${entry.label}", error)
            settleEntry(entry, TaskDeliveryState.FAILED)
        } finally {
            fatal?.let { throw it }
        }
    }

    private fun settleEntry(entry: CallbackEntry, delivery: TaskDeliveryState) {
        lock.withLock { settleEntryLocked(entry, delivery) }
    }

    /** 幂等结算：执行、失败、丢弃或关闭清队，每个条目只走到这里一次。 */
    private fun settleEntryLocked(entry: CallbackEntry, delivery: TaskDeliveryState) {
        if (entry.settled) return
        entry.settled = true
        quota.releaseReservation(entry.owner.usage, entry.bytes)
        when (delivery) {
            TaskDeliveryState.EXECUTED -> Unit
            TaskDeliveryState.FAILED -> failedCallbacks++
            TaskDeliveryState.DROPPED -> droppedDeliveries++
            else -> error("IO 回投结算状态无效：$delivery")
        }
        entry.task?.let { task ->
            task.delivery = delivery
            task.result = null
            task.owner.tasks.remove(task.id)
            completedTasks++
        }
    }

    // -------------------------------------------------------------- 收尾状态

    private fun closeStateLocked(): IoCloseState {
        if (accepting) return IoCloseState.OPEN
        if (quota.taskSlots == 0 && quota.reservedCallbacks == 0) return IoCloseState.CLOSED
        val deadline = shutdownDeadlineNanos ?: return IoCloseState.DRAINING
        return if (clock() - deadline >= 0) IoCloseState.CLEANUP_FAILED else IoCloseState.DRAINING
    }

    private fun reject(reason: IoFailure): IoSubmission {
        lock.withLock { rejectedSubmissions++ }
        return IoSubmission.Rejected(reason)
    }

    private fun rejectLocked(reason: IoFailure): IoSubmission {
        rejectedSubmissions++
        return IoSubmission.Rejected(reason)
    }

    private fun rejectCallback(reason: IoFailure): CallbackSubmission {
        lock.withLock { rejectedSubmissions++ }
        return CallbackSubmission.Rejected(reason)
    }

    private fun rejectCallbackLocked(reason: IoFailure): CallbackSubmission {
        rejectedSubmissions++
        return CallbackSubmission.Rejected(reason)
    }

    private fun saturatedAdd(left: Long, right: Long): Long {
        val sum = left + right
        return if (right > 0 && sum < left) Long.MAX_VALUE else sum
    }

    /** 虚拟机级错误必须继续上抛，不能被当成普通插件异常吞掉。 */
    private fun isFatal(error: Throwable): Boolean = error is VirtualMachineError || error is LinkageError

    // ------------------------------------------------------------ 状态对象

    internal class CancellationSignalImpl : CancellationSignal {
        @Volatile
        override var requested: Boolean = false
    }

    internal enum class TargetKind { APPLICATION, ROOM, MATCH }

    /** 宿主签发的不透明回投目标；插件无法构造，也无法伪造其他租约的目标。 */
    internal class ManagedTarget(
        val owner: OwnerState,
        val kind: TargetKind,
        private val generation: Long,
        val token: Long,
    ) : CallbackTarget {
        /** 只读运行时标志与作用域代次；不触发宿主活性回调。 */
        fun isCurrent(): Boolean = !owner.closed && owner.generation(kind) == generation
    }

    internal class CallbackEntry(
        val task: ManagedTask?,
        val owner: OwnerState,
        val target: ManagedTarget,
        val bytes: Long,
        val label: String,
        val deliver: () -> Unit,
    ) {
        var settled: Boolean = false
    }

    internal class ManagedTask(
        override val id: String,
        val label: String,
        val owner: OwnerState,
        val target: ManagedTarget,
        val options: IoOptions,
        val work: IoWork,
        val handler: HostCallback<IoResult>,
        val acceptedNanos: Long,
        val timeoutNanos: Long,
    ) : TaskTicket {
        @Volatile
        var execution: TaskExecutionState = TaskExecutionState.QUEUED

        @Volatile
        var delivery: TaskDeliveryState = TaskDeliveryState.RESERVED

        @Volatile
        var result: IoResult? = null

        @Volatile
        var startedNanos: Long = 0

        @Volatile
        var signal: CancellationSignalImpl? = null

        /** 由运行时在受理时绑定，避免 ticket 直接持有运行时。 */
        @Volatile
        var cancelAction: ((ManagedTask) -> CancellationRequest)? = null

        val reservationBytes: Long get() = options.maxResultBytes.toLong()

        override fun snapshot(): TaskSnapshot = TaskSnapshot(id, label, execution, delivery)

        override fun requestCancellation(): CancellationRequest =
            cancelAction?.invoke(this) ?: CancellationRequest.UNKNOWN_TICKET
    }

    /** 租约状态：额度、任务账本、回投队列与目标代次。 */
    internal class OwnerState(
        val ownerId: String,
        private val coordinatorThread: Thread,
        private val activeCheck: () -> Boolean,
    ) : CallbackTargets {
        val usage = LeaseUsage()
        val tasks = LinkedHashMap<String, ManagedTask>()
        val queue = ArrayDeque<ManagedTask>()
        val callbacks = ArrayDeque<CallbackEntry>()
        var servedThisTurn: Int = 0

        @Volatile
        var closed: Boolean = false

        private var applicationGeneration: Long = 0
        private var roomGeneration: Long = 0
        private var matchGeneration: Long = 0
        private var targetSequence: Long = 0

        fun isOpen(): Boolean = !closed && activeSafely()

        fun activeSafely(): Boolean = try {
            activeCheck()
        } catch (_: Exception) {
            false
        }

        fun generation(kind: TargetKind): Long = when (kind) {
            TargetKind.APPLICATION -> applicationGeneration
            TargetKind.ROOM -> roomGeneration
            TargetKind.MATCH -> matchGeneration
        }

        /** 房间或对局结束时整体作废旧目标，不需要逐个登记。 */
        fun advanceGeneration(kind: TargetKind) {
            when (kind) {
                TargetKind.APPLICATION -> applicationGeneration++
                TargetKind.ROOM -> roomGeneration++
                TargetKind.MATCH -> matchGeneration++
            }
        }

        fun capture(kind: TargetKind): CallbackTargetResult {
            if (Thread.currentThread() !== coordinatorThread) {
                return CallbackTargetResult.Rejected(CallbackTargetFailure.WRONG_THREAD)
            }
            if (!isOpen()) return CallbackTargetResult.Rejected(CallbackTargetFailure.OWNER_CLOSED)
            return CallbackTargetResult.Captured(
                ManagedTarget(this, kind, generation(kind), ++targetSequence),
            )
        }

        override fun application(): CallbackTargetResult = capture(TargetKind.APPLICATION)

        override fun currentRoom(): CallbackTargetResult = capture(TargetKind.ROOM)

        override fun currentMatch(): CallbackTargetResult = capture(TargetKind.MATCH)
    }

    private companion object {
        const val MAX_OWNER_ID_LENGTH = 128
    }
}

/** 单个插件启用租约的 [PluginIo] 视图；租约关闭后所有提交都被拒绝。 */
class ManagedIoOwner internal constructor(
    private val runtime: ManagedIoRuntime,
    internal val state: ManagedIoRuntime.OwnerState,
) : PluginIo, AutoCloseable {
    override val callbacks: CallbackTargets = state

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

    override fun close() = runtime.closeOwner(state)
}
