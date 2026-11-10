package tserver.api.task

import tserver.api.Registration
import tserver.api.io.CallbackTarget
import tserver.api.io.IoValue
import java.util.Collections

/** 宿主发行的实例引用。仅原引用可用；重建同值对象不授予访问权。 */
data class TaskRef(val id: String)
data class TaskAddress(val task: TaskRef, val stepVersion: Long)
enum class TaskStatus { RUNNING, WAITING, CLOSING, FINISHED }
enum class TaskResultKind { SUCCESS, FAILURE, CANCELLED, NEEDS_REVIEW }
data class TaskResult(val kind: TaskResultKind, val value: IoValue = IoValue.Null, val reason: String? = null)
enum class TaskFailure {
    UNSUPPORTED, WRONG_THREAD, OWNER_CLOSED, STALE_TARGET, STALE_STEP, NOT_FOUND,
    INVALID_ARGUMENT, UNKNOWN_DEFINITION, DUPLICATE_DEFINITION, KEY_CONFLICT,
    LIMIT_EXCEEDED, QUEUE_FULL, NOT_RUNNING, CHILDREN_ACTIVE,
}
enum class ChildClosePolicy { WAIT, CANCEL }
enum class ChildWaitMode { ALL, ANY }

/** 参数是可复制的公共值；不承载引擎对象。timeout 只发一次事件，不推断业务失败。 */
data class TaskSpec(val definitionId: String, val input: IoValue = IoValue.Null, val timeoutMillis: Long = 60_000)
data class TaskPreset(val id: String, val task: TaskSpec)

sealed interface TaskEvent {
    data object Started : TaskEvent
    data class Signal(val name: String, val value: IoValue) : TaskEvent
    data class Timer(val key: String, val value: IoValue) : TaskEvent
    data object TimedOut : TaskEvent
    data class ChildStarted(val key: String, val child: TaskRef) : TaskEvent
    data class ChildRejected(val key: String, val reason: TaskFailure) : TaskEvent
    /** 所有权事件不绑定父任务的旧 Phase；仍仅属于这个父实例。 */
    data class ChildFinished(val key: String, val child: TaskRef, val result: TaskResult) : TaskEvent
    class ChildrenReady(results: Map<String, TaskResult>) : TaskEvent {
        val results: Map<String, TaskResult> = Collections.unmodifiableMap(LinkedHashMap(results))
    }
    class ChildrenWaitRejected(keys: Set<String>, val reason: TaskFailure) : TaskEvent {
        val keys: Set<String> = Collections.unmodifiableSet(LinkedHashSet(keys))
    }
    data class EffectFailed(val key: String) : TaskEvent
}

/** 同一次步骤中的 effect/timer key 幂等；改变参数必须使用新键或显式进入新步骤。 */
sealed interface TaskCommand {
    data class Effect(val key: String, val value: IoValue = IoValue.Null) : TaskCommand
    data class After(val key: String, val delayMillis: Long, val value: IoValue = IoValue.Null) : TaskCommand
    data class Spawn(val key: String, val task: TaskSpec) : TaskCommand
    data class CancelChild(val key: String) : TaskCommand
    class AwaitChildren(keys: Set<String>, val mode: ChildWaitMode = ChildWaitMode.ALL) : TaskCommand {
        val keys: Set<String> = Collections.unmodifiableSet(LinkedHashSet(keys))
    }
}

sealed interface TaskDecision {
    /** 更新局部状态但保留当前步骤，尚未返回的本步骤结果仍有效。 */
    class Stay(val state: IoValue, commands: List<TaskCommand> = emptyList()) : TaskDecision {
        val commands: List<TaskCommand> = Collections.unmodifiableList(commands.toList())
    }
    /** 显式进入新步骤，即使 phase 名相同也换代；旧 signal/timer/effect 不再执行。 */
    class Goto(val phase: String, val state: IoValue = IoValue.Null, commands: List<TaskCommand> = emptyList()) : TaskDecision {
        val commands: List<TaskCommand> = Collections.unmodifiableList(commands.toList())
    }
    data class Finish(val result: TaskResult, val children: ChildClosePolicy = ChildClosePolicy.WAIT,
                      val graceMillis: Long = 30_000) : TaskDecision
}

data class TaskTurn(val address: TaskAddress, val phase: String, val input: IoValue,
                    val state: IoValue, val event: TaskEvent)
fun interface TaskReducer { fun reduce(turn: TaskTurn): TaskDecision }
data class TaskEffect(val address: TaskAddress, val key: String, val value: IoValue)
/** 宿主短回调；使用既有租约能力，结果通过 signal(address, ...) 回投。不得阻塞。 */
fun interface TaskEffectHandler { fun execute(effect: TaskEffect) }
class TaskDefinition(val id: String, val reducer: TaskReducer, val initialPhase: String = "start",
                     val effects: TaskEffectHandler? = null)

class TaskSnapshot(val ref: TaskRef, val parent: TaskRef?, val definitionId: String,
                   val phase: String, val stepVersion: Long, val status: TaskStatus,
                   val state: IoValue, val result: TaskResult?, children: Map<String, TaskRef>) {
    val children: Map<String, TaskRef> = Collections.unmodifiableMap(LinkedHashMap(children))
    val address: TaskAddress get() = TaskAddress(ref, stepVersion)
}
sealed interface TaskRegistration {
    data class Registered(val registration: Registration) : TaskRegistration
    data class Rejected(val reason: TaskFailure) : TaskRegistration
}
sealed interface TaskStart {
    data class Accepted(val task: TaskRef, val existing: Boolean = false) : TaskStart
    data class Rejected(val reason: TaskFailure) : TaskStart
}
sealed interface TaskAction {
    data object Accepted : TaskAction
    data class Rejected(val reason: TaskFailure) : TaskAction
}
sealed interface TaskLookup {
    data class Found(val snapshot: TaskSnapshot) : TaskLookup
    data class Rejected(val reason: TaskFailure) : TaskLookup
}

/**
 * 每插件租约一个任务域，不是跨插件注册中心或持久工作流。
 * start 的 key 在 target + 当前保留根实例内去重；业务 exactly-once 仍由持久账本负责。
 * callbacks/IO 由原插件租约持有，任务结束不撤销已提交副作用。首版不接管任意 AutoCloseable，
 * 不提供自动重试、跨作用域移交、持久恢复或无所有者 detach。
 */
interface PluginTasks {
    fun register(definition: TaskDefinition): TaskRegistration
    fun registerPreset(preset: TaskPreset): TaskRegistration
    fun start(key: String, target: CallbackTarget, task: TaskSpec): TaskStart
    fun startPreset(key: String, target: CallbackTarget, presetId: String, input: IoValue? = null): TaskStart
    fun signal(address: TaskAddress, name: String, value: IoValue = IoValue.Null): TaskAction
    fun snapshot(task: TaskRef): TaskLookup
    fun cancel(task: TaskRef): TaskAction
    /** 显式释放已结束根任务树的内存与启动键；之后同键可再次启动，不用于持久业务去重。 */
    fun forget(task: TaskRef): TaskAction

    object Unsupported : PluginTasks {
        override fun register(definition: TaskDefinition) = TaskRegistration.Rejected(TaskFailure.UNSUPPORTED)
        override fun registerPreset(preset: TaskPreset) = TaskRegistration.Rejected(TaskFailure.UNSUPPORTED)
        override fun start(key: String, target: CallbackTarget, task: TaskSpec) = TaskStart.Rejected(TaskFailure.UNSUPPORTED)
        override fun startPreset(key: String, target: CallbackTarget, presetId: String, input: IoValue?) = TaskStart.Rejected(TaskFailure.UNSUPPORTED)
        override fun signal(address: TaskAddress, name: String, value: IoValue) = TaskAction.Rejected(TaskFailure.UNSUPPORTED)
        override fun snapshot(task: TaskRef) = TaskLookup.Rejected(TaskFailure.UNSUPPORTED)
        override fun cancel(task: TaskRef) = TaskAction.Rejected(TaskFailure.UNSUPPORTED)
        override fun forget(task: TaskRef) = TaskAction.Rejected(TaskFailure.UNSUPPORTED)
    }
}
