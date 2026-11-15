package tserver.runtime.message

import tserver.api.MessageColor
import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.PluginMessageFailure
import tserver.api.PluginMessageReport
import tserver.api.PluginMessageStatus
import tserver.api.PluginMessageSubmission
import tserver.api.PluginMessageTargetResult
import tserver.api.PluginMessages
import tserver.api.RoomMessage
import tserver.game.ChatColor
import tserver.game.MessageAppearance
import tserver.game.MessageConnectionRef
import tserver.game.PlayerId
import tserver.game.SessionId
import java.util.Collections

/**
 * 解析插件描述中的 `message-access`。缺省（缺失或空白）表示不授予任何发送范围；
 * 未知项、空项都按无效元数据拒绝，避免拼写错误被静默降级。
 */
object PluginMessageAccess {
    fun parse(value: String?): MessageGrants {
        if (value == null || value.isBlank()) return MessageGrants()
        var direct = false
        var broadcast = false
        value.split(',').forEach { token ->
            when (val item = token.trim()) {
                "direct" -> direct = true
                "broadcast" -> broadcast = true
                "" -> throw IllegalArgumentException("message-access 包含空项")
                else -> throw IllegalArgumentException("未知的 message-access 值：$item")
            }
        }
        return MessageGrants(direct = direct, broadcast = broadcast)
    }
}

/**
 * server-api 的插件消息入口到 [SessionMessages] 的窄桥。
 *
 * - 收件范围由宿主授予的 [grants] 决定，插件元数据缺省即不可发送；
 * - 文本样式固定为 SERVER 标签，只接受公开调色板语义，插件不能冒充玩家发送者；
 * - 显式 scope 必须与宿主当前上下文完全一致，否则入队即拒绝；null scope 仍绑定
 *   当前会话实例和连接，私信失效只报 STALE_TARGET，绝不退回公共广播；
 * - 返回值中的类型只使用 server-api DTO，不泄露 game-contract 连接或官方对象。
 */
internal class PluginMessageBridge(
    private val sender: MessageSender,
    private val grants: MessageGrants,
    private val currentScope: () -> MessageScope?,
    private val active: () -> Boolean,
) : PluginMessages, AutoCloseable {

    override fun toPlayer(target: MessageTarget, message: RoomMessage): PluginMessageSubmission {
        if (!isActive()) return PluginMessageSubmission.Rejected(PluginMessageFailure.OWNER_CLOSED)
        if (!grants.direct) return PluginMessageSubmission.Rejected(PluginMessageFailure.DENIED)
        val scope = when (val binding = bind(message.scope)) {
            is Binding.Current -> binding.scope
            Binding.NotReady -> return PluginMessageSubmission.Rejected(PluginMessageFailure.NOT_READY)
            Binding.Stale -> return PluginMessageSubmission.Rejected(PluginMessageFailure.STALE_MATCH)
        }
        if (target.sessionId != scope.sessionId || target.instanceId != scope.instanceId) {
            return PluginMessageSubmission.Rejected(PluginMessageFailure.STALE_TARGET)
        }
        val connection = MessageConnectionRef(
            SessionId(scope.sessionId), scope.instanceId, PlayerId(target.playerId),
        )
        return convert(sender.submit(request(message, MessageAudience.Direct(connection), scope)))
    }

    override fun toRoom(message: RoomMessage): PluginMessageSubmission {
        if (!isActive()) return PluginMessageSubmission.Rejected(PluginMessageFailure.OWNER_CLOSED)
        if (!grants.broadcast) return PluginMessageSubmission.Rejected(PluginMessageFailure.DENIED)
        val scope = when (val binding = bind(message.scope)) {
            is Binding.Current -> binding.scope
            Binding.NotReady -> return PluginMessageSubmission.Rejected(PluginMessageFailure.NOT_READY)
            Binding.Stale -> return PluginMessageSubmission.Rejected(PluginMessageFailure.STALE_MATCH)
        }
        return convert(sender.submit(request(message, MessageAudience.Broadcast, scope)))
    }

    private fun isActive(): Boolean = try {
        active()
    } catch (_: Exception) {
        false
    }

    private sealed interface Binding {
        data class Current(val scope: MessageScope) : Binding
        /** 宿主还没有可用的阶段上下文（未加载、已关闭或快照暂不可用）。 */
        data object NotReady : Binding
        /** 已知但已经过期的阶段上下文，与“尚未就绪”区分开。 */
        data object Stale : Binding
    }

    /**
     * 只接受宿主当前上下文；显式声明其他会话、实例、代次或阶段一律视为过期。
     * 省略 scope 表示连接有效期，但仍以当前实例校验收件地址。
     */
    private fun bind(declared: MessageScope?): Binding {
        val current = currentScope() ?: return Binding.NotReady
        if (declared != null && declared != current) return Binding.Stale
        return Binding.Current(current)
    }

    private fun request(message: RoomMessage, audience: MessageAudience, scope: MessageScope): MessageRequest =
        MessageRequest(
            text = message.text,
            audience = audience,
            appearance = MessageAppearance.ServerLabel(message.color.toChatColor(), message.senderLabel),
            lifetime = if (message.scope == null) MessageLifetime.Connection else MessageLifetime.Stage(scope),
        )

    private fun convert(submission: MessageSubmission): PluginMessageSubmission = when (submission) {
        is MessageSubmission.Rejected -> PluginMessageSubmission.Rejected(submission.reason.toApi())
        is MessageSubmission.Accepted -> PluginMessageSubmission.Accepted(
            submission.id, submission.completion.thenApply { it.toApi() },
        )
    }

    override fun close() = sender.close()
}

private fun MessageDispatchReport.toApi(): PluginMessageReport = PluginMessageReport(
    id = id,
    status = status.toApi(),
    targets = Collections.unmodifiableList(targets.map { it.toApi() }),
    failure = failure?.toApi(),
)

private fun MessageTargetResult.toApi(): PluginMessageTargetResult = PluginMessageTargetResult(
    target = MessageTarget(target.sessionId.value, target.instanceId, target.player.value),
    submittedFrames = submittedFrames,
    totalFrames = totalFrames,
    failure = failure?.toApi(),
)

/** 显式映射，不依赖 ordinal，也不把官方颜色索引交给插件。 */
private fun MessageColor.toChatColor(): ChatColor = when (this) {
    MessageColor.DEFAULT -> ChatColor.DEFAULT
    MessageColor.GREEN -> ChatColor.GREEN
    MessageColor.RED -> ChatColor.RED
    MessageColor.BLUE -> ChatColor.BLUE
    MessageColor.YELLOW -> ChatColor.YELLOW
    MessageColor.CYAN -> ChatColor.CYAN
    MessageColor.WHITE -> ChatColor.WHITE
    MessageColor.BLACK -> ChatColor.BLACK
    MessageColor.PINK -> ChatColor.PINK
    MessageColor.ORANGE -> ChatColor.ORANGE
    MessageColor.PURPLE -> ChatColor.PURPLE
    MessageColor.GRAY -> ChatColor.GRAY
}

private fun MessageFailure.toApi(): PluginMessageFailure = when (this) {
    MessageFailure.INVALID_CONTENT -> PluginMessageFailure.INVALID_CONTENT
    MessageFailure.DENIED -> PluginMessageFailure.DENIED
    MessageFailure.QUEUE_FULL -> PluginMessageFailure.QUEUE_FULL
    MessageFailure.RATE_LIMITED -> PluginMessageFailure.RATE_LIMITED
    MessageFailure.OWNER_CLOSED -> PluginMessageFailure.OWNER_CLOSED
    MessageFailure.SERVICE_CLOSED -> PluginMessageFailure.SERVICE_CLOSED
    MessageFailure.NOT_READY -> PluginMessageFailure.NOT_READY
    MessageFailure.STALE_TARGET -> PluginMessageFailure.STALE_TARGET
    MessageFailure.STALE_MATCH -> PluginMessageFailure.STALE_MATCH
    MessageFailure.UNSUPPORTED -> PluginMessageFailure.UNSUPPORTED
    MessageFailure.SEND_FAILED -> PluginMessageFailure.SEND_FAILED
    MessageFailure.TOO_MANY_TARGETS -> PluginMessageFailure.TOO_MANY_TARGETS
}

private fun MessageDispatchStatus.toApi(): PluginMessageStatus = when (this) {
    MessageDispatchStatus.SUBMITTED -> PluginMessageStatus.SUBMITTED
    MessageDispatchStatus.PARTIAL -> PluginMessageStatus.PARTIAL
    MessageDispatchStatus.REJECTED -> PluginMessageStatus.REJECTED
    MessageDispatchStatus.EMPTY -> PluginMessageStatus.EMPTY
}
