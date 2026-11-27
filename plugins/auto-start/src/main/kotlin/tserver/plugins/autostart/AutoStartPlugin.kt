package tserver.plugins.autostart

import tserver.api.*

/** 人满策略属于普通官方插件；采样、租约、线程和开局执行仍由宿主约束。 */
class AutoStartPlugin(private val clock: () -> Long = System::nanoTime) : Plugin {
    private val registrations = mutableListOf<Registration>()
    private var enabled = false
    private var active = false
    private var config = AutoStartConfiguration()
    private var latest: AutomationSnapshot? = null
    private var scope: MessageScope? = null
    private var roster: List<String>? = null
    private var suppressed: List<String>? = null
    private var deadline: Long? = null
    private var announced: Int? = null

    override fun onEnable(context: PluginContext) {
        config = AutoStartConfiguration.load(context.dataDirectory)
        enabled = config.enabled
        active = true
        reset()
        try {
            registrations += context.commands.register(PluginCommand(
                name = "autostart", description = "人满自动开：查看、启停或取消本轮倒计时",
                access = CommandAccess.ROOM_CONTROLLER, phases = setOf(RoomPhase.LOBBY),
                arguments = listOf(TextArgument("操作", choices = setOf("status", "on", "off", "cancel"),
                    optional = true, defaultValue = "status")),
                examples = listOf("autostart", "autostart on", "autostart cancel"),
            ), PluginCommandHandler { call ->
                when (call.argument("操作") ?: "status") {
                    "on" -> { enabled = true; suppressed = null }
                    "off" -> {
                        enabled = false
                        cancel(context, latest?.scope, "人满自动开已关闭，倒计时取消。")
                    }
                    "cancel" -> {
                        suppressed = latest?.let(::eligible)
                        cancel(context, latest?.scope, "房主已取消本轮自动开局。")
                    }
                }
                CommandResponse(ReplyStatus.SUCCESS, status())
            })
            registrations += context.roomAutomation.subscribe(RoomAutomationListener { snapshot -> observe(context, snapshot) })
        } catch (error: Throwable) {
            onDisable()
            throw error
        }
        context.logger.info("人满自动开：${if (enabled) "启用" else "关闭"}，${config.players} 人，倒计时 ${config.countdownSeconds} 秒")
    }

    override fun onDisable() {
        active = false
        registrations.asReversed().forEach { it.close() }
        registrations.clear()
        reset()
    }

    private fun reset() {
        latest = null
        scope = null
        roster = null
        suppressed = null
        deadline = null
        announced = null
    }

    private fun eligible(snapshot: AutomationSnapshot): List<String> = snapshot.players
        .filter { it.connected && it.remoteHuman && it.ai == false && it.spectator == false && it.slot >= 0 }
        .map { it.id }.distinct().sorted()

    private fun status(): String {
        val count = latest?.let(::eligible)?.size ?: 0
        val syncing = latest?.syncPending ?: 0
        val state = when {
            !enabled -> "关闭"
            syncing > 0 -> "等待模组同步占位释放或完成注册（$syncing 条）"
            suppressed != null -> "本轮已暂停，等待参战名单变化或 autostart on"
            deadline != null -> "倒计时中"
            else -> "等待人数"
        }
        return "人满自动开：$state；真人参战 $count/${config.players}；倒计时 ${config.countdownSeconds} 秒。"
    }

    private fun observe(context: PluginContext, snapshot: AutomationSnapshot) {
        if (!active) return
        latest = snapshot
        val receipts = context.roomAutomation.drainExecutions()
        if (receipts.droppedThroughSequence != null)
            context.logger.warning("自动开局回执有缺口，不能据空回执判断执行成功")
        receipts.results.filter { it.kind == AutomationOperationKind.START &&
            it.state in setOf(AutomationExecutionState.REJECTED, AutomationExecutionState.UNKNOWN) }.forEach {
            context.logger.warning("自动开局执行结果：state=${it.state} code=${it.code} sequence=${it.sequence}")
            if (it.scope == snapshot.scope) say(context, snapshot.scope,
                "自动开局未确认成功（${it.code}），请房主检查后使用 autostart on；不会自动重试。")
        }
        if (scope != snapshot.scope) {
            scope = snapshot.scope
            roster = null
            suppressed = null
            deadline = null
            announced = null
        }
        if (!enabled || snapshot.scope.phase != RoomPhase.LOBBY) return
        if (snapshot.syncPending > 0) {
            // 同步开始会使此前的倒计时和失败压制失效；归零后同一真人名单也重新完整计时。
            suppressed = null
            cancel(context, snapshot.scope, "房间仍有 ${snapshot.syncPending} 条模组同步占位，自动开局倒计时取消。")
            return
        }
        val players = eligible(snapshot)
        if (players.size < config.players) {
            suppressed = null
            roster = null
            cancel(context, snapshot.scope, "参战人数不足（${players.size}/${config.players}），自动开局倒计时取消。")
            return
        }
        if (suppressed == players) return
        suppressed = null
        if (roster != players) {
            if (deadline != null) cancel(context, snapshot.scope, "参战名单变化，重新计算自动开局倒计时。")
            roster = players
            deadline = clock() + config.countdownSeconds * NANOS_PER_SECOND
            announced = config.countdownSeconds
            say(context, snapshot.scope, "参战人数已达标（${players.size}/${config.players}），${config.countdownSeconds} 秒后自动开局。")
        }
        val remainingNanos = deadline!! - clock()
        if (remainingNanos > 0) {
            val seconds = ((remainingNanos + NANOS_PER_SECOND - 1) / NANOS_PER_SECOND).toInt()
            if (seconds != announced && (seconds == 5 || seconds in 1..3)) {
                announced = seconds
                say(context, snapshot.scope, "自动开局倒计时：$seconds 秒。")
            }
            return
        }
        // 本名单只尝试一次；拒绝/结果不明确时不循环重发开局。
        deadline = null
        roster = null
        suppressed = players
        val result = context.roomAutomation.requestStart(snapshot)
        if (result == RoomStartResult.ACCEPTED) {
            context.logger.info("人满自动开已提交，等待实际对局阶段确认。")
        } else {
            context.logger.warning("人满自动开未提交：$result")
            say(context, snapshot.scope, "自动开局未成功提交（$result），请房主检查房间后使用 autostart on 重试。")
        }
    }

    private fun cancel(context: PluginContext, scope: MessageScope?, text: String) {
        val wasCounting = deadline != null
        deadline = null
        roster = null
        announced = null
        if (wasCounting && scope != null) say(context, scope, text)
    }

    private fun say(context: PluginContext, scope: MessageScope, text: String) {
        when (val result = context.messages.toRoom(RoomMessage(text, scope, MessageColor.YELLOW))) {
            is PluginMessageSubmission.Rejected -> context.logger.warning("自动开局提示入队失败：${result.reason}")
            is PluginMessageSubmission.Accepted -> Unit
        }
    }

    private companion object { const val NANOS_PER_SECOND = 1_000_000_000L }
}
