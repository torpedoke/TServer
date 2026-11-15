package tserver.plugins.messages

import tserver.api.MessageColor
import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.PluginMessageStatus
import tserver.api.PluginMessageSubmission
import tserver.api.PluginMessages
import tserver.api.Registration
import tserver.api.ResultParticipant
import tserver.api.RoomEvent
import tserver.api.RoomEventListener
import tserver.api.RoomPhase
import tserver.api.RoomResultSource
import tserver.api.RoomReturnFailure
import java.util.logging.Level
import java.util.logging.Logger

/**
 * 普通默认消息插件：只把宿主发布的房间事实渲染成中文文案。
 *
 * - 不判断谁有权限、不推进代次、不触发返厅、不产生积分或排行榜数据。
 * - 公开消息只走 `messages.toRoom`，私人消息只走 `messages.toPlayer`；
 *   收件人始终取自事件里的真实连接，绝不用昵称或槽位猜地址。
 * - 每条消息都携带 `event.scope`，阶段循环回来也不会让旧消息复活。
 * - 一个逻辑消息块只用一个 [tserver.api.RoomMessage]，不另开线程或 sleep。
 */
class RoomMessagesPlugin : Plugin {
    private var subscription: Registration? = null
    private var announcements: Registration? = null

    @Volatile
    private var active = false

    // 已通知过的序号/操作编号；宿主本来就串行发布，这里只做一次性的兜底。
    private val announcedMatches = LinkedHashSet<Long>()
    private val finishedMatches = LinkedHashSet<Long>()
    private val startedReturns = LinkedHashSet<Long>()
    private val completedReturns = LinkedHashSet<Long>()
    private val failedReturns = LinkedHashSet<Long>()

    override fun onEnable(context: PluginContext) {
        // 配置无效时直接抛出：宿主记录后回退，不存在接管返厅却发不出内容的半成品。
        val catalog = MessageCatalog.load(context.dataDirectory, context.logger)
        val logger = context.logger
        val dispatcher = Dispatcher(catalog, context.messages, logger) { active }
        announcedMatches.clear()
        finishedMatches.clear()
        startedReturns.clear()
        completedReturns.clear()
        failedReturns.clear()
        active = true
        try {
            subscription = context.events.subscribe(RoomEventListener { event ->
                if (!active) return@RoomEventListener
                try {
                    handle(event, dispatcher)
                } catch (error: Exception) {
                    logger.log(Level.WARNING, "处理房间事件失败：${event.describe()}", error)
                }
            })
            announcements = context.announcements.claimReturnAnnouncements()
        } catch (error: Throwable) {
            active = false
            subscription?.close()
            subscription = null
            throw error
        }
    }

    override fun onDisable() {
        // 关闭自身注册；宿主停用或启用失败时也会撤销，两条路径都不依赖对方。
        active = false
        announcements?.close()
        announcements = null
        subscription?.close()
        subscription = null
    }

    private fun handle(event: RoomEvent, dispatcher: Dispatcher) {
        when (event) {
            is RoomEvent.PlayerJoined -> joined(event, dispatcher)
            is RoomEvent.PlayerLeft -> left(event, dispatcher)
            is RoomEvent.PlayerWipedOut -> Unit
            is RoomEvent.MatchStarted -> {
                if (!markOnce(announcedMatches, event.number)) return
                dispatcher.room(
                    listOf(TemplateText.MATCH_STARTED),
                    mapOf(MessageVariable.NUMBER to event.number.toString()),
                    event.scope,
                )
            }
            is RoomEvent.MatchFinished -> {
                if (!markOnce(finishedMatches, event.number)) return
                finished(event, dispatcher)
            }
            is RoomEvent.ReturnStarted -> {
                if (!markOnce(startedReturns, event.operationId)) return
                val seconds = event.delaySeconds.coerceAtLeast(0)
                if (seconds == 0) {
                    dispatcher.room(listOf(TemplateText.RETURN_STARTED_IMMEDIATE), emptyMap(), event.scope)
                } else {
                    dispatcher.room(
                        listOf(TemplateText.RETURN_STARTED),
                        mapOf(MessageVariable.SECONDS to seconds.toString()),
                        event.scope,
                    )
                }
            }
            is RoomEvent.ReturnedToLobby -> {
                if (!markOnce(completedReturns, event.operationId)) return
                dispatcher.room(listOf(TemplateText.RETURN_COMPLETED), emptyMap(), event.scope)
            }
            is RoomEvent.ReturnFailed -> {
                if (!markOnce(failedReturns, event.operationId)) return
                dispatcher.room(
                    listOf(TemplateText.RETURN_FAILED),
                    mapOf(MessageVariable.REASON to readableReason(event.reason)),
                    event.scope,
                )
            }
        }
    }

    private fun joined(event: RoomEvent.PlayerJoined, dispatcher: Dispatcher) {
        val values = mapOf(MessageVariable.NAME to singleLine(event.player.name))
        if (event.scope.phase == RoomPhase.LOBBY) {
            // 大厅：本人先收到完整欢迎块，再发送全房绿色入场通知。
            dispatcher.player(
                event.player.target,
                listOf(
                    TemplateText.WELCOME_PERSONAL,
                    TemplateText.WELCOME_RULES,
                    TemplateText.WELCOME_NOTICE,
                    TemplateText.WELCOME_LEADERBOARD,
                ),
                values,
                event.scope,
            )
            dispatcher.room(
                listOf(TemplateText.JOIN_ANNOUNCEMENT),
                values,
                event.scope,
                MessageColor.GREEN,
            )
        } else {
            // 局内接入：本人短提示，可选公开短通知，绝不补发大厅长欢迎。
            dispatcher.player(event.player.target, listOf(TemplateText.MATCH_JOINED), values, event.scope)
            dispatcher.room(listOf(TemplateText.MATCH_JOINED_PUBLIC), values, event.scope)
        }
    }

    private fun left(event: RoomEvent.PlayerLeft, dispatcher: Dispatcher) {
        val template = if (event.scope.phase == RoomPhase.LOBBY) {
            TemplateText.LEFT_LOBBY
        } else {
            TemplateText.LEFT_MATCH
        }
        dispatcher.room(
            listOf(template),
            mapOf(MessageVariable.NAME to singleLine(event.player.name)),
            event.scope,
        )
    }

    private fun finished(event: RoomEvent.MatchFinished, dispatcher: Dispatcher) {
        val noSurvivor = event.winners.isEmpty()
        // 官方公告与标准淘汰规则推断必须显式区分，不能把推断说成官方结果。
        val template = when (event.source) {
            RoomResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT ->
                if (noSurvivor) {
                    TemplateText.MATCH_FINISHED_OFFICIAL_NO_SURVIVOR
                } else {
                    TemplateText.MATCH_FINISHED_OFFICIAL
                }
            RoomResultSource.INFERRED_STANDARD_ELIMINATION ->
                if (noSurvivor) {
                    TemplateText.MATCH_FINISHED_INFERRED_NO_SURVIVOR
                } else {
                    TemplateText.MATCH_FINISHED_INFERRED
                }
        }
        dispatcher.room(
            listOf(template),
            mapOf(
                MessageVariable.WINNERS to participantNames(event.winners),
                MessageVariable.LOSERS to participantNames(event.losers),
            ),
            event.scope,
        )
    }

    private fun participantNames(participants: List<ResultParticipant>): String =
        participants.map { singleLine(it.name) }
            .filter { it.isNotEmpty() }
            .joinToString("、")
            .ifEmpty { "无" }

    /** 同一序号或操作编号只通知一次；集合有界，长时间运行也不会无限增长。 */
    private fun markOnce(seen: MutableSet<Long>, id: Long): Boolean {
        if (!seen.add(id)) return false
        if (seen.size > MAX_REMEMBERED) {
            seen.iterator().apply {
                next()
                remove()
            }
        }
        return true
    }

    /** 昵称与失败原因来自外部，压成单行，避免伪造额外消息帧。 */
    private fun singleLine(text: String): String = WHITESPACE.replace(text, " ").trim()

    /** 类型化事实由文案插件翻译；确认超时不能提示自动重试不确定写入。 */
    private fun readableReason(reason: RoomReturnFailure): String = when (reason) {
        RoomReturnFailure.REJECTED -> "引擎拒绝了本次返厅请求"
        RoomReturnFailure.TIMED_OUT -> "未能在期限内确认返厅，请查看服务端日志"
        RoomReturnFailure.CONTEXT_CHANGED -> "会话或对局上下文已改变，无法确认返厅"
        RoomReturnFailure.EXECUTION_FAILED -> "执行返厅时发生错误，请查看服务端日志"
        RoomReturnFailure.UNKNOWN -> "原因未提供"
    }

    private fun RoomEvent.describe(): String = when (this) {
        is RoomEvent.PlayerJoined -> "玩家加入"
        is RoomEvent.PlayerLeft -> "玩家离开"
        is RoomEvent.PlayerWipedOut -> "单位全灭"
        is RoomEvent.MatchStarted -> "开局"
        is RoomEvent.MatchFinished -> "结果"
        is RoomEvent.ReturnStarted -> "开始返厅"
        is RoomEvent.ReturnedToLobby -> "返厅完成"
        is RoomEvent.ReturnFailed -> "返厅失败"
    }

    /** 发送与报告：只记录用途键、状态和失败原因，不记录私信全文。 */
    private class Dispatcher(
        private val catalog: MessageCatalog,
        private val messages: PluginMessages,
        private val logger: Logger,
        private val isActive: () -> Boolean,
    ) {
        fun room(
            parts: List<TemplateText>,
            values: Map<String, String>,
            scope: MessageScope,
            color: MessageColor = MessageColor.DEFAULT,
        ) {
            if (!isActive()) return
            val text = block(parts, values) ?: return
            submit("全房:${parts.first().key}", messages.toRoom(tserver.api.RoomMessage(text, scope, color)))
        }

        fun player(
            target: MessageTarget,
            parts: List<TemplateText>,
            values: Map<String, String>,
            scope: MessageScope,
            color: MessageColor = MessageColor.DEFAULT,
        ) {
            if (!isActive()) return
            val text = block(parts, values) ?: return
            submit("个人:${parts.first().key}", messages.toPlayer(target, tserver.api.RoomMessage(text, scope, color)))
        }

        /** 多个已启用模板按顺序合成一个消息块；任何一段超限都只丢掉那一段并记录。 */
        private fun block(parts: List<TemplateText>, values: Map<String, String>): String? {
            val enabled = parts.filter(catalog::isEnabled)
            if (enabled.isEmpty()) return null
            val rendered = enabled.mapNotNull { catalog.render(it, values) }
            if (rendered.isEmpty()) return null
            val text = rendered.joinToString("\n")
            val problem = budgetProblem(text)
            if (problem != null) {
                logger.warning(
                    "消息块 ${enabled.joinToString(",") { it.key }} 合成后超出限制（$problem），本条消息不发送。",
                )
                return null
            }
            return text
        }

        private fun submit(label: String, submission: PluginMessageSubmission) {
            when (submission) {
                is PluginMessageSubmission.Rejected ->
                    logger.warning("消息入队被拒绝：$label，原因=${submission.reason}")
                is PluginMessageSubmission.Accepted ->
                    submission.completion.whenComplete { report, error ->
                        if (error != null) {
                            logger.log(Level.WARNING, "消息提交异常：$label", error)
                        } else if (report != null && report.status != PluginMessageStatus.SUBMITTED) {
                            logger.warning("消息提交未完全成功：$label，状态=${report.status}，失败=${report.failure}")
                        }
                    }
            }
        }
    }

    private companion object {
        const val MAX_REMEMBERED = 64
        val WHITESPACE = Regex("\\s+")
    }
}
