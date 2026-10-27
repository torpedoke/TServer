package tserver.api.io

import java.util.Collections

/** 只允许可复制、可计量的值，不接受引擎对象、异常、ResultSet 或自定义实现。 */
sealed interface IoValue {
    data object Null : IoValue
    data class Text(val value: String) : IoValue
    data class Number(val value: Double) : IoValue
    data class Bool(val value: Boolean) : IoValue
    class Bytes(value: ByteArray) : IoValue {
        private val data = value.copyOf()
        val size: Int get() = data.size
        val value: ByteArray get() = data.copyOf()
    }
    class Array(values: List<IoValue>) : IoValue {
        val values: List<IoValue> = Collections.unmodifiableList(values.toList())
    }
    class Record(values: Map<String, IoValue>) : IoValue {
        val values: Map<String, IoValue> = Collections.unmodifiableMap(LinkedHashMap(values))
    }
}

fun interface HostCallback<T : Any> { fun handle(value: T) }
class CallbackTarget private constructor() {
    fun <T : Any> sink(handler: HostCallback<T>): CompletionSink<T> = CompletionSink.issue(this, handler)
    companion object { internal fun issue() = CallbackTarget() }
}
class CompletionSink<T : Any> private constructor(val target: CallbackTarget, val handler: HostCallback<T>) {
    companion object {
        internal fun <T : Any> issue(target: CallbackTarget, handler: HostCallback<T>) = CompletionSink(target, handler)
    }
}
enum class CallbackTargetFailure { UNAVAILABLE, WRONG_THREAD, OWNER_CLOSED, NO_ROOM, NO_MATCH }
sealed interface CallbackTargetResult {
    data class Captured(val target: CallbackTarget) : CallbackTargetResult
    data class Rejected(val reason: CallbackTargetFailure) : CallbackTargetResult
}
/** 发放的对象仍须由宿主按引用登记；插件自建 targets 工厂不能伪造有效能力。 */
abstract class CallbackTargets {
    protected fun issueTarget(): CallbackTarget = CallbackTarget.issue()
    abstract fun application(): CallbackTargetResult
    abstract fun currentRoom(): CallbackTargetResult
    abstract fun currentMatch(): CallbackTargetResult
}
enum class IoFailure { UNAVAILABLE, OWNER_CLOSED, INVALID_ARGUMENT, QUEUE_FULL, WRONG_THREAD, STALE_TARGET, RESULT_TOO_LARGE, EXECUTION_FAILED }
sealed interface IoResult {
    data class Completed(val value: IoValue) : IoResult
    data class Failed(val reason: IoFailure) : IoResult
    data object CancelledBeforeStart : IoResult
    data class OutcomeUnknown(val ticketId: Long) : IoResult
}
data class IoOptions(val timeoutMillis: Long = 5000, val maxResultBytes: Int = 65536)
fun interface CancellationSignal { fun isCancellationRequested(): Boolean }
fun interface IoWork { fun run(signal: CancellationSignal): IoValue }
enum class TaskExecution { QUEUED, RUNNING, FINISHED }
enum class TaskDelivery { RESERVED, READY, EXECUTED, DROPPED, FAILED }
data class TaskSnapshot(val id: Long, val execution: TaskExecution, val delivery: TaskDelivery, val cancellationRequested: Boolean)
interface TaskTicket {
    fun snapshot(): TaskSnapshot
    /** 只请求协作取消；false/true 均不能证明已运行任务没有副作用。 */
    fun cancel(): Boolean
}
sealed interface IoSubmission {
    data class Accepted(val ticket: TaskTicket) : IoSubmission
    data class Rejected(val reason: IoFailure) : IoSubmission
}
interface PluginIo {
    val targets: CallbackTargets
    fun submit(options: IoOptions = IoOptions(), sink: CompletionSink<IoResult>, work: IoWork): IoSubmission
    object Unsupported : PluginIo {
        override val targets = object : CallbackTargets() {
            override fun application() = CallbackTargetResult.Rejected(CallbackTargetFailure.UNAVAILABLE)
            override fun currentRoom() = application()
            override fun currentMatch() = application()
        }
        override fun submit(options: IoOptions, sink: CompletionSink<IoResult>, work: IoWork) =
            IoSubmission.Rejected(IoFailure.UNAVAILABLE)
    }
}
