package tserver.plugins.extraction.room

import tserver.api.CommandAccess
import tserver.api.CommandActor
import tserver.api.CommandCall
import tserver.api.CommandResponse
import tserver.api.MessageColor
import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.Plugin
import tserver.api.PluginCommand
import tserver.api.PluginCommands
import tserver.api.PluginContext
import tserver.api.PluginMessageSubmission
import tserver.api.PluginMessages
import tserver.api.Registration
import tserver.api.ReplyStatus
import tserver.api.ResultParticipant
import tserver.api.RoomEvent
import tserver.api.RoomEventListener
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.api.TextArgument
import tserver.api.TextArgumentType
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitSnapshot
import tserver.api.gameplay.UnitView
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.AccountView
import tserver.plugins.extraction.shared.AwardResult
import tserver.plugins.extraction.shared.BindResult
import tserver.plugins.extraction.shared.BoundPlayer
import tserver.plugins.extraction.shared.ChargeResult
import tserver.plugins.extraction.shared.ExtractionConfig
import tserver.plugins.extraction.shared.RefundResult
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.logging.Level

/**
 * 搜打撤房间测试插件。
 *
 * 金币和绑定来自同目录的 Web 插件；本 JAR 只处理当前房间真实连接、对局事件和单位 action。
 * 开局扣款、部署 action 与结束奖励均使用稳定 matchKey 幂等，事件重放不会重复记账。
 */
class ExtractionRoomPlugin : Plugin {
    private data class LivePlayer(
        val id: String,
        val name: String,
        val slot: Int,
        val target: MessageTarget,
        val scope: MessageScope,
    )

    private data class RoundDeployment(
        val username: String,
        val coins: Int,
        val status: String,
    )

    @Volatile
    private var active = false
    private var store: AccountStore? = null
    private var config: ExtractionConfig? = null
    private var gameplay: PluginGameplay = PluginGameplay.Unsupported
    private var messages: PluginMessages? = null
    private var logger: java.util.logging.Logger? = null
    private var subscription: Registration? = null
    private val registrations = mutableListOf<Registration>()
    private val players = LinkedHashMap<String, LivePlayer>()
    private val rounds = LinkedHashMap<String, RoundDeployment>()
    private val roundParticipants = LinkedHashMap<String, String>()
    private val settled = LinkedHashSet<String>()

    override fun onEnable(context: PluginContext) {
        val loaded = ExtractionConfig.load(context.dataDirectory, context.logger)
        val accountStore = AccountStore(context.dataDirectory, loaded)
        store = accountStore
        config = loaded
        gameplay = context.gameplay
        logger = context.logger
        try {
            // 先订阅，避免插件启用期间错过已经发生的连接事实；命令随后登记。
            subscription = context.events.subscribe(RoomEventListener(::onEvent))
            messages = context.messages
            active = true
            registerCommands(context.commands, accountStore, loaded)
            context.logger.info(
                "搜打撤房间插件已启用；Deploy=${loaded.deployTypeKey}，Action=${loaded.actionPrefix + "{1..10}"}",
            )
        } catch (error: Throwable) {
            active = false
            subscription?.close()
            subscription = null
            registrations.asReversed().forEach {
                try {
                    it.close()
                } catch (cleanup: Exception) {
                    error.addSuppressed(cleanup)
                }
            }
            registrations.clear()
            throw error
        }
    }

    override fun onDisable() {
        active = false
        subscription?.close()
        subscription = null
        registrations.asReversed().forEach {
            try {
                it.close()
            } catch (error: Exception) {
                logger?.log(Level.WARNING, "搜打撤命令关闭失败", error)
            }
        }
        registrations.clear()
        players.clear()
        rounds.clear()
        roundParticipants.clear()
        settled.clear()
        messages = null
        gameplay = PluginGameplay.Unsupported
        store = null
        config = null
    }

    private fun registerCommands(commands: PluginCommands, store: AccountStore, config: ExtractionConfig) {
        registrations += commands.register(PluginCommand(
            name = "sw bind",
            description = "用网页生成的一次性绑定码关联当前游戏连接",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY),
            aliases = listOf("搜打撤绑定", "搜打撤 绑定"),
            arguments = listOf(TextArgument(
                name = "绑定码",
                purpose = "网页登录后显示的 10 位绑定码",
                example = "ABCD234567",
            )),
            examples = listOf("sw bind ABCD234567"),
        )) { call -> bind(store, call) }

        registrations += commands.register(PluginCommand(
            name = "sw spend",
            description = "设置下一局投入金币；每个金币部署一辆小坦克，最多 ${config.maxSpend}",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY),
            aliases = listOf("搜打撤投入", "搜打撤 投入"),
            arguments = listOf(TextArgument(
                name = "金币",
                type = TextArgumentType.NON_NEGATIVE_INTEGER,
                purpose = "0..${config.maxSpend}，下一局开局时扣除",
                example = "3",
            )),
            examples = listOf("sw spend 3"),
        )) { call -> spend(store, config, call) }

        registrations += commands.register(PluginCommand(
            name = "sw status",
            description = "查看搜打撤账号、金币、投入与本局部署状态",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("搜打撤状态", "搜打撤 状态"),
            examples = listOf("sw status"),
        )) { call -> status(store, config, call) }

        registrations += commands.register(PluginCommand(
            name = "sw unlink",
            description = "解除当前游戏连接与网页账号的绑定",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY),
            aliases = listOf("搜打撤解绑", "搜打撤 解绑"),
            examples = listOf("sw unlink"),
        )) { call -> unlink(store, call) }

        registrations += commands.register(PluginCommand(
            name = "sw grant",
            description = "测试服控制台：给已有账号发放金币",
            access = CommandAccess.CONSOLE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            arguments = listOf(
                TextArgument(name = "用户名", purpose = "网页注册的小写用户名", example = "tester"),
                TextArgument(
                    name = "金币",
                    type = TextArgumentType.NON_NEGATIVE_INTEGER,
                    purpose = "本次发放数量",
                    example = "20",
                ),
            ),
            examples = listOf("sw grant tester 20"),
        )) { call -> grant(store, call) }
    }

    private fun bind(store: AccountStore, call: CommandCall): CommandResponse {
        val actor = call.actor ?: return rejected("绑定只能在游戏内由真实玩家执行。")
        val target = actor.target ?: return rejected("当前连接信息不可用，请重新进入房间后再试。")
        val code = call.argument("绑定码")?.trim().orEmpty()
        if (code.isEmpty()) return rejected("请输入网页显示的绑定码。")
        return when (val result = store.bind(
            code,
            BoundPlayer(target.sessionId, actor.playerId, actor.name, actor.slot),
        )) {
            is BindResult.Bound -> {
                players[actor.playerId] = LivePlayer(
                    actor.playerId, actor.name, actor.slot, target, currentScope(actor),
                )
                accepted("绑定成功：账号 ${result.account.username}，金币 ${result.account.coins}。" +
                    "使用 sw spend <0..${config?.maxSpend ?: 10}> 设置下一局投入。")
            }
            BindResult.ExpiredCode -> rejected("绑定码已过期，请在网页重新生成。")
            BindResult.InvalidCode -> rejected("绑定码无效，或已经被使用。")
        }
    }

    private fun spend(store: AccountStore, config: ExtractionConfig, call: CommandCall): CommandResponse {
        val actor = call.actor ?: return rejected("投入设置只能在游戏内由真实玩家执行。")
        val target = actor.target ?: return rejected("当前连接信息不可用，请重新进入房间后再试。")
        val account = store.accountForPlayer(target.sessionId, actor.playerId)
            ?: return rejected("当前连接尚未绑定账号；请先在网页登录，再运行 sw bind <绑定码>。")
        val coins = call.argument("金币")?.toIntOrNull()
            ?: return rejected("金币数必须是整数。")
        if (coins !in 0..config.maxSpend) return rejected("金币数必须在 0..${config.maxSpend}。")
        val updated = store.setSpend(account.username, coins)
            ?: return rejected("账号已不存在。")
        return success("已将账号 ${updated.username} 的下一局投入设为 ${updated.matchSpend} 金币。")
    }

    private fun status(store: AccountStore, config: ExtractionConfig, call: CommandCall): CommandResponse {
        val actor = call.actor
        if (actor == null) {
            return success("搜打撤测试模式：初始金币=${config.startingCoins}，单局最多投入=${config.maxSpend}， " +
                "每个采矿建筑结算 ${config.mineRewardCoins} 金币。")
        }
        val target = actor.target
        val account = target?.let { store.accountForPlayer(it.sessionId, actor.playerId) }
        if (account == null) {
            return success("尚未绑定账号。网页登录后获取绑定码，再运行 sw bind <绑定码>。")
        }
        val round = rounds[account.username]
        return success(buildString {
            append("账号 ").append(account.username).append("：金币 ").append(account.coins)
            append("，下一局投入 ").append(account.matchSpend).append(" 金币")
            if (round != null) {
                append("；本局投入 ").append(round.coins).append(" 金币（").append(round.status).append("）")
            }
        })
    }

    private fun unlink(store: AccountStore, call: CommandCall): CommandResponse {
        val actor = call.actor ?: return rejected("解绑只能在游戏内由真实玩家执行。")
        val target = actor.target ?: return rejected("当前连接信息不可用。")
        val account = store.accountForPlayer(target.sessionId, actor.playerId)
            ?: return rejected("当前连接没有已绑定账号。")
        store.unlink(account.username)
        players.remove(actor.playerId)
        rounds.remove(account.username)
        roundParticipants.remove(account.username)
        return success("已解除账号 ${account.username} 的绑定。")
    }

    private fun grant(store: AccountStore, call: CommandCall): CommandResponse {
        val username = call.argument("用户名")?.trim().orEmpty()
        val coins = call.argument("金币")?.toLongOrNull()
            ?: return rejected("金币数必须是非负整数。")
        val account = store.grant(username, coins)
            ?: return rejected("找不到账号 $username。")
        return success("已给 ${account.username} 发放 $coins 金币；当前 ${account.coins}。")
    }

    private fun onEvent(event: RoomEvent) {
        if (!active) return
        try {
            when (event) {
                is RoomEvent.PlayerJoined -> {
                    players[event.player.target.playerId] = LivePlayer(
                        event.player.target.playerId,
                        event.player.name,
                        event.player.slot,
                        event.player.target,
                        event.scope,
                    )
                }
                is RoomEvent.PlayerLeft -> players.remove(event.player.target.playerId)
                is RoomEvent.MatchStarted -> matchStarted(event)
                is RoomEvent.MatchFinished -> matchFinished(event)
                else -> Unit
            }
        } catch (error: Exception) {
            logger?.log(Level.WARNING, "搜打撤处理房间事件失败：${event.javaClass.simpleName}", error)
        }
    }

    private fun matchStarted(event: RoomEvent.MatchStarted) {
        val store = store ?: return
        val config = config ?: return
        val matchKey = matchKey(event.scope, event.number)
        val members = event.players.associateBy { it.target.playerId }
        rounds.clear()
        roundParticipants.clear()
        store.boundAccounts(event.scope.sessionId).forEach { account ->
            val binding = account.boundPlayer ?: return@forEach
            val member = members[binding.playerId]
                ?: run {
                    logger?.warning(
                        "搜打撤跳过未出现在开局名单中的账号：${account.username} player=${binding.playerId}",
                    )
                    return@forEach
                }
            val participantId = member.participantId
            if (participantId.isNullOrBlank()) {
                logger?.warning("搜打撤跳过缺少参赛身份的账号：${account.username} player=${binding.playerId}")
                return@forEach
            }
            roundParticipants[account.username] = participantId
            val target = member.target
            if (account.matchSpend <= 0) {
                rounds[account.username] = RoundDeployment(account.username, 0, "未投入")
                return@forEach
            }
            when (val charge = store.charge(account.username, matchKey, account.matchSpend)) {
                is ChargeResult.Insufficient -> {
                    rounds[account.username] = RoundDeployment(account.username, 0, "金币不足，按 0 投入")
                    direct(target, event.scope,
                        "搜打撤：金币不足（余额 ${charge.account.coins}，需要 ${account.matchSpend}），本局按 0 投入开战。",
                        MessageColor.RED)
                }
                is ChargeResult.AlreadyCharged, is ChargeResult.AlreadyRefunded -> Unit
                ChargeResult.Missing -> Unit
                is ChargeResult.Charged ->
                    deploy(event.scope, target, member.slot, charge.account, charge.amount, matchKey)
            }
        }
    }

    private fun deploy(
        scope: MessageScope,
        target: MessageTarget,
        slot: Int,
        account: AccountView,
        coins: Int,
        matchKey: String,
    ) {
        val store = store ?: return
        val config = config ?: return
        val binding = account.boundPlayer ?: run {
            refund(store, account.username, matchKey, null, scope, "账号绑定失效")
            return
        }
        // 槽位以开局名单快照为准：绑定可能发生在大厅占位阶段，玩家随后换位会让旧槽位失效。
        val snapshot = when (val result = gameplay.readUnits(UnitQuery(
            ownerSlot = slot,
            typeKey = config.deployTypeKey,
            actions = true,
            limit = 64,
        ))) {
            is UnitQueryResult.Available -> result.snapshot
            is UnitQueryResult.Rejected -> {
                refund(store, account.username, matchKey, target, scope,
                    "无法读取部署单位（${failureText(result.reason)}），本局按 0 投入")
                return
            }
        }
        val trigger = snapshot.units.firstOrNull {
            !it.dead && it.ownerSlot == slot && it.typeKey == config.deployTypeKey
        }
        if (trigger == null) {
            refund(store, account.username, matchKey, target, scope,
                "未找到 ${config.deployTypeKey} 部署单位，本局按 0 投入")
            return
        }
        val actionId = config.actionPrefix + coins
        if (actionId !in trigger.actionIds.orEmpty()) {
            refund(store, account.username, matchKey, target, scope,
                "部署 action ${actionId} 不在白名单或当前不可用，本局按 0 投入")
            return
        }
        val operationId = operationId(scope, matchKey, binding.playerId, coins)
        when (val submission = gameplay.submit(operationId, trigger.ref, actionId)) {
            is UnitActionSubmission.Queued -> {
                rounds[account.username] = RoundDeployment(account.username, coins, "已部署")
                direct(target, scope,
                    "搜打撤：本局投入 $coins 金币，已请求部署 $coins 辆小坦克（目标 tick ${submission.targetTick}）。",
                    MessageColor.GREEN)
            }
            is UnitActionSubmission.Rejected -> {
                refund(store, account.username, matchKey, target, scope,
                    "部署提交被拒绝（${failureText(submission.reason)}），本局按 0 投入")
            }
            is UnitActionSubmission.Unknown -> {
                rounds[account.username] = RoundDeployment(account.username, coins, "部署结果未知")
                direct(target, scope,
                    "搜打撤：部署结果未知（operationId=$operationId）。金币已保留扣除，禁止自动重试；请联系管理员核对。",
                    MessageColor.YELLOW)
            }
        }
    }

    private fun refund(
        store: AccountStore,
        username: String,
        matchKey: String,
        target: MessageTarget?,
        scope: MessageScope,
        message: String,
    ) {
        val result = store.refund(username, matchKey)
        val suffix = when (result) {
            is RefundResult.Refunded -> "，已退回 ${result.amount} 金币"
            is RefundResult.NotRefundable -> ""
        }
        rounds[username] = RoundDeployment(username, 0, "部署失败，按 0 投入")
        target?.let { direct(it, scope, "搜打撤：$message$suffix。", MessageColor.RED) }
    }

    private fun matchFinished(event: RoomEvent.MatchFinished) {
        val store = store ?: return
        val config = config ?: return
        val key = "finished:${matchKey(event.scope, event.number)}"
        if (!settled.add(key)) return

        val snapshot = when (val result = gameplay.readUnits(UnitQuery(limit = UnitQuery.MAX_LIMIT))) {
            is UnitQueryResult.Available -> result.snapshot
            is UnitQueryResult.Rejected -> {
                room(event.scope, "搜打撤：无法读取矿井归属（${failureText(result.reason)}），本局未发放金币。", MessageColor.RED)
                return
            }
        }
        val counts = countMines(snapshot.units, config.extractorTypes)
        val participants = (event.winners + event.losers).distinctBy { it.participantId }
        val report = mutableListOf<String>()
        participants.forEach { participant ->
            val account = accountForParticipant(store, event.scope.sessionId, participant) ?: return@forEach
            val mineCount = counts[participant.slot] ?: 0
            val reward = mineCount.toLong() * config.mineRewardCoins
            when (val result = store.award(account.username, matchKey(event.scope, event.number), reward)) {
                is AwardResult.Awarded -> {
                    report += "${participant.name}：占据 $mineCount 个矿井，获得 $reward 金币（余额 ${result.account.coins}）"
                }
                is AwardResult.AlreadySettled -> Unit
                AwardResult.Missing -> Unit
            }
        }
        room(
            event.scope,
            if (report.isEmpty()) "搜打撤：本局没有已绑定账号的玩家参与结算。"
            else "搜打撤结算：\n" + report.joinToString("\n"),
            MessageColor.CYAN,
        )
        roundParticipants.clear()
        rounds.clear()
    }

    private fun countMines(units: List<UnitView>, extractorTypes: Set<String>): Map<Int, Int> {
        val counts = LinkedHashMap<Int, Int>()
        units.asSequence()
            .filter { !it.dead && it.ownerSlot != null && it.typeKey in extractorTypes }
            .forEach { unit -> counts[unit.ownerSlot!!] = (counts[unit.ownerSlot!!] ?: 0) + 1 }
        return counts
    }

    private fun accountForParticipant(store: AccountStore, sessionId: String, participant: ResultParticipant): AccountView? {
        val username = roundParticipants.entries.firstOrNull { it.value == participant.participantId }?.key
            ?: return null
        return store.boundAccounts(sessionId).firstOrNull { it.username == username }
    }

    private fun currentScope(actor: CommandActor): MessageScope {
        // 命令来源 scope 由宿主守卫校验；这里只保留定向消息所需的会话与玩家连接事实。
        val target = actor.target
        return MessageScope(
            sessionId = target?.sessionId.orEmpty(),
            instanceId = target?.instanceId.orEmpty(),
            generation = 0,
            phase = RoomPhase.LOBBY,
        )
    }

    private fun direct(target: MessageTarget, scope: MessageScope, text: String, color: MessageColor) {
        val sender = messages ?: return
        when (val result = sender.toPlayer(target, RoomMessage(safeText(text), scope, color))) {
            is PluginMessageSubmission.Rejected ->
                logger?.warning("搜打撤私信被拒绝：${result.reason}")
            is PluginMessageSubmission.Accepted -> Unit
        }
    }

    private fun room(scope: MessageScope, text: String, color: MessageColor) {
        val sender = messages ?: return
        when (val result = sender.toRoom(RoomMessage(safeText(text), scope, color))) {
            is PluginMessageSubmission.Rejected ->
                logger?.warning("搜打撤房间消息被拒绝：${result.reason}")
            is PluginMessageSubmission.Accepted -> Unit
        }
    }

    private fun safeText(text: String): String =
        text.replace(Regex("[\\r\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]"), " ").take(1_800)

    private fun matchKey(scope: MessageScope, number: Long): String =
        "sw:${scope.sessionId}:${scope.generation}:$number"

    private fun operationId(scope: MessageScope, matchKey: String, playerId: String, coins: Int): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$matchKey\u0000$playerId\u0000$coins".toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return "sw-${scope.generation}-$digest"
    }

    private fun failureText(reason: UnitGameplayFailure): String = when (reason) {
        UnitGameplayFailure.UNSUPPORTED -> "宿主未启用单位能力"
        UnitGameplayFailure.NOT_READY -> "引擎尚未进入对局"
        UnitGameplayFailure.STALE_CONTEXT -> "对局上下文已过期"
        UnitGameplayFailure.INVALID_ARGUMENT -> "参数无效"
        UnitGameplayFailure.NOT_FOUND -> "目标单位不存在"
        UnitGameplayFailure.ACTION_UNAVAILABLE -> "MOD 动作不可用"
        UnitGameplayFailure.LIMIT_EXCEEDED -> "单位数量超过查询上限"
        UnitGameplayFailure.ENGINE_FAILURE -> "引擎处理失败"
        UnitGameplayFailure.OWNER_CLOSED -> "插件租约已关闭"
        UnitGameplayFailure.WRONG_THREAD -> "错误线程"
        UnitGameplayFailure.DUPLICATE_OPERATION -> "operationId 重复"
        UnitGameplayFailure.LEDGER_FULL -> "写入账本已满"
        UnitGameplayFailure.NOT_AUTHORIZED -> "宿主未授权该动作"
        UnitGameplayFailure.BUDGET_EXCEEDED -> "查询预算超限"
        UnitGameplayFailure.RATE_LIMITED -> "查询过于频繁"
    }

    private fun success(text: String) = CommandResponse(ReplyStatus.SUCCESS, text)
    private fun accepted(text: String) = CommandResponse(ReplyStatus.ACCEPTED, text)
    private fun rejected(text: String) = CommandResponse(ReplyStatus.REJECTED, text)
}
