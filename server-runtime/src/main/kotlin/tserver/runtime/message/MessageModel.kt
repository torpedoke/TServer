package tserver.runtime.message

import tserver.api.MessageScope
import java.util.concurrent.CompletionStage
import tserver.game.*

sealed interface MessageAudience {
    data object Broadcast : MessageAudience
    data class Direct(val target: MessageConnectionRef) : MessageAudience
}

sealed interface MessageLifetime {
    data object Connection : MessageLifetime
    data class Match(val generation: MatchGeneration) : MessageLifetime

    /**
     * 由宿主绑定的精确阶段上下文：会话、适配器实例、代次与阶段同时匹配才有效。
     * 入队时与宿主当前上下文比较，发送时每帧复查；阶段循环回来或代次推进都不会复活旧消息。
     */
    data class Stage(val scope: MessageScope) : MessageLifetime
}

data class MessageRequest(
    val text: String,
    val audience: MessageAudience,
    val appearance: MessageAppearance = MessageAppearance.ServerLabel(),
    val lifetime: MessageLifetime = MessageLifetime.Connection,
    /** 原版聊天新消息显示在上方；拆帧后反序发送，使完整消息块按正文顺序阅读。部分发送时可能只显示末尾。 */
    val newestFirstDisplay: Boolean = true,
)

enum class MessageFailure {
    INVALID_CONTENT, DENIED, QUEUE_FULL, RATE_LIMITED, OWNER_CLOSED, SERVICE_CLOSED,
    NOT_READY, STALE_TARGET, STALE_MATCH, UNSUPPORTED, SEND_FAILED, TOO_MANY_TARGETS,
}

data class MessageTargetResult(
    val target: MessageConnectionRef,
    val submittedFrames: Int,
    val totalFrames: Int,
    val failure: MessageFailure? = null,
)

enum class MessageDispatchStatus { SUBMITTED, PARTIAL, REJECTED, EMPTY }
data class MessageDispatchReport(
    val id: Long,
    val status: MessageDispatchStatus,
    val targets: List<MessageTargetResult>,
    val failure: MessageFailure? = null,
)

sealed interface MessageSubmission {
    data class Accepted(val id: Long, val completion: CompletionStage<MessageDispatchReport>) : MessageSubmission
    data class Rejected(val reason: MessageFailure) : MessageSubmission
}

/** 由宿主授予，不能由每条消息自行声明权限。CORE 仅保留入队容量，不改变消息块之间的提交顺序。 */
data class MessageGrants(val direct: Boolean = false, val broadcast: Boolean = false)
enum class MessageLane { NORMAL, CORE }

interface MessageSender : AutoCloseable {
    fun submit(request: MessageRequest): MessageSubmission
    fun broadcast(text: String, appearance: MessageAppearance = MessageAppearance.ServerLabel()): MessageSubmission =
        submit(MessageRequest(text, MessageAudience.Broadcast, appearance))
    fun send(target: MessageConnectionRef, text: String,
        appearance: MessageAppearance = MessageAppearance.ServerLabel()): MessageSubmission =
        submit(MessageRequest(text, MessageAudience.Direct(target), appearance))
}

/** 只由唯一会话编排线程调用，不在网络回调中采样引擎。 */
interface MessageTransport {
    fun snapshot(): MessageRoomSnapshot?
    fun send(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult
}

data class MessageLimits(
    val capacity: Int = 128,
    val reservedCoreCapacity: Int = 16,
    val pendingPerOwner: Int = 16,
    val maxOwners: Int = 64,
    val requestsPerSecond: Int = 8,
    val maxTextLength: Int = 4096,
    val maxFramesPerMessage: Int = 12,
    val maxTargets: Int = 64,
    val maxFrameLength: Int = 180,
) {
    init {
        require(capacity > 0 && reservedCoreCapacity in 0 until capacity && pendingPerOwner > 0 && maxOwners > 0)
        require(requestsPerSecond > 0 && maxTextLength > 0 && maxFramesPerMessage > 0 && maxTargets > 0)
        require(maxFrameLength in 2..180)
    }
}
