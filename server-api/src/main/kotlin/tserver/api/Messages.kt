package tserver.api

import java.util.concurrent.CompletionStage

/** 当前真实连接的值引用；重连后旧目标失效，昵称和槽位不能作为收件地址。 */
data class MessageTarget(val sessionId: String, val instanceId: String, val playerId: String)

/** 精确阶段上下文；阶段循环回来也不能使旧消息复活。null scope 明确表示仅受连接生命周期约束。 */
data class MessageScope(
    val sessionId: String,
    val instanceId: String,
    val generation: Long,
    val phase: RoomPhase,
)

enum class MessageColor { DEFAULT, GREEN, RED, BLUE, YELLOW, CYAN, WHITE, BLACK, PINK, ORANGE, PURPLE, GRAY }

/** 一份按阅读顺序编写的正文，换行表示消息块中的行；整体校验、限长与分段由宿主负责。 */
data class RoomMessage(
    val text: String,
    val scope: MessageScope?,
    val color: MessageColor = MessageColor.DEFAULT,
    /** Display label only; not an authenticated player or system identity. */
    val senderLabel: String = "SERVER",
)

enum class PluginMessageFailure {
    INVALID_CONTENT, DENIED, QUEUE_FULL, RATE_LIMITED, OWNER_CLOSED, SERVICE_CLOSED,
    NOT_READY, STALE_TARGET, STALE_MATCH, UNSUPPORTED, SEND_FAILED, TOO_MANY_TARGETS,
}

enum class PluginMessageStatus { SUBMITTED, PARTIAL, REJECTED, EMPTY }

data class PluginMessageTargetResult(
    val target: MessageTarget,
    val submittedFrames: Int,
    val totalFrames: Int,
    val failure: PluginMessageFailure? = null,
)

/** 仅证明已向有效连接提交，不保证客户端显示或阅读。 */
data class PluginMessageReport(
    val id: Long,
    val status: PluginMessageStatus,
    val targets: List<PluginMessageTargetResult>,
    val failure: PluginMessageFailure? = null,
)

sealed interface PluginMessageSubmission {
    data class Accepted(val id: Long, val completion: CompletionStage<PluginMessageReport>) : PluginMessageSubmission
    data class Rejected(val reason: PluginMessageFailure) : PluginMessageSubmission
}

/** 发送范围由宿主按插件元数据授予；收件范围不从文案或事件当事人猜测。 */
interface PluginMessages {
    fun toPlayer(target: MessageTarget, message: RoomMessage): PluginMessageSubmission
    fun toRoom(message: RoomMessage): PluginMessageSubmission

    object Unsupported : PluginMessages {
        override fun toPlayer(target: MessageTarget, message: RoomMessage): PluginMessageSubmission =
            throw UnsupportedCapabilityException(HostCapability.MESSAGES)
        override fun toRoom(message: RoomMessage): PluginMessageSubmission =
            throw UnsupportedCapabilityException(HostCapability.MESSAGES)
    }
}
