package tserver.runtime.io

import tserver.api.io.*
import tserver.api.schedule.*
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

data class IoScope(val room: String? = null, val generation: Long? = null, val epoch: Long? = null)
data class IoRuntimeStats(val outstanding: Int, val running: Int, val reservedBytes: Long, val owners: Int)
class PluginWorkDrainingException : IllegalStateException("插件后台任务仍在清理；类加载器保持有效")
internal enum class ServiceSinkKind { APPLICATION, ROOM, MATCH }
internal data class ServiceSinkInfo(val kind: ServiceSinkKind, val valid: Boolean)

/** 全应用一份有界执行器；worker 不调用游戏对象，回投只由编排线程 drain。 */
class PluginIoRuntime(
    private val workers: Int = 4,
    private val maxTasks: Int = 256,
    private val perOwner: Int = 32,
    private val maxBytes: Long = 32L * 1024 * 1024,
    private val nanoTime: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val hostThread = Thread.currentThread()
    private val lock = Object()
    private val logger = Logger.getLogger(javaClass.name)
    private val owners = linkedSetOf<Owner>()
    // lock 内受理时的插入顺序也是同一 DB lane 的执行顺序。
    private val tasks = linkedMapOf<Long, Task>()
    private val history = linkedMapOf<Long, TaskSnapshot>()
    private val scheduled = linkedMapOf<Long, ScheduledTask>()
    private val scheduleHistory = linkedMapOf<Long, ScheduledTaskSnapshot>()
    // 只在 worker 物理结束后释放；超时、撤销或丢弃回调都不能释放 RUNNING lane。
    private val busyLanes = hashSetOf<String>()
    private var nextId = 0L
    private var nextScheduleId = 0L
    private var preferScheduled = false
    private var reservedBytes = 0L
    private var submissionsPaused = false
    @Volatile private var closed = false
    @Volatile private var fatalFailure: Throwable? = null
    private var draining = false
    private var taskBoundarySerial = 0L
    private var taskDeliveryBoundary = 0L
    private var lastCallbackOwner = 0L
    private var lastOwner = 0L
    private var nextOwner = 0L
    private val threads: List<Thread>
    init {
        require(workers in 1..32 && maxTasks > 0 && perOwner > 0 && maxBytes > 0)
        threads = listOf(false, true).flatMap { database ->
            (1..if (database) 3 else workers).map { index ->
                Thread({ worker(database) }, "tserver-${if (database) "db" else "io"}-$index")
                    .apply { isDaemon = true; start() }
            }
        }
    }

    fun owner(application: Boolean, active: () -> Boolean, scope: () -> IoScope = { IoScope() }): Owner {
        check(Thread.currentThread() === hostThread)
        val id = synchronized(lock) {
            check(!closed)
            ++nextOwner
        }
        val owner = Owner(id, application, active, scope)
        val registered = synchronized(lock) {
            if (!closed) owners += owner
            !closed
        }
        if (!registered) {
            owner.close()
            check(false) { "Plugin IO runtime is closed" }
        }
        return owner
    }

    inner class Owner internal constructor(
        internal val id: Long,
        private val application: Boolean,
        private val active: () -> Boolean,
        private var scopeSource: (() -> IoScope)?,
    ) : PluginIo, AutoCloseable {
        @Volatile internal var revoked = false
        // lock 内维护；从选中 timer 到 deliverScheduled 的 finally 完全退出，取消也不能提前释放。
        internal var scheduledCallbacksInFlight = 0
        @Volatile private var current = IoScope()
        private val targetsByIdentity = IdentityHashMap<CallbackTarget, Target>()
        private val closeListeners = mutableListOf<() -> Unit>()
        internal val taskService = tserver.runtime.task.PluginTaskRuntime(this, nanoTime)

        internal fun taskPumpIntervalMillis(): Long = MIN_INTERVAL_MILLIS
        internal fun nextTaskBoundary(): Long = taskBoundarySerial + 1
        internal fun currentTaskBoundary(): Long = taskDeliveryBoundary
        internal fun taskLifetimeTarget(): CallbackTargetResult =
            if (application) targets.application() else targets.currentRoom()

        /** 仅读取 refreshScope 后的缓存；不会在任务协调器回收时递归刷新。 */
        internal fun taskTargetFailure(target: CallbackTarget): ScheduleFailure? = synchronized(lock) {
            when {
                closed || revoked -> ScheduleFailure.OWNER_CLOSED
                targetsByIdentity[target]?.isCurrent() != true -> ScheduleFailure.STALE_TARGET
                else -> null
            }
        }
        init { refreshScope() }

        override val targets: CallbackTargets = object : CallbackTargets() {
            private fun capture(kind: Int): CallbackTargetResult {
                if (Thread.currentThread() !== hostThread) return CallbackTargetResult.Rejected(CallbackTargetFailure.WRONG_THREAD)
                refreshScope()
                if (!activeSafely()) return CallbackTargetResult.Rejected(CallbackTargetFailure.OWNER_CLOSED)
                return synchronized(lock) {
                    if (closed || revoked) return@synchronized CallbackTargetResult.Rejected(CallbackTargetFailure.OWNER_CLOSED)
                    if (kind == 0 && !application) return@synchronized CallbackTargetResult.Rejected(CallbackTargetFailure.UNAVAILABLE)
                    if (kind > 0 && current.room == null) return@synchronized CallbackTargetResult.Rejected(CallbackTargetFailure.NO_ROOM)
                    if (kind == 2 && current.generation == null) return@synchronized CallbackTargetResult.Rejected(CallbackTargetFailure.NO_MATCH)
                    // 目标可以复用，每种作用域最多一份；过期目标清掉，避免长期开服堆积 token。
                    targetsByIdentity.entries.removeIf { !it.value.isCurrent() }
                    val old = targetsByIdentity.entries.firstOrNull { it.value.kind == kind && it.value.isCurrent() }
                    if (old != null) return@synchronized CallbackTargetResult.Captured(old.key)
                    val target = issueTarget()
                    targetsByIdentity[target] = Target(kind, current, this@Owner)
                    CallbackTargetResult.Captured(target)
                }
            }
            override fun application() = capture(0)
            override fun currentRoom() = capture(1)
            override fun currentMatch() = capture(2)
        }

        val scheduler: PluginScheduler = object : PluginScheduler {
            override fun after(target: CallbackTarget, delayMillis: Long, callback: ScheduledCallback) =
                schedule(target, delayMillis, false, callback)

            override fun every(target: CallbackTarget, intervalMillis: Long, callback: ScheduledCallback) =
                schedule(target, intervalMillis, true, callback)

            private fun schedule(target: CallbackTarget, millis: Long, repeat: Boolean,
                                 callback: ScheduledCallback): ScheduleSubmission {
                if (Thread.currentThread() !== hostThread) return ScheduleSubmission.Rejected(ScheduleFailure.WRONG_THREAD)
                if (millis > MAX_DELAY_MILLIS || millis < if (repeat) MIN_INTERVAL_MILLIS else 0) {
                    return ScheduleSubmission.Rejected(ScheduleFailure.INVALID_ARGUMENT)
                }
                refreshScope()
                if (!activeSafely()) return ScheduleSubmission.Rejected(ScheduleFailure.OWNER_CLOSED)
                return synchronized(lock) {
                    if (closed || revoked) return@synchronized ScheduleSubmission.Rejected(ScheduleFailure.OWNER_CLOSED)
                    val bound = targetsByIdentity[target]
                    if (bound == null || !bound.isCurrent()) return@synchronized ScheduleSubmission.Rejected(ScheduleFailure.STALE_TARGET)
                    if (scheduled.size >= maxTasks || scheduled.values.count { it.owner === this@Owner } >= perOwner) {
                        return@synchronized ScheduleSubmission.Rejected(ScheduleFailure.QUEUE_FULL)
                    }
                    val now = nanoTime()
                    val interval = millis * 1_000_000L
                    val task = ScheduledTask(++nextScheduleId, this@Owner, bound, callback, now,
                        now + interval, if (repeat) interval else null)
                    scheduled[task.id] = task
                    ScheduleSubmission.Accepted(ScheduleTicket(task.id))
                }
            }
        }

        /** 宿主活性回调只能在 IO 锁外调用；返回前再检查回调内是否触发了租约关闭。 */
        internal fun activeSafely(): Boolean {
            if (closed || revoked) return false
            val activeNow = try { active() } catch (_: Exception) { false }
            return activeNow && !closed && !revoked
        }
        internal fun cachedScope(): IoScope = current
        internal fun refreshScope() {
            check(Thread.currentThread() === hostThread)
            val source = scopeSource
            if (closed || revoked || source == null) return
            val refreshed = try { source() } catch (_: Exception) { IoScope() }
            synchronized(lock) {
                if (!closed && !revoked && scopeSource === source) current = refreshed
            }
            taskService.onScopeChanged()
        }
        override fun submit(options: IoOptions, sink: CompletionSink<IoResult>, work: IoWork): IoSubmission =
            submitLane(options, sink, null, work)

        /** lane 只给宿主存储适配器使用；插件公共 API 不能指定另一个库或租约。 */
        fun submitLane(options: IoOptions, sink: CompletionSink<IoResult>, lane: String?, work: IoWork, inputBytes: Int = 0): IoSubmission {
            if (options.timeoutMillis !in 1..60000 || options.maxResultBytes !in 1..4*1024*1024 || inputBytes !in 0..4*1024*1024) {
                return IoSubmission.Rejected(IoFailure.INVALID_ARGUMENT)
            }
            if (Thread.currentThread() === hostThread) refreshScope()
            if (!activeSafely()) return IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
            return synchronized(lock) {
                if (closed || revoked) return@synchronized IoSubmission.Rejected(IoFailure.OWNER_CLOSED)
                if (submissionsPaused) return@synchronized IoSubmission.Rejected(IoFailure.UNAVAILABLE)
                val target = targetsByIdentity[sink.target] ?: return@synchronized IoSubmission.Rejected(IoFailure.STALE_TARGET)
                if (!target.isCurrent()) return@synchronized IoSubmission.Rejected(IoFailure.STALE_TARGET)
                if (tasks.size >= maxTasks || tasks.values.count { it.owner === this } >= perOwner ||
                    reservedBytes + options.maxResultBytes + inputBytes > maxBytes ||
                    tasks.values.filter { it.owner === this }.sumOf { it.options.maxResultBytes.toLong() + it.inputBytes } +
                        options.maxResultBytes + inputBytes > 4L * 1024 * 1024 ||
                    (lane != null && tasks.values.count { it.lane == lane } >= 64)) {
                    return@synchronized IoSubmission.Rejected(IoFailure.QUEUE_FULL)
                }
                val task = Task(++nextId, this, target, sink, work, lane, options, nanoTime(), inputBytes)
                tasks[task.id] = task
                reservedBytes += options.maxResultBytes + inputBytes
                lock.notifyAll()
                IoSubmission.Accepted(Ticket(task.id))
            }
        }

        override fun close() {
            val callbacks = synchronized(lock) {
                if (revoked) return
                revoked = true
                scopeSource = null
                targetsByIdentity.clear()
                scheduled.values.filter { it.owner === this }.toList().forEach {
                    finishScheduled(it, ScheduledTaskState.CANCELLED)
                }
                tasks.values.filter { it.owner === this }.toList().forEach {
                    it.cancelled.set(true)
                    if (it.execution == TaskExecution.QUEUED) { it.execution = TaskExecution.FINISHED; it.work = null }
                    it.delivery = TaskDelivery.DROPPED
                    it.sink = null
                    it.result = null
                    release(it)
                }
                if (isOwnerDrained(this)) owners.remove(this)
                // 先公布队首撤销，再在锁外调用可能阻塞或重入的关闭回调。
                lock.notifyAll()
                closeListeners.toList().also { closeListeners.clear() }
            }
            taskService.close()
            callbacks.forEach { callback ->
                try {
                    callback()
                } catch (error: Throwable) {
                    if (error is VirtualMachineError || error is ThreadDeath) throw error
                    logger.log(Level.WARNING, "插件 IO 租约关闭回调失败", error)
                }
            }
        }
        fun isDrained(): Boolean = synchronized(lock) { isOwnerDrained(this) }

        /** Worker 线程可据此拒绝 room/match target；不刷新宿主 scope。 */
        internal fun serviceSinkInfo(sink: CompletionSink<IoResult>): ServiceSinkInfo? {
            val target = synchronized(lock) {
                if (closed || revoked) return null
                targetsByIdentity[sink.target] ?: return null
            }
            if (Thread.currentThread() === hostThread) refreshScope()
            if (!activeSafely()) return null
            val kind = when (target.kind) {
                0 -> ServiceSinkKind.APPLICATION
                1 -> ServiceSinkKind.ROOM
                else -> ServiceSinkKind.MATCH
            }
            return synchronized(lock) {
                if (closed || revoked || targetsByIdentity[sink.target] !== target || !target.isCurrent()) null
                else ServiceSinkInfo(kind, true)
            }
        }

        /** 注册一次租约关闭回收；已关闭时返回 false。 */
        internal fun onServiceClose(callback: () -> Unit): tserver.api.Registration? {
            val listener: () -> Unit = { callback() }
            val registered = synchronized(lock) {
                if (revoked) false else {
                    closeListeners += listener
                    true
                }
            }
            if (!registered) {
                callback()
                return null
            }
            return tserver.api.Registration {
                synchronized(lock) { closeListeners.remove(listener) }
            }
        }

        /**
         * 宿主服务通道在宿主线程直接投递既有 IO 结果的窄入口。
         * 只确认同一租约登记的 target 仍有效，不创建后台任务，也不接管 sink 所有权。
         */
        internal fun deliverServiceResult(sink: CompletionSink<IoResult>, result: IoResult): Boolean {
            check(Thread.currentThread() === hostThread) { "IO 结果只能在宿主线程投递" }
            val target = synchronized(lock) {
                if (closed || revoked) return false
                targetsByIdentity[sink.target] ?: return false
            }
            refreshScope()
            if (!activeSafely()) return false
            val valid = synchronized(lock) {
                !closed && !revoked && targetsByIdentity[sink.target] === target && target.isCurrent()
            }
            if (!valid) return false
            sink.handler.handle(result)
            return true
        }
    }

    private inner class Target(val kind: Int, val expected: IoScope, val owner: Owner) {
        /** 只读运行时缓存；宿主 active/scopeSource 回调必须在锁外另行取样并复核。 */
        fun isCurrent(): Boolean = !closed && !owner.revoked && when (kind) {
            0 -> true
            1 -> owner.cachedScope().room == expected.room
            else -> owner.cachedScope() == expected
        }
    }

    private inner class ScheduledTask(
        val id: Long, val owner: Owner, val target: Target, val callback: ScheduledCallback,
        val created: Long, var due: Long, val interval: Long?,
    ) {
        var state = ScheduledTaskState.SCHEDULED
        var sequence = 0L
        fun snapshot() = ScheduledTaskSnapshot(id, state)
    }

    private inner class ScheduleTicket(private val id: Long) : ScheduledTicket {
        override fun snapshot(): ScheduledTaskSnapshot = synchronized(lock) {
            scheduled[id]?.snapshot() ?: scheduleHistory[id]
                ?: ScheduledTaskSnapshot(id, ScheduledTaskState.UNKNOWN)
        }
        override fun close() {
            synchronized(lock) { scheduled[id]?.let { finishScheduled(it, ScheduledTaskState.CANCELLED) } }
        }
    }

    private fun finishScheduled(task: ScheduledTask, state: ScheduledTaskState) {
        task.state = state
        if (scheduled.remove(task.id) != null) {
            scheduleHistory[task.id] = task.snapshot()
            while (scheduleHistory.size > 1024) scheduleHistory.remove(scheduleHistory.keys.first())
        }
    }

    private fun deliverScheduled(task: ScheduledTask) {
        var failed = false
        try {
            // 上一条回调可能触发返厅或重同步，同一轮内也必须重新检查目标。
            task.owner.refreshScope()
            val active = task.owner.activeSafely()
            val runnable = synchronized(lock) {
                active && scheduled[task.id] === task && task.target.isCurrent()
            }
            if (!runnable) {
                synchronized(lock) {
                    if (scheduled[task.id] === task) finishScheduled(task, ScheduledTaskState.TARGET_EXPIRED)
                }
                return
            }
            val now = nanoTime()
            val fire = ScheduledFire(++task.sequence, (now - task.created).coerceAtLeast(0) / 1_000_000,
                (now - task.due).coerceAtLeast(0) / 1_000_000)
            task.callback.run(fire)
        } catch (error: Throwable) {
            failed = true
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            logger.log(Level.WARNING, "插件调度回调失败；ticket=${task.id}", error)
        } finally {
            try {
                val shouldCheckActive = synchronized(lock) { scheduled[task.id] === task }
                val active = shouldCheckActive && task.owner.activeSafely()
                synchronized(lock) {
                    if (scheduled[task.id] === task) {
                        when {
                            failed -> finishScheduled(task, ScheduledTaskState.FAILED)
                            !active || !task.target.isCurrent() ->
                                finishScheduled(task, ScheduledTaskState.TARGET_EXPIRED)
                            task.interval == null -> finishScheduled(task, ScheduledTaskState.FINISHED)
                            else -> {
                                val now = nanoTime()
                                val missed = ((now - task.due).coerceAtLeast(0) / task.interval) + 1
                                task.due += missed * task.interval
                                task.state = ScheduledTaskState.SCHEDULED
                                // Put a rearmed timer behind its waiting siblings for the next drain.
                                scheduled.remove(task.id)
                                scheduled[task.id] = task
                            }
                        }
                    }
                }
            } finally {
                // active 的收尾取样也可能关闭 owner 或抛致命错误；在最外层 finally 释放调用栈占用。
                synchronized(lock) {
                    // 若收尾的 active/clock 抛错，不留下永远 RUNNING 的 timer。
                    if (scheduled[task.id] === task && task.state == ScheduledTaskState.RUNNING) {
                        finishScheduled(task, ScheduledTaskState.FAILED)
                    }
                    task.owner.scheduledCallbacksInFlight--
                    if (task.owner.revoked && isOwnerDrained(task.owner)) owners.remove(task.owner)
                    lock.notifyAll()
                }
            }
        }
    }

    private inner class Task(val id: Long, val owner: Owner, val target: Target,
        var sink: CompletionSink<IoResult>?, var work: IoWork?, val lane: String?, val options: IoOptions, val created: Long, val inputBytes: Int) {
        val cancelled = AtomicBoolean()
        var execution = TaskExecution.QUEUED
        var delivery = TaskDelivery.RESERVED
        var result: IoResult? = null
        var delivered = false
        var callbackRunning = false
        fun snapshot() = TaskSnapshot(id, execution, delivery, cancelled.get())
    }
    private inner class Ticket(val id: Long) : TaskTicket {
        override fun snapshot(): TaskSnapshot = synchronized(lock) {
            tasks[id]?.snapshot() ?: history[id] ?: TaskSnapshot(id, TaskExecution.FINISHED, TaskDelivery.DROPPED, true)
        }
        override fun cancel(): Boolean = synchronized(lock) {
            val task = tasks[id] ?: return@synchronized false
            if (task.execution == TaskExecution.FINISHED) return@synchronized false
            task.cancelled.set(true)
            if (task.execution == TaskExecution.QUEUED) {
                task.execution = TaskExecution.FINISHED
                task.work = null
                ready(task, IoResult.CancelledBeforeStart)
            }
            lock.notifyAll()
            true
        }
    }

    private fun ready(task: Task, result: IoResult) {
        if (task.result != null || task.delivered || task.sink == null) return
        task.result = result
        task.delivery = TaskDelivery.READY
    }
    private fun expire() {
        val now = nanoTime()
        var queueChanged = false
        tasks.values.toList().forEach { task ->
            if (!task.delivered && now - task.created >= task.options.timeoutMillis * 1_000_000) {
                task.cancelled.set(true)
                if (task.result is IoResult.Completed) task.result = IoResult.OutcomeUnknown(task.id)
                if (task.result != null) return@forEach
                if (task.execution == TaskExecution.QUEUED) {
                    task.execution = TaskExecution.FINISHED; task.work = null
                    queueChanged = true
                    ready(task, IoResult.CancelledBeforeStart)
                } else if (task.execution == TaskExecution.RUNNING) ready(task, IoResult.OutcomeUnknown(task.id))
            }
        }
        if (queueChanged) lock.notifyAll()
    }

    private fun takeWorkerTask(database: Boolean): Task? {
        while (true) {
            val queuedOwners = synchronized(lock) {
                if (closed && tasks.values.none {
                        it.execution == TaskExecution.QUEUED && (it.lane != null) == database
                    }) return null
                tasks.values.asSequence()
                    .filter { it.execution == TaskExecution.QUEUED && (it.lane != null) == database }
                    .map { it.owner }
                    .distinctBy { it.id }
                    .toList()
            }
            val sampledOwners = queuedOwners.toHashSet()
            val activeOwners = queuedOwners.filter { it.activeSafely() }.toHashSet()
            val selected = synchronized(lock) {
                expire()
                val stale = tasks.values.filter {
                    it.execution == TaskExecution.QUEUED && (it.lane != null) == database &&
                        (!it.target.isCurrent() ||
                            (it.owner in sampledOwners && it.owner !in activeOwners))
                }
                stale.forEach {
                    // runtime.close 先广播 closed 再逐个撤销 owner；worker 可能先于 owner.close 清理。
                    // 关闭请求的取消标志必须随最终快照入历史，不能由这两个路径谁先拿锁决定。
                    if (closed || it.owner.revoked) it.cancelled.set(true)
                    it.execution = TaskExecution.FINISHED; it.work = null; it.sink = null
                    it.delivery = TaskDelivery.DROPPED; release(it)
                }
                if (stale.isNotEmpty()) lock.notifyAll()
                val laneHeads = hashSetOf<String>()
                // 先按受理顺序保留各 lane 队首，再参与既有 owner 公平选择。
                // 未取样 owner 的队首也必须挡住后继，不能先按 activeOwners 过滤。
                val eligible = tasks.values.filter { it.execution == TaskExecution.QUEUED &&
                    (it.lane != null) == database &&
                    (it.lane == null || (laneHeads.add(it.lane) && it.lane !in busyLanes)) &&
                    it.owner in activeOwners }
                val task = (eligible.firstOrNull { it.owner.id > lastOwner } ?: eligible.firstOrNull())?.also {
                    lastOwner = it.owner.id
                    it.execution = TaskExecution.RUNNING
                    it.lane?.let { lane -> busyLanes += lane }
                }
                if (task == null) {
                    if (closed && tasks.values.none {
                            it.execution == TaskExecution.QUEUED && (it.lane != null) == database
                        }) return null
                    val hasUnsampled = tasks.values.any {
                        it.execution == TaskExecution.QUEUED && (it.lane != null) == database &&
                            it.owner !in sampledOwners
                    }
                    // 检查与等待不能分开持锁，否则会漏掉完成/撤销队首后的唤醒。
                    // 活性和时钟可在锁外改变，保留有界轮询；新 owner 则立即重取样。
                    if (!hasUnsampled) lock.wait(50)
                }
                task
            }
            if (selected != null) return selected
        }
    }

    private fun worker(database: Boolean) {
        while (true) {
            val task = takeWorkerTask(database) ?: return
            var fatal: Throwable? = null
            val result = try {
                val value = task.work!!.run(CancellationSignal { task.cancelled.get() })
                IoResult.Completed(IoValues.copy(value, task.options.maxResultBytes))
            } catch (_: IoValueLimit) {
                IoResult.Failed(IoFailure.RESULT_TOO_LARGE)
            } catch (error: Throwable) {
                if (error is VirtualMachineError || error is ThreadDeath) fatal = error
                if (error is InterruptedException) Thread.currentThread().interrupt()
                IoResult.Failed(IoFailure.EXECUTION_FAILED)
            }
            synchronized(lock) {
                expire()
                task.execution = TaskExecution.FINISHED
                task.work = null
                task.lane?.let { busyLanes -= it }
                if (fatal != null) {
                    fatalFailure = fatal
                    task.delivery = TaskDelivery.DROPPED; task.sink = null; task.result = null
                } else ready(task, result)
                release(task)
                lock.notifyAll()
            }
            if (fatal != null) throw fatal
            // 插件自行设置的中断不能使 worker 的下一次 wait 永久失败。
            Thread.interrupted()
        }
    }

    /** A single-use work cut; newly completed IO and newly due timers wait for the next drain. */
    internal class DrainBoundary internal constructor(
        internal val runtime: PluginIoRuntime,
        internal val io: Set<Long>,
        internal val timers: Set<Long>,
        internal val serial: Long,
    ) { internal var consumed = false }

    internal fun captureBoundary(): DrainBoundary {
        check(Thread.currentThread() === hostThread && !draining)
        val now = nanoTime()
        return synchronized(lock) {
            // Timeouts at the cut are eligible now; timeouts produced by later callbacks are not.
            expire()
            DrainBoundary(this, tasks.values.filter { it.delivery == TaskDelivery.READY }.mapTo(linkedSetOf()) { it.id },
                scheduled.values.filter { it.state == ScheduledTaskState.SCHEDULED && now - it.due >= 0 }.mapTo(linkedSetOf()) { it.id }, ++taskBoundarySerial)
        }
    }

    /** 每轮最多 8 条/2ms，每个租约最多 2 条；预算不抢占已进入的回调。 */
    fun drain(maxCallbacks: Int = 8, maxNanos: Long = 2_000_000): Int = drain(captureBoundary(), maxCallbacks, maxNanos)

    internal fun drain(boundary: DrainBoundary, maxCallbacks: Int = 8, maxNanos: Long = 2_000_000): Int {
        check(Thread.currentThread() === hostThread && !draining)
        check(boundary.runtime === this && !boundary.consumed) { "IO boundary must belong to this runtime and be single use" }
        require(maxCallbacks > 0 && maxNanos >= 0)
        boundary.consumed = true
        fatalFailure?.let { throw it }
        var count = 0
        draining = true
        taskDeliveryBoundary = boundary.serial
        try {
            // Even a failing clock/allocation after consuming the boundary must release the reentry barrier.
            val started = nanoTime()
            val deliveredByOwner = hashMapOf<Long, Int>()
            val remainingIo = boundary.io.toMutableSet()
            val remainingTimers = boundary.timers.toMutableSet()
            // 宿主回调必须先离开 IO 锁；锁内只消费这里取得的缓存快照。
            val ownersNow = synchronized(lock) { owners.toList() }
            ownersNow.forEach { it.refreshScope() }
            val scheduledNow = synchronized(lock) { scheduled.values.toList() }
            val activeScheduledOwners = scheduledNow.asSequence()
                .map { it.owner }
                .distinctBy { it.id }
                .filter { it.activeSafely() }
                .toHashSet()
            synchronized(lock) {
                expire()
                scheduledNow.filter {
                    scheduled[it.id] === it &&
                        (it.owner !in activeScheduledOwners || !it.target.isCurrent())
                }.forEach {
                    finishScheduled(it, ScheduledTaskState.TARGET_EXPIRED)
                }
            }
            while (count < maxCallbacks && nanoTime() - started < maxNanos) {
                val (task, scheduledTask) = synchronized(lock) {
                    val eligibleIo = tasks.values.filter { it.id in remainingIo && it.delivery == TaskDelivery.READY &&
                        deliveredByOwner.getOrDefault(it.owner.id, 0) < 2 }
                    val eligibleTimers = scheduled.values.filter { it.id in remainingTimers && it.state == ScheduledTaskState.SCHEDULED &&
                        deliveredByOwner.getOrDefault(it.owner.id, 0) < 2 }
                    val candidates = (eligibleIo.map { it.owner.id } + eligibleTimers.map { it.owner.id }).distinct().sorted()
                    val selectedOwner = candidates.firstOrNull { it > lastCallbackOwner } ?: candidates.firstOrNull()
                    val io = eligibleIo.firstOrNull { it.owner.id == selectedOwner }
                    val timer = eligibleTimers.firstOrNull { it.owner.id == selectedOwner }
                    if (selectedOwner != null) lastCallbackOwner = selectedOwner
                    if (timer != null && (preferScheduled || io == null)) {
                        preferScheduled = false
                        remainingTimers.remove(timer.id)
                        timer.state = ScheduledTaskState.RUNNING
                        timer.owner.scheduledCallbacksInFlight++
                        null to timer
                    } else if (io != null) {
                        preferScheduled = true
                        remainingIo.remove(io.id)
                        io.delivered = true; io.callbackRunning = true
                        io to null
                    } else null to null
                }

                if (scheduledTask != null) {
                    deliverScheduled(scheduledTask)
                    deliveredByOwner.merge(scheduledTask.owner.id, 1, Int::plus)
                    count++
                    continue
                }
                if (task == null) break
                val sink = task.sink
                val result = task.result
                var delivery = TaskDelivery.DROPPED
                try {
                    task.owner.refreshScope()
                    val active = task.owner.activeSafely()
                    val runnable = synchronized(lock) {
                        active && task.delivery == TaskDelivery.READY &&
                            task.sink === sink && task.result === result && task.target.isCurrent()
                    }
                    if (runnable && sink != null && result != null) {
                        sink.handler.handle(result)
                        delivery = TaskDelivery.EXECUTED
                    }
                } catch (error: Throwable) {
                    delivery = TaskDelivery.FAILED
                    if (error is VirtualMachineError || error is ThreadDeath) throw error
                    logger.log(Level.WARNING, "后台结果回调失败；ticket=${task.id}", error)
                } finally {
                    synchronized(lock) {
                        task.delivery = delivery; task.sink = null; task.result = null; task.callbackRunning = false
                        release(task)
                    }
                }
                deliveredByOwner.merge(task.owner.id, 1, Int::plus)
                count++
            }
        } finally { taskDeliveryBoundary = 0; draining = false }
        return count
    }

    private fun release(task: Task) {
        if (task.execution != TaskExecution.FINISHED || task.callbackRunning ||
            task.delivery in setOf(TaskDelivery.RESERVED, TaskDelivery.READY)) return
        if (tasks.remove(task.id) != null) {
            reservedBytes -= task.options.maxResultBytes + task.inputBytes
            history[task.id] = task.snapshot()
            while (history.size > 1024) history.remove(history.keys.first())
            if (task.owner.revoked && isOwnerDrained(task.owner)) owners.remove(task.owner)
        }
    }
    /** 仅在 lock 内调用；已取消 timer 的回调栈可能仍在运行。 */
    private fun isOwnerDrained(owner: Owner): Boolean =
        owner.scheduledCallbacksInFlight == 0 && tasks.values.none { it.owner === owner }

    fun stats(): IoRuntimeStats = synchronized(lock) {
        IoRuntimeStats(tasks.size, tasks.values.count { it.execution == TaskExecution.RUNNING }, reservedBytes, owners.size)
    }

    /** Freeze admission and task accounting at the same boundary, including submissions from HTTP threads. */
    internal fun pauseSubmissionsIfDrained(): Boolean = synchronized(lock) {
        check(Thread.currentThread() === hostThread)
        if (closed || submissionsPaused || tasks.isNotEmpty() || owners.any { it.scheduledCallbacksInFlight != 0 }) {
            return@synchronized false
        }
        submissionsPaused = true
        true
    }

    internal fun resumeSubmissions() = synchronized(lock) {
        check(Thread.currentThread() === hostThread)
        submissionsPaused = false
    }

    private companion object {
        const val MIN_INTERVAL_MILLIS = 100L
        const val MAX_DELAY_MILLIS = 86_400_000L
    }
    /** 非阻塞撤销；运行中的闭包仍由后台线程持有，不能宣称已经终止。 */
    override fun close() {
        val snapshot = synchronized(lock) {
            if (closed) return
            closed = true
            owners.toList().also { lock.notifyAll() }
        }
        snapshot.forEach { it.close() }
    }
    /** 仅供应用锁外最终收尾；共享一个总期限，不能在 scheduler 回调内等待自己的调用栈。 */
    fun awaitTermination(timeoutMillis: Long): Boolean {
        if (Thread.currentThread() === hostThread && synchronized(lock) {
                owners.any { it.scheduledCallbacksInFlight != 0 }
            }) return false
        val deadline = System.nanoTime() + timeoutMillis.coerceAtLeast(0) * 1_000_000
        threads.forEach {
            val remaining = deadline - System.nanoTime()
            if (remaining > 0) it.join((remaining / 1_000_000).coerceAtLeast(1))
        }
        if (threads.any { it.isAlive }) return false
        return synchronized(lock) {
            while (owners.any { it.scheduledCallbacksInFlight != 0 }) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return@synchronized false
                lock.wait(remaining / 1_000_000, (remaining % 1_000_000).toInt())
            }
            true
        }
    }
}
