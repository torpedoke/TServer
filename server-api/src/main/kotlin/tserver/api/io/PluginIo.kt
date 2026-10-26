package tserver.api.io

import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.IdentityHashMap

/**
 * 宿主签发的回投目标。实现由宿主提供；插件可以持有，但不能把伪造实现或
 * 其他插件租约的目标用于提交，宿主会在 submit 时按 token 表再次核对。
 */
interface CallbackTarget {
    /** 唯一合法的结果 sink 创建入口；创建本身不占用队列或回投额度。 */
    fun <T : Any> sink(handler: HostCallback<T>): CompletionSink<T> =
        CompletionSink(this, handler)
}

/** 非 data class，避免通过 copy 替换目标或 handler。 */
class CompletionSink<T : Any> internal constructor(
    val target: CallbackTarget,
    val handler: HostCallback<T>,
)

fun interface HostCallback<T : Any> {
    fun handle(value: T)
}

interface CallbackTargets {
    fun application(): CallbackTargetResult
    fun currentRoom(): CallbackTargetResult
    fun currentMatch(): CallbackTargetResult
}

sealed interface CallbackTargetResult {
    data class Captured(val target: CallbackTarget) : CallbackTargetResult
    data class Rejected(val reason: CallbackTargetFailure) : CallbackTargetResult
}

enum class CallbackTargetFailure {
    NO_ROOM,
    NO_MATCH,
    WRONG_THREAD,
    OWNER_CLOSED,
    NOT_AUTHORIZED,
    NOT_READY,
    UNSUPPORTED,
}

/** 提交时绑定一次性结果回投。Accepted 前由宿主预留结果和回调额度。 */
interface PluginIo {
    val callbacks: CallbackTargets

    fun submit(
        options: IoOptions,
        completion: CompletionSink<IoResult>,
        work: IoWork,
    ): IoSubmission

    fun post(
        target: CallbackTarget,
        value: IoValue,
        handler: HostCallback<IoValue>,
    ): CallbackSubmission

    /** 旧宿主或未装配 IO 时使用的明确拒绝实现。 */
    object Unsupported : PluginIo {
        override val callbacks: CallbackTargets = object : CallbackTargets {
            override fun application() =
                CallbackTargetResult.Rejected(CallbackTargetFailure.UNSUPPORTED)

            override fun currentRoom() =
                CallbackTargetResult.Rejected(CallbackTargetFailure.UNSUPPORTED)

            override fun currentMatch() =
                CallbackTargetResult.Rejected(CallbackTargetFailure.UNSUPPORTED)
        }

        override fun submit(
            options: IoOptions,
            completion: CompletionSink<IoResult>,
            work: IoWork,
        ): IoSubmission = IoSubmission.Rejected(IoFailure.UNSUPPORTED)

        override fun post(
            target: CallbackTarget,
            value: IoValue,
            handler: HostCallback<IoValue>,
        ): CallbackSubmission = CallbackSubmission.Rejected(IoFailure.UNSUPPORTED)
    }
}

data class IoOptions(
    val label: String,
    val responseTimeoutMillis: Long,
    val maxResultBytes: Int,
) {
    init {
        require(label.isNotBlank() && label.length <= MAX_LABEL_LENGTH) { "label 长度无效" }
        require(responseTimeoutMillis > 0) { "responseTimeoutMillis 必须为正数" }
        require(maxResultBytes > 0) { "maxResultBytes 必须为正数" }
    }

    companion object {
        const val MAX_LABEL_LENGTH = 128
    }
}

fun interface IoWork {
    fun run(cancellation: CancellationSignal): IoValue
}

interface CancellationSignal {
    val requested: Boolean
}

interface TaskTicket {
    val id: String

    /** 不等待执行、不携带结果正文，只返回有界元数据。 */
    fun snapshot(): TaskSnapshot

    fun requestCancellation(): CancellationRequest
}

data class TaskSnapshot(
    val id: String,
    val label: String,
    val execution: TaskExecutionState,
    val delivery: TaskDeliveryState,
)

enum class TaskExecutionState {
    QUEUED,
    RUNNING,
    FINISHED,
}

enum class TaskDeliveryState {
    RESERVED,
    READY,
    EXECUTED,
    DROPPED,
    FAILED,
}

enum class CancellationRequest {
    REQUESTED,
    ALREADY_TERMINAL,
    NOT_OWNER,
    UNKNOWN_TICKET,
}

sealed interface IoSubmission {
    data class Accepted(val ticket: TaskTicket) : IoSubmission
    data class Rejected(val reason: IoFailure) : IoSubmission
}

sealed interface CallbackSubmission {
    data class Queued(val callbackId: String) : CallbackSubmission
    data class Rejected(val reason: IoFailure) : CallbackSubmission
}

enum class IoFailure {
    INVALID_ARGUMENT,
    INVALID_VALUE,
    UNSUPPORTED,
    QUEUE_FULL,
    RATE_LIMITED,
    RESULT_BUDGET_EXCEEDED,
    RESULT_LIMIT_EXCEEDED,
    STALE_TARGET,
    OWNER_CLOSED,
    /** 宿主已停止接收新任务（关服或运行时关闭）。 */
    SERVICE_CLOSED,
    CANCELLED_BEFORE_START,
    OUTCOME_UNKNOWN,
    INTERRUPTED,
    EXECUTION_FAILED,
    INTERNAL,
}

sealed interface IoResult {
    data class Completed(val value: IoValue) : IoResult
    data class Failed(val reason: IoFailure, val diagnosticId: String) : IoResult
    data object CancelledBeforeStart : IoResult
    data class OutcomeUnknown(val ticketId: String) : IoResult
}

/**
 * 宿主可复制的封闭不可变值树。构造集合时会复制；校验在提交边界执行，
 * 限制深度、元素数和编码大小，避免把任意插件对象堆进回投队列。
 */
sealed interface IoValue {
    data object Null : IoValue
    data class Bool(val value: Boolean) : IoValue
    data class Int64(val value: Long) : IoValue
    data class Float64(val value: Double) : IoValue {
        init { require(value.isFinite()) { "Float64 必须有限" } }
    }
    data class Text(val value: String) : IoValue
    class Bytes private constructor(private val content: ByteArray) : IoValue {
        val size: Int get() = content.size
        fun copyBytes(): ByteArray = content.copyOf()
        override fun equals(other: Any?): Boolean =
            other is Bytes && content.contentEquals(other.content)
        override fun hashCode(): Int = content.contentHashCode()
        override fun toString(): String = "Bytes(size=$size)"
        companion object {
            fun of(bytes: ByteArray): Bytes = Bytes(bytes.copyOf())
        }
    }
    class ListValue internal constructor(values: List<IoValue>) : IoValue {
        val values: List<IoValue> = Collections.unmodifiableList(ArrayList(values))
        override fun equals(other: Any?): Boolean = other is ListValue && values == other.values
        override fun hashCode(): Int = values.hashCode()
        override fun toString(): String = "ListValue(${values.size})"
    }
    class ObjectValue internal constructor(values: Map<String, IoValue>) : IoValue {
        val values: Map<String, IoValue> = Collections.unmodifiableMap(LinkedHashMap(values))
        override fun equals(other: Any?): Boolean = other is ObjectValue && values == other.values
        override fun hashCode(): Int = values.hashCode()
        override fun toString(): String = "ObjectValue(${values.size})"
    }

    companion object {
        const val DEFAULT_MAX_DEPTH = 16
        const val DEFAULT_MAX_NODES = 10_000
        const val DEFAULT_MAX_BYTES = 64 * 1024
        const val MAX_BYTES = 4 * 1024 * 1024

        fun list(values: List<IoValue>): ListValue = ListValue(values)
        fun obj(values: Map<String, IoValue>): ObjectValue = ObjectValue(values)

        /** 供宿主提交边界复核；不执行任何插件代码。 */
        fun validate(
            value: IoValue,
            maxBytes: Int = DEFAULT_MAX_BYTES,
            maxDepth: Int = DEFAULT_MAX_DEPTH,
            maxNodes: Int = DEFAULT_MAX_NODES,
        ): IoValueValidation {
            if (maxBytes !in 1..MAX_BYTES) return IoValueValidation.Rejected(IoFailure.RESULT_BUDGET_EXCEEDED)
            val visited = IdentityHashMap<Any, Boolean>()
            var nodes = 0
            var bytes = 0L

            fun visit(current: IoValue, depth: Int): IoFailure? {
                if (depth > maxDepth || ++nodes > maxNodes) return IoFailure.RESULT_LIMIT_EXCEEDED
                return when (current) {
                    IoValue.Null -> {
                        bytes += 1
                        null
                    }
                    is IoValue.Bool -> {
                        bytes += 1
                        null
                    }
                    is IoValue.Int64 -> {
                        bytes += 8
                        null
                    }
                    is IoValue.Float64 -> {
                        bytes += 8
                        null
                    }
                    is IoValue.Text -> {
                        bytes += 4L + current.value.toByteArray(StandardCharsets.UTF_8).size
                        null
                    }
                    is IoValue.Bytes -> {
                        bytes += 4L + current.size
                        null
                    }
                    is IoValue.ListValue -> {
                        if (visited.put(current, true) != null) return IoFailure.INVALID_VALUE
                        bytes += 4
                        for (item in current.values) visit(item, depth + 1)?.let { return it }
                        null
                    }
                    is IoValue.ObjectValue -> {
                        if (visited.put(current, true) != null) return IoFailure.INVALID_VALUE
                        bytes += 4
                        for ((key, item) in current.values) {
                            if (key.length > 256) return IoFailure.RESULT_LIMIT_EXCEEDED
                            bytes += 4L + key.toByteArray(StandardCharsets.UTF_8).size
                            visit(item, depth + 1)?.let { return it }
                        }
                        null
                    }
                }.also {
                    if (it == null && bytes > maxBytes) return IoFailure.RESULT_BUDGET_EXCEEDED
                }
            }

            return visit(value, 0)?.let(IoValueValidation::Rejected)
                ?: IoValueValidation.Valid(bytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), nodes)
        }
    }
}

sealed interface IoValueValidation {
    data class Valid(val encodedBytes: Int, val nodes: Int) : IoValueValidation
    data class Rejected(val reason: IoFailure) : IoValueValidation
}
