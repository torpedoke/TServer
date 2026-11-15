package tserver.runtime.task

import tserver.api.Registration
import tserver.api.io.*
import tserver.api.schedule.*
import tserver.api.task.*
import tserver.api.task.TaskSnapshot
import tserver.runtime.io.IoValues
import tserver.runtime.io.PluginIoRuntime
import java.util.ArrayDeque
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

/** 一个插件租约一个实例；只借用既有 scheduler，每个活跃租约最多一个 100ms 唤醒。 */
internal class PluginTaskRuntime(
    private val owner: PluginIoRuntime.Owner,
    private val nanoTime: () -> Long,
    private val maxRecords: Int = 256,
    private val maxActive: Int = 64,
    private val maxQueue: Int = 128,
    private val maxCommands: Int = 16,
    private val logger: Logger = Logger.getLogger(PluginTaskRuntime::class.java.name),
) : PluginTasks, AutoCloseable {
    private val thread = Thread.currentThread()
    private val definitions = linkedMapOf<String, TaskDefinition>()
    private val presets = linkedMapOf<String, TaskPreset>()
    private val records = linkedMapOf<String, Node>()
    private var pump: ScheduledTicket? = null
    private var closed = false
    private var lastServed: String? = null
    private var queued = 0

    private class Node(val ref: TaskRef, val key: String, val target: CallbackTarget,
                       val spec: TaskSpec, var definition: TaskDefinition?, val parent: Node?,
                       val depth: Int, now: Long) {
        var phase = requireNotNull(definition).initialPhase
        var version = 0L
        var state: IoValue = IoValue.Null
        var status = TaskStatus.RUNNING
        var result: TaskResult? = null
        var pendingResult: TaskResult? = null
        val children = linkedMapOf<String, Node>()
        val queue = ArrayDeque<Work>()
        val timers = linkedMapOf<String, Timer>()
        val effects = linkedMapOf<String, IoValue>()
        var wait: TaskCommand.AwaitChildren? = null
        var waitVersion = 0L
        val timeout = now + spec.timeoutMillis * 1_000_000L
        var timedOut = false
        var closeDeadline = 0L
    }
    private data class Work(val boundary: Long, val version: Long?, val event: TaskEvent? = null,
                            val effect: TaskCommand.Effect? = null)
    private data class Timer(val due: Long, val delay: Long, val value: IoValue, val version: Long, var fired: Boolean = false)

    private fun guard(): TaskFailure? {
        if (Thread.currentThread() !== thread) return TaskFailure.WRONG_THREAD
        if (closed || !owner.activeSafely()) return TaskFailure.OWNER_CLOSED
        owner.refreshScope()
        if (closed || !owner.activeSafely()) return TaskFailure.OWNER_CLOSED
        return null
    }
    private fun validName(name: String) = name.length in 1..128 && name.none { it.isISOControl() } && name.isNotBlank()
    private fun validDelay(delay: Long) = delay in 0..86_400_000L
    private fun copy(value: IoValue): IoValue = IoValues.copy(value, 16_384)
    private fun copySpec(spec: TaskSpec): TaskSpec {
        require(validName(spec.definitionId) && spec.timeoutMillis in 1..86_400_000L)
        return spec.copy(input = copy(spec.input))
    }
    private fun copyResult(result: TaskResult): TaskResult {
        val reason = result.reason
        require(reason == null || reason.length <= 256 && reason.none { it.isISOControl() })
        return result.copy(value = copy(result.value))
    }
    private fun targetFailure(target: CallbackTarget): TaskFailure? = when (owner.taskTargetFailure(target)) {
        null -> null
        ScheduleFailure.WRONG_THREAD -> TaskFailure.WRONG_THREAD
        ScheduleFailure.OWNER_CLOSED -> TaskFailure.OWNER_CLOSED
        else -> TaskFailure.STALE_TARGET
    }
    private fun node(ref: TaskRef) = records[ref.id]?.takeIf { it.ref === ref }

    @Synchronized override fun register(definition: TaskDefinition): TaskRegistration {
        guard()?.let { return TaskRegistration.Rejected(it) }
        if (!validName(definition.id) || !validName(definition.initialPhase)) return TaskRegistration.Rejected(TaskFailure.INVALID_ARGUMENT)
        if (definitions.containsKey(definition.id)) return TaskRegistration.Rejected(TaskFailure.DUPLICATE_DEFINITION)
        if (definitions.size >= 64) return TaskRegistration.Rejected(TaskFailure.LIMIT_EXCEEDED)
        definitions[definition.id] = definition
        return TaskRegistration.Registered(Registration { synchronized(this) {
            check(Thread.currentThread() === thread)
            if (definitions[definition.id] === definition) definitions.remove(definition.id)
        } })
    }

    @Synchronized override fun registerPreset(preset: TaskPreset): TaskRegistration {
        guard()?.let { return TaskRegistration.Rejected(it) }
        if (!validName(preset.id)) return TaskRegistration.Rejected(TaskFailure.INVALID_ARGUMENT)
        if (presets.containsKey(preset.id)) return TaskRegistration.Rejected(TaskFailure.DUPLICATE_DEFINITION)
        if (presets.size >= 64) return TaskRegistration.Rejected(TaskFailure.LIMIT_EXCEEDED)
        val frozen = try { preset.copy(task = copySpec(preset.task)) } catch (_: IllegalArgumentException) {
            return TaskRegistration.Rejected(TaskFailure.INVALID_ARGUMENT)
        }
        if (!definitions.containsKey(frozen.task.definitionId)) return TaskRegistration.Rejected(TaskFailure.UNKNOWN_DEFINITION)
        presets[preset.id] = frozen
        return TaskRegistration.Registered(Registration { synchronized(this) {
            check(Thread.currentThread() === thread)
            if (presets[preset.id] === frozen) presets.remove(preset.id)
        } })
    }

    @Synchronized override fun startPreset(key: String, target: CallbackTarget, presetId: String, input: IoValue?): TaskStart {
        guard()?.let { return TaskStart.Rejected(it) }
        val preset = presets[presetId] ?: return TaskStart.Rejected(TaskFailure.UNKNOWN_DEFINITION)
        return start(key, target, if (input == null) preset.task else preset.task.copy(input = input))
    }

    @Synchronized override fun start(key: String, target: CallbackTarget, task: TaskSpec): TaskStart {
        guard()?.let { return TaskStart.Rejected(it) }
        reconcile()
        return startNode(key, target, task, null)
    }

    private fun startNode(key: String, target: CallbackTarget, task: TaskSpec, parent: Node?): TaskStart {
        if (!validName(key)) return TaskStart.Rejected(TaskFailure.INVALID_ARGUMENT)
        targetFailure(target)?.let { return TaskStart.Rejected(it) }
        val spec = try { copySpec(task) } catch (_: IllegalArgumentException) {
            return TaskStart.Rejected(TaskFailure.INVALID_ARGUMENT)
        }
        val existing = if (parent != null) parent.children[key] else records.values.firstOrNull {
            it.parent == null && it.key == key && it.target === target
        }
        if (existing != null) return if (sameSpec(existing.spec, spec)) TaskStart.Accepted(existing.ref, true)
            else TaskStart.Rejected(TaskFailure.KEY_CONFLICT)
        if (parent != null && (parent.status == TaskStatus.CLOSING || parent.status == TaskStatus.FINISHED)) {
            return TaskStart.Rejected(TaskFailure.NOT_RUNNING)
        }
        val definition = definitions[spec.definitionId] ?: return TaskStart.Rejected(TaskFailure.UNKNOWN_DEFINITION)
        if (records.size >= maxRecords || records.values.count { it.status != TaskStatus.FINISHED } >= maxActive ||
            (parent != null && (parent.depth >= 8 || parent.children.size >= 32))) return TaskStart.Rejected(TaskFailure.LIMIT_EXCEEDED)
        if (queued >= maxQueue) return TaskStart.Rejected(TaskFailure.QUEUE_FULL)
        ensurePump()?.let { return TaskStart.Rejected(it) }
        val created = Node(TaskRef(UUID.randomUUID().toString()), key, target, spec, definition, parent,
            (parent?.depth ?: -1) + 1, nanoTime())
        records[created.ref.id] = created
        parent?.children?.put(key, created)
        enqueue(created, created.version, TaskEvent.Started)
        return TaskStart.Accepted(created.ref)
    }

    private fun ensurePump(): TaskFailure? {
        val state = pump?.snapshot()?.state
        if (state == ScheduledTaskState.SCHEDULED || state == ScheduledTaskState.RUNNING) return null
        val target = when (val captured = owner.taskLifetimeTarget()) {
            is CallbackTargetResult.Captured -> captured.target
            is CallbackTargetResult.Rejected -> return TaskFailure.STALE_TARGET
        }
        return when (val submitted = owner.scheduler.every(target, owner.taskPumpIntervalMillis()) { advance() }) {
            is ScheduleSubmission.Accepted -> { pump = submitted.ticket; null }
            is ScheduleSubmission.Rejected -> when (submitted.reason) {
                ScheduleFailure.QUEUE_FULL -> TaskFailure.QUEUE_FULL
                ScheduleFailure.OWNER_CLOSED -> TaskFailure.OWNER_CLOSED
                else -> TaskFailure.STALE_TARGET
            }
        }
    }

    @Synchronized override fun signal(address: TaskAddress, name: String, value: IoValue): TaskAction {
        guard()?.let { return TaskAction.Rejected(it) }
        if (!validName(name)) return TaskAction.Rejected(TaskFailure.INVALID_ARGUMENT)
        val task = node(address.task) ?: return TaskAction.Rejected(TaskFailure.NOT_FOUND)
        targetFailure(task.target)?.let { expire(task, it); return TaskAction.Rejected(it) }
        if (task.status == TaskStatus.FINISHED || task.status == TaskStatus.CLOSING) return TaskAction.Rejected(TaskFailure.NOT_RUNNING)
        if (task.version != address.stepVersion) return TaskAction.Rejected(TaskFailure.STALE_STEP)
        val frozen = try { copy(value) } catch (_: IllegalArgumentException) { return TaskAction.Rejected(TaskFailure.INVALID_ARGUMENT) }
        if (queued >= maxQueue || task.queue.size >= 32) return TaskAction.Rejected(TaskFailure.QUEUE_FULL)
        enqueue(task, task.version, TaskEvent.Signal(name, frozen))
        return TaskAction.Accepted
    }

    @Synchronized override fun snapshot(task: TaskRef): TaskLookup {
        guard()?.let { return TaskLookup.Rejected(it) }
        reconcile()
        val found = node(task) ?: return TaskLookup.Rejected(TaskFailure.NOT_FOUND)
        return TaskLookup.Found(TaskSnapshot(found.ref, found.parent?.ref, found.spec.definitionId, found.phase,
            found.version, found.status, found.state, found.result, found.children.mapValues { it.value.ref }))
    }

    @Synchronized override fun cancel(task: TaskRef): TaskAction {
        guard()?.let { return TaskAction.Rejected(it) }
        val found = node(task) ?: return TaskAction.Rejected(TaskFailure.NOT_FOUND)
        stop(found, TaskResult(TaskResultKind.CANCELLED, reason = "CANCELLED"))
        idle()
        return TaskAction.Accepted
    }

    @Synchronized override fun forget(task: TaskRef): TaskAction {
        guard()?.let { return TaskAction.Rejected(it) }
        val found = node(task) ?: return TaskAction.Rejected(TaskFailure.NOT_FOUND)
        if (found.parent != null || found.status != TaskStatus.FINISHED) return TaskAction.Rejected(TaskFailure.CHILDREN_ACTIVE)
        fun remove(current: Node) { current.children.values.forEach { remove(it) }; records.remove(current.ref.id) }
        remove(found)
        return TaskAction.Accepted
    }

    private fun enqueue(task: Node, version: Long?, event: TaskEvent? = null, effect: TaskCommand.Effect? = null) {
        if (task.status == TaskStatus.FINISHED || task.status == TaskStatus.CLOSING) return
        if (queued >= maxQueue || task.queue.size >= 32) {
            stop(task, TaskResult(TaskResultKind.FAILURE, reason = "EVENT_QUEUE_FULL")); return
        }
        task.queue.addLast(Work(owner.nextTaskBoundary(), version, event, effect))
        queued++
        task.status = TaskStatus.RUNNING
    }

    @Synchronized private fun advance() {
        if (guard() != null) { close(); return }
        reconcile()
        val now = nanoTime()
        for (task in records.values.toList()) {
            if (task.status == TaskStatus.FINISHED) continue
            if (task.status == TaskStatus.CLOSING) {
                if (now - task.closeDeadline >= 0) stop(task, TaskResult(TaskResultKind.NEEDS_REVIEW, reason = "CHILDREN_TIMEOUT"))
                continue
            }
            if (!task.timedOut && now - task.timeout >= 0) {
                task.timedOut = true; enqueue(task, null, TaskEvent.TimedOut)
            }
            for ((key, timer) in task.timers.toMap()) {
                if (!timer.fired && now - timer.due >= 0) {
                    timer.fired = true; enqueue(task, timer.version, TaskEvent.Timer(key, timer.value))
                }
            }
        }
        val boundary = owner.currentTaskBoundary()
        val started = nanoTime()
        var count = 0
        val served = hashMapOf<String, Int>()
        while (count < 16 && nanoTime() - started < 1_000_000L) {
            val eligible = records.values.filter {
                it.queue.peekFirst()?.boundary?.let { ready -> ready <= boundary } == true && (served[it.ref.id] ?: 0) < 2
            }
            if (eligible.isEmpty()) break
            val allIds = records.keys.toList()
            val lastIndex = allIds.indexOf(lastServed)
            val task = eligible.firstOrNull { allIds.indexOf(it.ref.id) > lastIndex } ?: eligible.first()
            lastServed = task.ref.id
            served[task.ref.id] = (served[task.ref.id] ?: 0) + 1
            val work = task.queue.removeFirst(); queued--; count++
            if (work.version != null && work.version != task.version) continue
            if (task.status == TaskStatus.FINISHED || task.status == TaskStatus.CLOSING) continue
            targetFailure(task.target)?.let { expire(task, it) }
            if (task.status == TaskStatus.FINISHED) continue
            deliver(task, work)
            if (task.status == TaskStatus.RUNNING && task.queue.isEmpty()) task.status = TaskStatus.WAITING
        }
        idle()
    }

    private fun deliver(task: Node, work: Work) {
        val definition = task.definition ?: return
        val deliveredPhase = task.phase
        val deliveredVersion = task.version
        if (work.effect != null) {
            try {
                val handler = definition.effects ?: error("Effect handler is not installed")
                handler.execute(TaskEffect(TaskAddress(task.ref, task.version), work.effect.key, work.effect.value))
            } catch (error: Throwable) {
                fatal(error)
                reportFailure(task, deliveredPhase, deliveredVersion, "EFFECT_FAILED", work.effect.key, error)
                if (!closed && records[task.ref.id] === task) enqueue(task, work.version, TaskEvent.EffectFailed(work.effect.key))
            }
            return
        }
        try {
            val decision = definition.reducer.reduce(TaskTurn(TaskAddress(task.ref, task.version), task.phase,
                task.spec.input, task.state, requireNotNull(work.event)))
            if (closed || task.status == TaskStatus.FINISHED || task.status == TaskStatus.CLOSING) return
            targetFailure(task.target)?.let { expire(task, it); return }
            when (decision) {
                is TaskDecision.Finish -> {
                    require(validDelay(decision.graceMillis))
                    finish(task, copyResult(decision.result), decision.children, decision.graceMillis)
                }
                is TaskDecision.Stay -> apply(task, null, copy(decision.state), prepare(decision.commands))
                is TaskDecision.Goto -> {
                    require(validName(decision.phase))
                    apply(task, decision.phase, copy(decision.state), prepare(decision.commands))
                }
            }
        } catch (error: Throwable) {
            fatal(error)
            reportFailure(task, deliveredPhase, deliveredVersion, "REDUCER_OR_DECISION_FAILED", null, error)
            if (!closed) stop(task, TaskResult(TaskResultKind.FAILURE, reason = "REDUCER_OR_DECISION_FAILED"))
        }
    }

    /** 先复制整个决定再执行；非法 DTO 不产生前半批副作用。 */
    private fun prepare(commands: List<TaskCommand>): List<TaskCommand> {
        require(commands.size <= maxCommands)
        return commands.map { command -> when (command) {
            is TaskCommand.Effect -> { require(validName(command.key)); command.copy(value = copy(command.value)) }
            is TaskCommand.After -> {
                require(validName(command.key) && validDelay(command.delayMillis)); command.copy(value = copy(command.value))
            }
            is TaskCommand.Spawn -> { require(validName(command.key)); command.copy(task = copySpec(command.task)) }
            is TaskCommand.CancelChild -> { require(validName(command.key)); command }
            is TaskCommand.AwaitChildren -> {
                require(command.keys.isNotEmpty() && command.keys.size <= 32 && command.keys.all(::validName)); command
            }
        } }
    }

    private fun apply(task: Node, phase: String?, state: IoValue, commands: List<TaskCommand>) {
        if (phase != null) {
            task.phase = phase; task.version++
            task.timers.clear(); task.effects.clear(); task.wait = null
            val retained = task.queue.filter { it.version == null }
            queued -= task.queue.size; task.queue.clear(); task.queue.addAll(retained); queued += retained.size
        }
        task.state = state
        for (command in commands) {
            if (task.status == TaskStatus.FINISHED || task.status == TaskStatus.CLOSING) break
            when (command) {
                is TaskCommand.Effect -> {
                    require(task.definition?.effects != null)
                    val previous = task.effects[command.key]
                    if (previous != null) require(equalValue(previous, command.value))
                    else {
                        require(task.effects.size < 32)
                        task.effects[command.key] = command.value
                        enqueue(task, task.version, effect = command)
                    }
                }
                is TaskCommand.After -> {
                    val previous = task.timers[command.key]
                    if (previous != null) require(previous.delay == command.delayMillis && equalValue(previous.value, command.value))
                    else {
                        require(task.timers.size < 16)
                        task.timers[command.key] = Timer(nanoTime() + command.delayMillis * 1_000_000L,
                            command.delayMillis, command.value, task.version)
                    }
                }
                is TaskCommand.Spawn -> when (val child = startNode(command.key, task.target, command.task, task)) {
                    is TaskStart.Accepted -> enqueue(task, task.version, TaskEvent.ChildStarted(command.key, child.task))
                    is TaskStart.Rejected -> enqueue(task, task.version, TaskEvent.ChildRejected(command.key, child.reason))
                }
                is TaskCommand.CancelChild -> task.children[command.key]?.let {
                    stop(it, TaskResult(TaskResultKind.CANCELLED, reason = "PARENT_CANCELLED_CHILD"))
                }
                is TaskCommand.AwaitChildren -> {
                    if (command.keys.any { it !in task.children }) {
                        enqueue(task, task.version, TaskEvent.ChildrenWaitRejected(command.keys, TaskFailure.NOT_FOUND))
                    } else {
                        task.wait = command; task.waitVersion = task.version; checkWait(task)
                    }
                }
            }
        }
    }

    private fun checkWait(task: Node) {
        val waiting = task.wait ?: return
        if (task.waitVersion != task.version) { task.wait = null; return }
        val results = waiting.keys.mapNotNull { key -> task.children[key]?.result?.let { key to it } }.toMap()
        if ((waiting.mode == ChildWaitMode.ANY && results.isNotEmpty()) || results.size == waiting.keys.size) {
            task.wait = null
            enqueue(task, task.version, TaskEvent.ChildrenReady(results))
        }
    }

    private fun clearWork(task: Node) {
        queued -= task.queue.size; task.queue.clear(); task.timers.clear(); task.effects.clear(); task.wait = null
    }
    private fun finish(task: Node, result: TaskResult, policy: ChildClosePolicy, grace: Long) {
        task.status = TaskStatus.CLOSING; task.pendingResult = result; clearWork(task)
        task.closeDeadline = nanoTime() + grace * 1_000_000L
        if (policy == ChildClosePolicy.CANCEL) task.children.values.toList().forEach {
            stop(it, TaskResult(TaskResultKind.CANCELLED, reason = "PARENT_CLOSING"))
        }
        completeWhenReady(task)
    }
    private fun stop(task: Node, result: TaskResult) {
        if (task.status == TaskStatus.FINISHED) return
        finish(task, result, ChildClosePolicy.CANCEL, 0)
    }
    private fun completeWhenReady(task: Node) {
        if (task.status != TaskStatus.CLOSING || task.children.values.any { it.status != TaskStatus.FINISHED }) return
        task.result = requireNotNull(task.pendingResult); task.pendingResult = null
        task.status = TaskStatus.FINISHED; task.definition = null
        task.parent?.let { parent ->
            if (parent.status == TaskStatus.CLOSING) completeWhenReady(parent)
            else {
                enqueue(parent, null, TaskEvent.ChildFinished(task.key, task.ref, requireNotNull(task.result)))
                checkWait(parent)
            }
        }
    }
    private fun expire(task: Node, failure: TaskFailure) = stop(task, TaskResult(TaskResultKind.CANCELLED, reason = failure.name))
    @Synchronized internal fun onScopeChanged() { if (!closed) reconcile() }

    private fun reconcile() {
        for (task in records.values.toList()) if (task.status != TaskStatus.FINISHED) targetFailure(task.target)?.let { expire(task, it) }
        idle()
    }
    private fun idle() {
        if (records.values.none { it.status != TaskStatus.FINISHED }) { pump?.close(); pump = null }
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true
        pump?.close(); pump = null
        // 不调用插件代码：游戏/IO 的副作用及任意资源仍由原租约持有。
        records.clear(); definitions.clear(); presets.clear(); queued = 0
    }
    /** 不记录输入/状态/信号值；日志故障不能阻断原本的错误事件或终止结果。 */
    private fun reportFailure(task: Node, phase: String, version: Long, code: String, effect: String?, error: Throwable) {
        try {
            logger.log(Level.WARNING,
                "Task failure code=$code owner=${owner.id} definition=${task.spec.definitionId} task=${task.ref.id} phase=$phase step=$version effect=${effect ?: "-"}", error)
        } catch (loggingError: Throwable) {
            fatal(loggingError)
        }
    }

    private fun fatal(error: Throwable) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        if (error is VirtualMachineError || error is ThreadDeath) throw error
    }
    private fun sameSpec(a: TaskSpec, b: TaskSpec) = a.definitionId == b.definitionId && a.timeoutMillis == b.timeoutMillis && equalValue(a.input, b.input)
    private fun equalValue(a: IoValue, b: IoValue): Boolean = when {
        a is IoValue.Bytes && b is IoValue.Bytes -> a.value.contentEquals(b.value)
        a is IoValue.Array && b is IoValue.Array -> a.values.size == b.values.size && a.values.indices.all { equalValue(a.values[it], b.values[it]) }
        a is IoValue.Record && b is IoValue.Record -> a.values.keys == b.values.keys && a.values.all { (key, value) -> equalValue(value, b.values.getValue(key)) }
        else -> a == b
    }
}
