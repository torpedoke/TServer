package tserver.plugins.extraction.room

import tserver.api.CommandAccess
import tserver.api.CommandActor
import tserver.api.CommandCall
import tserver.api.CommandResponse
import tserver.api.AutomationSnapshot
import tserver.api.MessageColor
import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.Plugin
import tserver.api.PluginCommand
import tserver.api.PluginCommands
import tserver.api.PluginContext
import tserver.api.PluginMessageSubmission
import tserver.api.PluginMessages
import tserver.api.PluginRoomAutomation
import tserver.api.Registration
import tserver.api.ReplyStatus
import tserver.api.ResultParticipant
import tserver.api.RoomEvent
import tserver.api.RoomEventListener
import tserver.api.RoomMember
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.api.RoomReturnFailure
import tserver.api.RoomReturnResult
import tserver.api.RoomAutomationListener
import tserver.api.TextArgument
import tserver.api.TextArgumentType
import tserver.api.io.CallbackTargetResult
import tserver.api.io.PluginIo
import tserver.api.schedule.PluginScheduler
import tserver.api.schedule.ScheduleSubmission
import tserver.api.schedule.ScheduledCallback
import tserver.api.schedule.ScheduledTaskState
import tserver.api.schedule.ScheduledTicket
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.PluginUnitOperations
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitCountQuery
import tserver.api.gameplay.UnitCountResult
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitSpawnSubmission
import tserver.api.gameplay.UnitView
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.AccountLedgerFullException
import tserver.plugins.extraction.shared.AccountView
import tserver.plugins.extraction.shared.MatchOutcomeResult
import tserver.plugins.extraction.shared.BindResult
import tserver.plugins.extraction.shared.BoundPlayer
import tserver.plugins.extraction.shared.ChargeResult
import tserver.plugins.extraction.shared.ExtractionConfig
import tserver.plugins.extraction.shared.LoginResult
import tserver.plugins.extraction.shared.PromoteResult
import tserver.plugins.extraction.shared.RefundResult
import tserver.plugins.extraction.shared.RegisterResult
import tserver.plugins.extraction.shared.SettleResult
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.logging.Level
import java.time.Instant

/**
 * 搜打撤房间测试插件。
 *
 * 铁锈战争没有固定等待房，一局可能最后几个人进服 10 秒内就开，所以**进服不拦注册**：
 * 服务器按客户端指纹（packet 110 的 networkClientId）认人，进服即建档、随时能打。
 * 指纹只是标识不是凭据，因此密码只负责两件事——把「待结算」入账、以及晋级；
 * 收入一律先进待结算，登录后才变成可花的资金。
 *
 * 开局扣款、部署 action 与结束奖励均使用稳定 matchKey 幂等，事件重放不会重复记账。
 */
class ExtractionRoomPlugin : Plugin {
    private class LivePlayer(
        val id: String,
        var name: String,
        var slot: Int,
        var target: MessageTarget,
        var scope: MessageScope,
        var uuid: String?,
        var username: String?,
        var authenticated: Boolean,
    )

    private class Attempts(var failures: Int = 0, var blockedUntil: Long = 0)

    private data class RoundDeployment(
        val username: String,
        val coins: Int,
        val status: String,
    )

    /** 本局参赛账号：开局名册快照，结算时把参与者映射回账号。 */
    private data class RoundMember(
        val username: String,
        val participantId: String?,
        val slot: Int,
        val name: String,
    )

    /**
     * 一局的时间线。
     *
     * 计时用墙钟（玩家感受到的时间）；结算只由 MatchFinished 或倒计时触发，
     * 不再采样单位存活状态。
     */
    private class MatchClock(
        val scope: MessageScope,
        val matchKey: String,
        val startedAt: Long,
        /** 0 表示不限时。 */
        val durationMillis: Long,
    ) {
        /** 已播报过的剩余毫秒标记，保证每个播报点只播一次。 */
        val announced = HashSet<Long>()
        var lastCountdown: Int = Int.MAX_VALUE
        var settled: Boolean = false
    }

    private data class PendingSettlement(
        val scope: MessageScope,
        val record: SettlementJournal.Record,
        val zeroLoserMines: Boolean,
        val headline: String,
        val prepared: Boolean = false,
    )

    @Volatile
    private var active = false
    private var store: AccountStore? = null
    private var settlementJournal: SettlementJournal? = null
    private var config: ExtractionConfig? = null
    private var gameplay: PluginGameplay = PluginGameplay.Unsupported
    private var unitOperations: PluginUnitOperations = PluginUnitOperations.Unsupported
    private var scheduler: PluginScheduler = PluginScheduler.Unsupported
    private var io: PluginIo = PluginIo.Unsupported
    private var messages: PluginMessages? = null
    private var logger: java.util.logging.Logger? = null
    private var subscription: Registration? = null
    private var automationSubscription: Registration? = null
    private var roomAutomation: PluginRoomAutomation? = null
    private var pendingReturnScope: MessageScope? = null
    private var pendingReturnAttempts = 0
    private var pendingReturnNotBeforeNanos = 0L
    private var awaitingReturnScope: MessageScope? = null
    private var returnOperationId: Long? = null
    private val registrations = mutableListOf<Registration>()
    private val players = LinkedHashMap<String, LivePlayer>()
    private val rounds = LinkedHashMap<String, RoundDeployment>()
    private val roundMembers = LinkedHashMap<String, RoundMember>()
    private var clock: MatchClock? = null
    private var timerTicket: ScheduledTicket? = null
    private var timerRetryNotBeforeNanos = 0L
    private var timerRetryAttempts = 0
    private val settled = LinkedHashSet<String>()
    private val loginAttempts = LinkedHashMap<String, Attempts>()
    private val authenticated = LinkedHashSet<String>()
    private var pendingSettlement: PendingSettlement? = null
    private var pendingSettlementNotBeforeNanos = 0L
    private var pendingSettlementAttempts = 0

    /** 对局计时用的单调时钟；测试可替换成受控时间源。 */
    internal var timeSource: () -> Long = System::nanoTime
    internal var settlementJournalFactory: (java.nio.file.Path) -> SettlementJournal = ::SettlementJournal

    override fun onEnable(context: PluginContext) {
        val loaded = ExtractionConfig.load(context.dataDirectory, context.logger)
        val accountStore = AccountStore(context.dataDirectory, loaded)
        store = accountStore
        config = loaded
        gameplay = context.gameplay
        unitOperations = context.unitOperations
        scheduler = context.scheduler
        io = context.io
        logger = context.logger
        try {
            val journal = settlementJournalFactory(context.dataDirectory.resolve("settlement-journal"))
            settlementJournal = journal
            recoverSettlements(journal, accountStore)
            // 先订阅，避免插件启用期间错过已经发生的连接事实；命令随后登记。
            subscription = context.events.subscribe(RoomEventListener(::onEvent))
            messages = context.messages
            active = true
            // 宿主房间循环每轮广播一次快照；借它当对局计时与读秒的时钟，不自己起线程。
            val automation = context.roomAutomation
            roomAutomation = automation
            automationSubscription = automation.subscribe(RoomAutomationListener(::onRoomTick))
            registerCommands(context.commands, accountStore, loaded)
            context.logger.info(
                "搜打撤房间插件已启用；Deploy=${loaded.deployTypeKey}，Action=${loaded.actionPrefix + "{1..10}"}，" +
                    "军衔档位=" + loaded.ranks.joinToString("/") { "${it.name}:${it.capacity}(${it.wins}胜)" } +
                    "；对局时长=${loaded.matchMinutes} 分钟，读秒=${loaded.countdownSeconds} 秒",
            )
        } catch (error: Throwable) {
            active = false
            timerTicket?.close()
            timerTicket = null
            automationSubscription?.close()
            automationSubscription = null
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
        pendingSettlement?.takeUnless { it.prepared }?.let { pending ->
            try {
                settlementJournal?.put(pending.record)
            } catch (error: Exception) {
                logger?.log(Level.SEVERE, "搜打撤：停用时仍无法保存终局记录：${pending.record.key}", error)
            }
        }
        pendingSettlement = null
        pendingSettlementNotBeforeNanos = 0L
        pendingSettlementAttempts = 0
        timerTicket?.close()
        timerTicket = null
        automationSubscription?.close()
        automationSubscription = null
        roomAutomation = null
        pendingReturnScope = null
        pendingReturnAttempts = 0
        pendingReturnNotBeforeNanos = 0L
        awaitingReturnScope = null
        returnOperationId = null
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
        roundMembers.clear()
        clock = null
        settled.clear()
        loginAttempts.clear()
        authenticated.clear()
        messages = null
        gameplay = PluginGameplay.Unsupported
        unitOperations = PluginUnitOperations.Unsupported
        scheduler = PluginScheduler.Unsupported
        io = PluginIo.Unsupported
        store = null
        settlementJournal = null
        config = null
    }

    private fun registerCommands(commands: PluginCommands, store: AccountStore, config: ExtractionConfig) {
        registrations += commands.register(PluginCommand(
            name = "register",
            description = "设置搜打撤密码（≥6 位，不限制上限）：解锁待结算入账与晋级",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("注册", "搜打撤注册", "sw register", "sw 注册"),
            arguments = listOf(TextArgument(
                name = "密码",
                purpose = "6 位以上、不含空格；换机后凭它取回账号",
                example = "abc123",
            )),
            examples = listOf(".register abc123"),
        )) { call -> register(store, call) }

        registrations += commands.register(PluginCommand(
            name = "login",
            description = "验证密码：结算待结算入账，并在胜场足够时晋级",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("登录", "搜打撤登录", "sw login", "sw 登录"),
            arguments = listOf(TextArgument(
                name = "密码",
                purpose = "注册时设置的密码",
                example = "abc123",
            )),
            examples = listOf(".login abc123"),
        )) { call -> login(store, call) }

        registrations += commands.register(PluginCommand(
            name = "logout",
            description = "退出当前连接的搜打撤登录状态",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("登出", "退出登录", "搜打撤登出", "sw logout", "sw 登出"),
            examples = listOf(".logout"),
        )) { call -> logout(call) }

        registrations += commands.register(PluginCommand(
            name = "spend",
            description = "设置下一局投入金币；每个金币部署一辆小坦克，最多 ${config.maxSpend}",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY),
            aliases = listOf("投入", "搜打撤投入", "sw spend", "sw 投入"),
            arguments = listOf(TextArgument(
                name = "金币",
                type = TextArgumentType.NON_NEGATIVE_INTEGER,
                purpose = "0..${config.maxSpend}，下一局开局时从资金扣除",
                example = "3",
            )),
            examples = listOf(".spend 3"),
        )) { call -> spend(store, config, call) }

        registrations += commands.register(PluginCommand(
            // 不能叫 status：宿主核心已经注册了 `.status`（房间阶段/人数/tick），
            // 命令表按前缀判重，同名会让整个插件启用失败。
            name = "info",
            description = "查看军衔、胜场进度、资金、待结算与本局部署状态（同进服时私发的那份）",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("信息", "钱包", "搜打撤状态", "sw status", "sw 状态"),
            examples = listOf(".info"),
        )) { call -> status(store, config, call) }

        registrations += commands.register(PluginCommand(
            name = "collect",
            description = "登录后把待结算汇总入账（.login 已经会自动结算）",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("结算", "搜打撤结算", "sw collect"),
            examples = listOf(".collect"),
        )) { call -> collect(store, call) }

        registrations += commands.register(PluginCommand(
            name = "bind",
            description = "换机后可用一次性绑定码把当前游戏连接指向已有账号",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY),
            aliases = listOf("绑定", "搜打撤绑定", "sw bind", "sw 绑定"),
            arguments = listOf(TextArgument(
                name = "绑定码",
                purpose = "网页登录后显示的 10 位绑定码",
                example = "ABCD234567",
            )),
            examples = listOf(".bind ABCD234567"),
        )) { call -> bind(store, call) }

        registrations += commands.register(PluginCommand(
            name = "unlink",
            description = "解除当前游戏连接与已有账号的绑定",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY),
            aliases = listOf("解绑", "搜打撤解绑", "sw unlink", "sw 解绑"),
            examples = listOf(".unlink"),
        )) { call -> unlink(store, call) }

        registrations += commands.register(PluginCommand(
            name = "grant",
            description = "测试服控制台：给已有账号发放金币",
            access = CommandAccess.CONSOLE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            arguments = listOf(
                TextArgument(name = "用户名", purpose = "账号别名，.status 里可见", example = "tester"),
                TextArgument(
                    name = "金币",
                    type = TextArgumentType.NON_NEGATIVE_INTEGER,
                    purpose = "本次发放数量",
                    example = "20",
                ),
            ),
            examples = listOf("grant tester 20"),
        )) { call -> grant(store, call) }

        registrations += commands.register(PluginCommand(
            name = "rank",
            description = "测试服控制台：设置账号军衔（余额容量随之变化）",
            access = CommandAccess.CONSOLE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            arguments = listOf(
                TextArgument(name = "用户名", purpose = "账号别名", example = "tester"),
                TextArgument(
                    name = "军衔",
                    purpose = "可选：" + config.ranks.joinToString("、") { it.name },
                    example = "队长",
                ),
            ),
            examples = listOf("rank tester 队长"),
        )) { call -> rank(store, call) }

        registrations += commands.register(PluginCommand(
            name = "sw-export-tsw3",
            description = "控制台：导出可由主线 TSW3 插件读取的回滚快照，不覆盖当前账号文件",
            access = CommandAccess.CONSOLE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            examples = listOf("sw-export-tsw3"),
        )) {
            try {
                val path = store.exportTsw3Snapshot()
                success("已导出 TSW3 回滚快照：$path。回滚后会丢失网页登录有效期和较旧的账本键，请先停服并备份当前文件。")
            } catch (error: Exception) {
                logger?.log(Level.SEVERE, "搜打撤：导出 TSW3 回滚快照失败", error)
                rejected("导出失败：${error.message ?: error.javaClass.simpleName}")
            }
        }

        registrations += commands.register(PluginCommand(
            name = "settlement-status",
            description = "控制台：查看终局记录状态与待恢复的 matchKey",
            access = CommandAccess.CONSOLE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            examples = listOf("settlement-status"),
        )) { settlementStatus() }

        registrations += commands.register(PluginCommand(
            name = "settlement-retry",
            description = "控制台：按 matchKey 重试 PREPARED 终局结算",
            access = CommandAccess.CONSOLE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            arguments = listOf(TextArgument(
                name = "matchKey",
                purpose = "settlement-status 中显示的待恢复键",
                example = "sw:session:1:7",
            )),
            examples = listOf("settlement-retry sw:session:1:7"),
        )) { call -> settlementRetry(store, call) }
    }

    private fun register(store: AccountStore, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("注册只能在游戏内由真实玩家执行。")
        val uuid = player.uuid
            ?: return rejected("服务器没有收到你的客户端身份，暂时不能设置密码；请更换客户端或稍后重试。")
        if (checkConflict(uuid, player.id)) {
            return rejected("检测到同一客户端身份同时在线，请关闭另一个客户端后重新进入房间。")
        }
        val password = call.argument("密码")?.trim().orEmpty()
        if (password.isEmpty()) return rejected("请输入密码：.register <密码>")
        return when (val result = store.register(uuid, player.name, password)) {
            is RegisterResult.Created -> {
                player.authenticated = true
                player.username = result.account.username
                authenticated += result.account.username
                val settle = store.settle(result.account.username)
                accepted(buildString {
                    append("已设置密码：账号 ").append(result.account.username)
                    append("（").append(result.account.rank).append("，容量 ").append(result.account.capacity).append("）")
                    appendSettle(settle)
                    append("。下次进服用 .login <密码> 登录。")
                })
            }
            RegisterResult.AlreadyExists -> rejected("该客户端已设置过密码，请使用 .login <密码> 登录。")
            RegisterResult.Full -> rejected("测试服账号数量已达上限。")
            is RegisterResult.Invalid -> rejected(result.message)
        }
    }

    private fun login(store: AccountStore, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("登录只能在游戏内由真实玩家执行。")
        val uuid = player.uuid
            ?: return rejected("服务器没有收到你的客户端身份，无法登录。")
        if (checkConflict(uuid, player.id)) {
            return rejected("检测到同一客户端身份同时在线，请关闭另一个客户端后重新进入房间。")
        }
        val password = call.argument("密码")?.trim().orEmpty()
        if (password.isEmpty()) return rejected("请输入密码：.login <密码>")
        val attempts = loginAttempts.getOrPut(uuid) { Attempts() }
        val now = System.nanoTime()
        if (now < attempts.blockedUntil) {
            val seconds = TimeUnit.NANOSECONDS.toSeconds(attempts.blockedUntil - now) + 1
            return rejected("密码错误次数过多，请 $seconds 秒后再试。")
        }
        return when (val result = store.login(uuid, password)) {
            is LoginResult.Success -> {
                loginAttempts.remove(uuid)
                player.authenticated = true
                player.username = result.account.username
                authenticated += result.account.username
                val settle = store.settle(result.account.username)
                accepted(buildString {
                    append("验证通过：").append(result.account.rank).append(' ').append(result.account.displayName)
                    appendSettle(settle)
                })
            }
            LoginResult.Invalid -> {
                attempts.failures += 1
                if (attempts.failures >= MAX_LOGIN_FAILURES) {
                    attempts.failures = 0
                    attempts.blockedUntil = now + TimeUnit.SECONDS.toNanos(LOGIN_BLOCK_SECONDS)
                }
                rejected("登录失败：密码错误，或该客户端还没有设置密码（先用 .register）。")
            }
        }
    }

    private fun logout(call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("登出只能在游戏内由真实玩家执行。")
        val username = player.username
        player.authenticated = false
        if (username != null) {
            authenticated.remove(username)
            // 网页登录同样是登录态，登出必须一并失效，否则会出现「已登出却仍是已登录」。
            store?.clearWebLogin(username)
        }
        return success("已退出登录。资金与待结算都会保留，下次 .login 再入账。")
    }

    private fun collect(store: AccountStore, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("结算只能在游戏内由真实玩家执行。")
        val account = currentAccount(store, player) ?: return rejected("当前连接还没有账号。")
        if (!player.authenticated) return rejected("请先 .login <密码> 验证后再结算入账。")
        return when (val result = store.settle(account.username)) {
            is SettleResult.Settled -> success(buildString {
                append("结算完成")
                appendSettle(result)
            })
            SettleResult.Missing -> rejected("账号已不存在。")
        }
    }

    private fun bind(store: AccountStore, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("绑定只能在游戏内由真实玩家执行。")
        val target = player.target
        val code = call.argument("绑定码")?.trim().orEmpty()
        if (code.isEmpty()) return rejected("请输入网页显示的绑定码。")
        return when (val result = store.bind(
            code,
            BoundPlayer(target.sessionId, player.id, player.name, player.slot),
        )) {
            is BindResult.Bound -> {
                player.username = result.account.username
                player.authenticated = true
                authenticated += result.account.username
                accepted("绑定成功：账号 ${result.account.username}（${result.account.rank}），" +
                    "资金 ${result.account.coins}/${result.account.capacity}，" +
                    "待结算 ${result.account.pending}。")
            }
            BindResult.ExpiredCode -> rejected("绑定码已过期，请在网页重新生成。")
            BindResult.InvalidCode -> rejected("绑定码无效，或已经被使用。")
        }
    }

    private fun spend(store: AccountStore, config: ExtractionConfig, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("投入设置只能在游戏内由真实玩家执行。")
        val account = currentAccount(store, player)
            ?: return rejected("服务器还没有建立你的账号，请重新进入房间后再试。")
        val coins = call.argument("金币")?.toIntOrNull()
            ?: return rejected("金币数必须是整数。")
        if (coins !in 0..config.maxSpend) return rejected("金币数必须在 0..${config.maxSpend}。")
        if (coins > account.coins) {
            return rejected(
                "资金不足：当前 ${account.coins} 金币（${account.rank} 上限 ${account.capacity}）" +
                    if (account.pending > 0) "，另有待结算 ${account.pending} 需要 .login 入账。" else "。",
            )
        }
        val updated = store.setSpend(account.username, coins)
            ?: return rejected("账号已不存在。")
        return success("已将账号 ${updated.username} 的下一局投入设为 ${updated.matchSpend} 金币。")
    }

    private fun status(store: AccountStore, config: ExtractionConfig, call: CommandCall): CommandResponse {
        val player = call.actor?.let { players[it.playerId] }
        if (player == null) {
            return success(
                "搜打撤测试模式：初始资金=${config.startingCoins}，单局最多投入=${config.maxSpend}，" +
                    "每个采矿建筑结算 ${config.mineRewardCoins} 金币。",
            )
        }
        val account = currentAccount(store, player)
        if (account == null) {
            return success(
                "服务器没有识别到你的客户端身份，暂时无法使用账号功能" +
                    "（客户端注册握手需要携带 networkClientId）。",
            )
        }
        val round = rounds[account.username]
        return success(buildString {
            append(infoBlock(account, config, authSource(player, account)))
            append("\n| 账号 ").append(account.username).append("，下一局投入 ")
                .append(account.matchSpend).append(" 金币")
            if (round != null) {
                append("；本局投入 ").append(round.coins).append(" 金币（").append(round.status).append("）")
            }
            clock?.takeIf { !it.settled }?.let { active -> remainingText(active)?.let { append("；").append(it) } }
        })
    }

    /** 「本局剩余 X 分 Y 秒」；不限时或已结算时返回 null。 */
    private fun remainingText(clock: MatchClock): String? {
        if (clock.durationMillis <= 0) return null
        val elapsed = TimeUnit.NANOSECONDS.toMillis(timeSource() - clock.startedAt)
        val remaining = (clock.durationMillis - elapsed).coerceAtLeast(0)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(remaining)
        val seconds = TimeUnit.MILLISECONDS.toSeconds(remaining) % 60
        return "本局剩余 $minutes 分 $seconds 秒"
    }

    private fun unlink(store: AccountStore, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("解绑只能在游戏内由真实玩家执行。")
        val account = currentAccount(store, player)
            ?: return rejected("当前连接没有已绑定账号。")
        store.unlink(account.username)
        player.authenticated = false
        player.username = null
        authenticated.remove(account.username)
        return success("已解除账号 ${account.username} 的绑定。")
    }

    private fun grant(store: AccountStore, call: CommandCall): CommandResponse {
        val username = call.argument("用户名")?.trim().orEmpty()
        val coins = call.argument("金币")?.toLongOrNull()
            ?: return rejected("金币数必须是非负整数。")
        val account = store.grant(username, coins)
            ?: return rejected("找不到账号 $username。")
        return success(
            "已给 ${account.username} 发放 $coins 金币；资金 ${account.coins}/${account.capacity}，待结算 ${account.pending}。",
        )
    }

    private fun rank(store: AccountStore, call: CommandCall): CommandResponse {
        val username = call.argument("用户名")?.trim().orEmpty()
        val rankName = call.argument("军衔")?.trim().orEmpty()
        return when (val result = store.promote(username, rankName)) {
            is PromoteResult.Promoted -> success(
                "${result.account.username}：${result.previousRank} → ${result.account.rank}，" +
                    "资金 ${result.account.coins}/${result.account.capacity}，待结算 ${result.account.pending}",
            )
            PromoteResult.NotEligible -> rejected("该账号胜场不足，暂时不能晋升。")
            PromoteResult.UnknownRank -> rejected(
                "没有军衔 $rankName；可选：" + (config?.ranks?.joinToString("、") { it.name } ?: ""),
            )
            PromoteResult.Missing -> rejected("找不到账号 $username。")
        }
    }

    private fun onEvent(event: RoomEvent) {
        if (!active) return
        try {
            when (event) {
                is RoomEvent.PlayerJoined -> playerJoined(event.player, event.scope)
                is RoomEvent.PlayerLeft -> playerLeft(event.player)
                is RoomEvent.MatchStarted -> matchStarted(event)
                is RoomEvent.MatchFinished -> matchFinished(event)
                is RoomEvent.ReturnStarted -> if (event.scope == awaitingReturnScope) {
                    returnOperationId = event.operationId
                    awaitingReturnScope = null
                }
                is RoomEvent.ReturnedToLobby -> {
                    awaitingReturnScope = null
                    returnOperationId = null
                }
                is RoomEvent.ReturnFailed -> returnFailed(event)
            }
        } catch (error: Exception) {
            logger?.log(Level.WARNING, "搜打撤处理房间事件失败：${event.javaClass.simpleName}", error)
        }
    }

    private fun playerJoined(member: RoomMember, scope: MessageScope) {
        val store = store ?: return
        val config = config ?: return
        val playerId = member.target.playerId
        val uuid = member.clientFingerprint
        val existing = players[playerId]
        val player = if (existing == null) {
            LivePlayer(
                id = playerId,
                name = member.name,
                slot = member.slot,
                target = member.target,
                scope = scope,
                uuid = uuid,
                username = null,
                authenticated = false,
            )
        } else {
            existing.apply {
                name = member.name
                slot = member.slot
                target = member.target
                this.scope = scope
                this.uuid = uuid
                authenticated = false
            }
        }
        players[playerId] = player

        if (uuid == null) {
            direct(player.target, scope, "欢迎 游民 ${member.name} 介入战局!", MessageColor.CYAN)
            direct(
                player.target,
                scope,
                "服务器没有收到你的客户端身份，暂时无法使用搜打撤账号功能。",
                MessageColor.YELLOW,
            )
            return
        }

        if (checkConflict(uuid, playerId)) {
            direct(player.target, scope, "欢迎 游民 ${member.name} 介入战局!", MessageColor.CYAN)
            direct(
                player.target,
                scope,
                "检测到同一客户端身份同时在线，账号功能已锁定；请关闭另一个客户端后重新进入。",
                MessageColor.RED,
            )
            return
        }

        val account = store.ensurePlayer(uuid, member.name)
        if (account == null) {
            direct(player.target, scope, "欢迎 游民 ${member.name} 介入战局!", MessageColor.CYAN)
            direct(player.target, scope, "测试服账号已满，暂时无法建立新账号。", MessageColor.RED)
            return
        }
        player.username = account.username
        player.authenticated = false
        authenticated.remove(account.username)
        var current = account
        var source: String? = null
        if (account.hasPassword && account.webAuthenticated(clockNow())) {
            // 网页已经验过密码：直接视同已登录，进服即把待结算入账。
            val settled = store.settle(account.username)
            if (settled is SettleResult.Settled) current = settled.account
            player.authenticated = true
            authenticated += account.username
            source = "网页"
        }
        direct(player.target, scope, welcomeBlock(current, config, source), MessageColor.CYAN)
        if (source != null) {
            direct(
                player.target,
                scope,
                "检测到网页登录（有效至 ${formatClock(current.webAuthUntil)}），进服已自动入账。",
                MessageColor.GREEN,
            )
        }
    }

    private fun playerLeft(member: RoomMember) {
        val player = players.remove(member.target.playerId) ?: return
        player.username?.let(authenticated::remove)
    }

    /** 进服私发的四行块；`.info` / `.信息` 复用其中后三行。 */
    private fun welcomeBlock(account: AccountView, config: ExtractionConfig, source: String?): String =
        "欢迎 ${account.rank} ${account.displayName} 介入战局!\n" + infoBlock(account, config, source)

    private fun infoBlock(account: AccountView, config: ExtractionConfig, source: String?): String = buildString {
        append("| 资金: ").append(account.coins).append('/').append(account.capacity)
            .append(", 待结算: ").append(account.pending)
        // 客户端把多行私聊按倒序渲染，所以这行写在「资金」之后、胜利行之前，才显示在两者中间。
        append('\n').append("| 投入: ").append(account.matchSpend).append('/').append(config.maxSpend)
            .append(" 资金，预计 ").append(account.matchSpend).append(" 辆小坦；用 .spend <数量> 改变投入，最多 ")
            .append(config.maxSpend)
        if (account.winsNeeded > 0) {
            append('\n').append("| 你还有 (").append(account.winsInRank).append('/').append(account.winsNeeded)
                .append(") 胜")
            if (account.canPromote && source == null) append("，处于登录态即可升级")
        }
        append('\n').append(
            when {
                !account.hasPassword ->
                    "| .register <密码> 设置凭证（≥6 位），容量 " +
                        "${account.capacity} → ${config.memberRank.capacity}"
                source == null && account.canPromote ->
                    "| .login <密码> 验证 以晋升到${account.nextRank}" +
                        "（容量 ${account.capacity} → ${config.rankAt(account.rankIndex + 1).capacity}）"
                source == null -> "| .login <密码> 验证 以结算入账"
                else -> "| 已登录（$source），可直接 .spend <0..${config.maxSpend}> 开局"
            },
        )
    }

    private fun clockNow(): Long = Instant.now().epochSecond

    private fun formatClock(epochSecond: Long): String =
        java.time.Instant.ofEpochSecond(epochSecond)
            .atZone(java.time.ZoneId.systemDefault())
            .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))

    /** 游戏内 `.login` 或有效期内的网页登录，都算「已登录」。 */
    private fun authSource(player: LivePlayer, account: AccountView): String? = when {
        player.authenticated -> "游戏内"
        account.webAuthenticated(clockNow()) -> "网页"
        else -> null
    }

    private fun onlineAuthenticated(account: AccountView): Boolean =
        account.username in authenticated &&
            players.values.any { it.username == account.username && it.authenticated }

    private fun matchStarted(event: RoomEvent.MatchStarted) {
        val store = store ?: return
        val config = config
        val matchKey = matchKey(event.scope, event.number)
        val journal = settlementJournal ?: return
        if (pendingSettlement != null) {
            logger?.severe("搜打撤：上一局仍有未完成结算，拒绝处理新局：$matchKey")
            return
        }
        if (journal.find(matchKey) != null) {
            logger?.warning("搜打撤：已有本局记录，拒绝重复开局处理：$matchKey")
            return
        }
        journal.put(SettlementJournal.Record(matchKey, SettlementJournal.State.OPEN, emptyList()))
        rounds.clear()
        roundMembers.clear()
        pendingReturnScope = null
        pendingReturnAttempts = 0
        pendingReturnNotBeforeNanos = 0L
        awaitingReturnScope = null
        returnOperationId = null
        val now = timeSource()
        clock = config?.let { loaded ->
            MatchClock(
                scope = event.scope,
                matchKey = matchKey,
                startedAt = now,
                durationMillis = TimeUnit.MINUTES.toMillis(loaded.matchMinutes.toLong()),
            )
        }
        clock?.let(::startTimer)
        if (config != null && config.matchMinutes > 0) {
            room(
                event.scope,
                "搜打撤：本局时长 ${config.matchMinutes} 分钟，结束按占据的矿井数量结算金币。",
                MessageColor.CYAN,
            )
        }
        logger?.info("搜打撤开局 #${event.number}：名册 ${event.players.size} 人，matchKey=$matchKey")
        event.players.forEach { member ->
            val account = resolveMemberAccount(store, event.scope, member) ?: return@forEach
            logger?.info(
                "搜打撤开局成员：${member.name} slot=${member.slot} uuid=${member.clientFingerprint} " +
                    "账号=${account.username} 投入=${account.matchSpend} 资金=${account.coins}/${account.capacity}",
            )
            val participantId = member.participantId
            if (participantId.isNullOrBlank()) {
                logger?.warning("搜打撤跳过缺少参赛身份的账号：${account.username} player=${member.target.playerId}")
                return@forEach
            }
            roundMembers[account.username] = RoundMember(account.username, participantId, member.slot, member.name)
            journal.put(SettlementJournal.Record(matchKey, SettlementJournal.State.OPEN, journalMembers()))
            val target = member.target
            if (account.matchSpend <= 0) {
                rounds[account.username] = RoundDeployment(account.username, 0, "未投入")
                return@forEach
            }
            val charge = try {
                store.charge(account.username, matchKey, account.matchSpend)
            } catch (error: AccountLedgerFullException) {
                logger?.warning("搜打撤：账号账本已满，拒绝本局扣款：${account.username}")
                rounds[account.username] = RoundDeployment(account.username, 0, "账本已满，需人工核对")
                direct(target, event.scope, "搜打撤：账号账本已满，本局未扣款，请联系管理员核对。", MessageColor.RED)
                return@forEach
            }
            when (charge) {
                is ChargeResult.Insufficient -> {
                    rounds[account.username] = RoundDeployment(account.username, 0, "资金不足，按 0 投入")
                    direct(target, event.scope,
                        "搜打撤：资金不足（${charge.account.coins}/${charge.account.capacity}，" +
                            "另有待结算 ${charge.account.pending}），本局按 0 投入开战。",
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
        // 槽位以开局名单快照为准：玩家可能在大厅换位，旧槽位会失效。
        // 辅助单位由**宿主**在开局生成（MOD 不再替换任何原版单位）。生成走锁步命令队列，
        // 落地要等一两个 tick，所以先生成、再有界重试；都失败才按 0 投入退款。
        var trigger = awaitDeployHelper(slot, config)
        if (trigger == null) {
            val anchor = deployAnchor(slot)
            if (anchor == null) {
                refund(store, account.username, matchKey, target, scope,
                    "开局读不到该玩家的单位（可能还没落地），无法生成部署单位，本局按 0 投入")
                return
            }
            when (val spawned = gameplay.spawnUnit(slot, config.deployTypeKey, anchor.x, anchor.y)) {
                is UnitSpawnSubmission.Rejected -> {
                    refund(store, account.username, matchKey, target, scope,
                        "生成部署单位被拒绝（${failureText(spawned.reason)}），本局按 0 投入")
                    return
                }
                is UnitSpawnSubmission.Queued -> {
                    logger?.info(
                        "搜打撤：已请求宿主生成 ${config.deployTypeKey}（slot=$slot，tick=${spawned.targetTick}）",
                    )
                    trigger = awaitDeployHelper(slot, config, DEPLOY_SPAWN_LOOKUP_ATTEMPTS)
                }
                UnitSpawnSubmission.Unknown -> trigger = null
            }
            if (trigger == null) {
                // 请求结果未知或已入队但尚未观察：单位可能稍后落地，不能退款并再次投入。
                rounds[account.username] = RoundDeployment(account.username, coins, "部署单位生成结果未知")
                logger?.warning(
                    "搜打撤：生成部署单位结果未知或已入队但未观察到，matchKey=$matchKey，" +
                        "账号=${account.username}，slot=$slot；需人工核对。",
                )
                direct(target, scope,
                    "搜打撤：部署单位生成结果未知，金币暂不退回，请联系管理员核对。",
                    MessageColor.YELLOW)
                return
            }
        }
        val actionId = config.actionPrefix + coins
        if (actionId !in trigger.actionIds.orEmpty()) {
            refund(store, account.username, matchKey, target, scope,
                "部署 action ${actionId} 不在白名单或当前不可用，本局按 0 投入")
            return
        }
        val operationId = operationId(scope, matchKey, target.playerId, coins)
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

    /** 有界等待部署辅助单位出现；返回 null 表示超时或读取被拒绝。 */
    private fun awaitDeployHelper(slot: Int, config: ExtractionConfig, attempts: Int = DEPLOY_LOOKUP_ATTEMPTS): UnitView? {
        repeat(attempts) { attempt ->
            if (attempt > 0) Thread.sleep(DEPLOY_LOOKUP_DELAY_MILLIS)
            when (val result = gameplay.readUnits(UnitQuery(
                ownerSlot = slot,
                typeKey = config.deployTypeKey,
                actions = true,
                limit = 64,
            ))) {
                // 查询限流不算“没有”，退一步重试；其它拒绝才放弃。
                is UnitQueryResult.Rejected -> if (result.reason != UnitGameplayFailure.RATE_LIMITED) return null
                is UnitQueryResult.Available -> result.snapshot.units.firstOrNull {
                    !it.dead && it.ownerSlot == slot && it.typeKey == config.deployTypeKey
                }?.let { return it }
            }
        }
        return null
    }

    /**
     * 生成位置：优先该玩家的指挥基地，其次任意存活单位。
     * MatchStarted 那一刻单位表可能还没建好，查询也可能被限流，所以要有界重试。
     */
    private fun deployAnchor(slot: Int): UnitView? {
        repeat(DEPLOY_ANCHOR_ATTEMPTS) { attempt ->
            if (attempt > 0) Thread.sleep(DEPLOY_LOOKUP_DELAY_MILLIS)
            when (val result = gameplay.readUnits(UnitQuery(ownerSlot = slot, limit = 256))) {
                is UnitQueryResult.Rejected -> if (result.reason != UnitGameplayFailure.RATE_LIMITED) return null
                is UnitQueryResult.Available -> {
                    val alive = result.snapshot.units.filter { !it.dead && it.ownerSlot == slot }
                    (alive.firstOrNull { it.typeKey == "commandCenter" } ?: alive.firstOrNull())?.let { return it }
                }
            }
        }
        return null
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

    /**
     * 终局事件：最后一方存活或引擎官方胜利时按矿井数量结算。
     *
     * 有胜者时败方矿井作废；与时间到结算共用同一把幂等键，谁先到谁结算。
     */
    private fun matchFinished(event: RoomEvent.MatchFinished) {
        val config = config ?: return
        val key = "finished:${matchKey(event.scope, event.number)}"
        if (key in settled) return
        // 先验证本插件确实跟踪这一局，再占用幂等键；拒绝的事件不能污染后续有效结算。
        val current = clock
        if (current == null || current.scope != event.scope || current.matchKey != matchKey(event.scope, event.number)) {
            logger?.warning("搜打撤：忽略未跟踪对局的结束事件：$key")
            return
        }
        if (!claimSettlement(current)) return
        finalizeRound(event.scope) {
        val results = event.winners + event.losers
        if (roundMembers.values.any { member -> results.none { it.participantId == member.participantId } }) {
            markSettlementReview(matchKey(event.scope, event.number), "终局结果缺少已登记参赛者")
            room(event.scope, "搜打撤：终局参赛者不完整，本局需人工核对。", MessageColor.RED)
            return@finalizeRound
        }
        val mines = readMines(config)
        if (mines == null) {
            markSettlementReview(matchKey(event.scope, event.number), "终局矿井读取失败")
            room(event.scope, "搜打撤：无法读取矿井归属，本局未发放金币。", MessageColor.RED)
            return@finalizeRound
        }
        settleRound(
            scope = event.scope,
            matchKey = matchKey(event.scope, event.number),
            participants = (event.winners + event.losers).mapNotNull(::memberFor),
            winners = event.winners.mapNotNull { memberFor(it)?.username }.toSet(),
            mines = mines,
            zeroLoserMines = event.winners.isNotEmpty(),
            headline = "搜打撤结算",
        )
        }
    }

    /** 读不到矿井就返回 null：宁可本局不发金币，也不猜归属。 */
    private fun readMines(config: ExtractionConfig): Map<Int, Int>? =
        when (val result = unitOperations.count(UnitCountQuery(config.extractorTypes))) {
            is UnitCountResult.Available -> {
                val counts = LinkedHashMap<Int, Int>()
                result.snapshot.counts.forEach { unit ->
                    val slot = unit.ownerSlot ?: return@forEach
                    val add = unit.count.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                    counts[slot] = (counts[slot] ?: 0) + add
                }
                counts
            }
            is UnitCountResult.Rejected -> {
                logger?.warning("搜打撤读取矿井失败：${failureText(result.reason)}")
                null
            }
        }

    /**
     * 统一发奖：按账号发奖、记胜场、在线已登录的当场入账。
     *
     * [zeroLoserMines] 为真时败方矿井作废（存在胜者时），否则各算各的矿井。
     */
    private fun settleRound(
        scope: MessageScope,
        matchKey: String,
        participants: List<RoundMember>,
        winners: Set<String>,
        mines: Map<Int, Int>,
        zeroLoserMines: Boolean,
        headline: String,
    ) {
        val store = store ?: return
        val config = config ?: return
        val journal = settlementJournal ?: return
        val frozen = participants.distinctBy { it.username }.map { member ->
            val won = member.username in winners
            val mineCount = if (zeroLoserMines && !won) 0 else mines[member.slot] ?: 0
            SettlementJournal.Member(member.username, member.participantId.orEmpty(), member.slot, member.name,
                mineCount.toLong() * config.mineRewardCoins, won)
        }
        val record = SettlementJournal.Record(matchKey, SettlementJournal.State.PREPARED, frozen)
        val pending = PendingSettlement(scope, record, zeroLoserMines, headline)
        pendingSettlement = pending
        pendingSettlementNotBeforeNanos = 0L
        pendingSettlementAttempts = 0
        val report = try {
            journal.put(record)
            applySettlementRecord(record, store, config, zeroLoserMines).also {
                journal.put(record.copy(state = SettlementJournal.State.COMPLETE, reason = ""))
            }
        } catch (error: Exception) {
            val reason = persistPreparedFailure(journal, record, error)
            val state = try {
                journal.find(record.key)?.state
            } catch (_: Exception) {
                null
            }
            pendingSettlement = if (state == SettlementJournal.State.COMPLETE) {
                null
            } else {
                pending.copy(prepared = state == SettlementJournal.State.PREPARED)
            }
            pendingSettlementAttempts = 1
            pendingSettlementNotBeforeNanos = timeSource() + SETTLEMENT_RETRY_DELAY_NANOS
            logger?.log(
                Level.SEVERE,
                "搜打撤：结算未完成，记录保持 PREPARED；matchKey=$matchKey，账号数=${frozen.size}。" +
                    "原因=$reason。使用 settlement-status / settlement-retry 恢复。",
                error,
            )
            throw error
        }
        pendingSettlement = null
        pendingSettlementNotBeforeNanos = 0L
        pendingSettlementAttempts = 0
        room(
            scope,
            if (report.isEmpty()) "$headline：本局没有已绑定账号的玩家参与结算。"
            else "$headline：\n" + report.joinToString("\n"),
            MessageColor.CYAN,
        )
        clearRound()
    }

    /**
     * 应用冻结的终局事实。账号操作按 matchKey 幂等，所以部分失败后可以安全重放；
     * 只有全部账号都成功，调用方才允许把记录推进到 COMPLETE。
     */
    private fun applySettlementRecord(
        record: SettlementJournal.Record,
        accountStore: AccountStore,
        config: ExtractionConfig,
        zeroLoserMines: Boolean = false,
    ): List<String> {
        require(record.state == SettlementJournal.State.PREPARED) { "只能应用 PREPARED 结算记录" }
        return record.members.map { member ->
            val account = accountStore.account(member.username)
                ?: error("结算账号不存在：${member.username}")
            when (val result = accountStore.recordWinAndAward(
                account.username,
                record.key,
                member.won,
                member.reward,
            )) {
                is MatchOutcomeResult.Applied -> {
                    // 已登录玩家恢复后立即尝试入账；重复调用不会二次搬动待结算。
                    val settledNow = if (onlineAuthenticated(result.account)) {
                        accountStore.settle(result.account.username)
                    } else {
                        null
                    }
                    val after = (settledNow as? SettleResult.Settled)?.account ?: result.account
                    buildString {
                        append(member.name).append('：')
                        if (member.won) append("胜利，")
                        val mineCount = if (config.mineRewardCoins > 0) {
                            member.reward / config.mineRewardCoins
                        } else {
                            0
                        }
                        append("占据 ").append(mineCount).append(" 个矿井，获得 ")
                            .append(member.reward).append(" 金币")
                        if (zeroLoserMines && !member.won) append("（战败，矿井作废）")
                        append("（").append(after.rank).append(" 资金 ").append(after.coins).append('/')
                            .append(after.capacity).append("，待结算 ").append(after.pending)
                        if (after.canPromote) append("，胜场已够可 .login 升级")
                        append("）")
                    }
                }
                is MatchOutcomeResult.LedgerFull -> error("结算账号账本已满：${member.username}")
                MatchOutcomeResult.Missing -> error("结算账号不存在：${member.username}")
            }
        }
    }

    /** 宿主已处理本轮胜负事件；这里裁决截止并推进返厅/结算重试。迟到胜负不能覆盖已结算的时间到。 */
    private fun onRoomTick(snapshot: AutomationSnapshot) {
        if (!active) return
        maybeRequestReturn(snapshot)
        retryPendingSettlement()
        val clock = clock ?: return
        if (clock.settled || snapshot.scope != clock.scope) return
        val config = config ?: return
        // 调度器只负责更准时的播报；截止判断仍在 MatchFinished 之后的房间回调执行。
        onMatchTimer()
        if (!clock.settled && clock.durationMillis > 0) {
            val now = timeSource()
            if (remainingMillis(clock, now) <= 0) {
                finishByTime(clock, config)
            } else if (timerTicket?.snapshot()?.state !in setOf(ScheduledTaskState.SCHEDULED, ScheduledTaskState.RUNNING) &&
                now >= timerRetryNotBeforeNanos) {
                // quick resync 撤销 epoch 目标，但不是新对局；只换票据，不重置 startedAt。
                startTimer(clock)
            }
        }
    }

    /** 原生调度器只驱动播报与读秒；截止在事件之后的房间回调裁决，不采样单位存活。 */
    private fun startTimer(clock: MatchClock) {
        if (clock.durationMillis <= 0 || clock.settled || this.clock !== clock) return
        timerTicket?.close()
        timerTicket = null
        timerRetryAttempts = (timerRetryAttempts + 1).coerceAtMost(6)
        timerRetryNotBeforeNanos = timeSource() + TIMER_RETRY_DELAY_NANOS * timerRetryAttempts
        val target = when (val captured = io.targets.currentMatch()) {
            is CallbackTargetResult.Captured -> captured.target
            is CallbackTargetResult.Rejected -> {
                if (timerRetryAttempts == 1) {
                    logger?.warning("搜打撤：宿主未提供对局调度目标，计时回退到房间循环并退避重试")
                }
                return
            }
        }
        timerTicket = when (val submission = scheduler.every(
            target,
            TIMER_TICK_MILLIS,
            ScheduledCallback { onMatchTimer() },
        )) {
            is ScheduleSubmission.Accepted -> submission.ticket.also {
                timerRetryAttempts = 0
                timerRetryNotBeforeNanos = 0L
            }
            is ScheduleSubmission.Rejected -> {
                if (timerRetryAttempts == 1) {
                    logger?.warning("搜打撤：计时任务创建被拒绝（${submission.reason}），计时回退到房间循环并退避重试")
                }
                null
            }
        }
    }

    /** 计时回调；真正的时间基准仍是单调 [timeSource]，调度器只负责按时唤回宿主线程。 */
    private fun onMatchTimer() {
        if (!active) return
        val clock = clock ?: return
        if (clock.settled) return
        val config = config ?: return
        val remainingMillis = remainingMillis(clock, timeSource())
        announceRemaining(clock, config, remainingMillis)
    }

    private fun remainingMillis(clock: MatchClock, now: Long): Long {
        if (clock.durationMillis <= 0) return Long.MAX_VALUE
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(now - clock.startedAt)
        return clock.durationMillis - elapsedMillis
    }

    private fun announceRemaining(clock: MatchClock, config: ExtractionConfig, remainingMillis: Long) {
        config.warnMinutes.sortedDescending().forEach { minutes ->
            val threshold = TimeUnit.MINUTES.toMillis(minutes.toLong())
            if (remainingMillis <= threshold && clock.announced.add(threshold)) {
                room(clock.scope, "搜打撤：对局剩余 $minutes 分钟。", MessageColor.YELLOW)
            }
        }
        if (config.countdownSeconds > 0 &&
            remainingMillis in 1..TimeUnit.SECONDS.toMillis(config.countdownSeconds.toLong())
        ) {
            val second = ((remainingMillis + 999) / 1000).toInt()
            if (second < clock.lastCountdown) {
                clock.lastCountdown = second
                room(clock.scope, "搜打撤：剩余 $second 秒！", MessageColor.RED)
            }
        }
    }

    /** 时间到：按当前矿井数量结算，然后请求宿主返回战役室。 */
    private fun finishByTime(clock: MatchClock, config: ExtractionConfig) {
        if (!claimSettlement(clock)) return
        val scope = clock.scope
        finalizeRound(scope) {
        val mines = readMines(config)
        if (mines == null) {
            markSettlementReview(clock.matchKey, "时间到时矿井读取失败")
            room(scope, "搜打撤：时间到，但无法读取矿井归属，本局未发放金币。", MessageColor.RED)
            return@finalizeRound
        }
        settleRound(
            scope = scope,
            matchKey = clock.matchKey,
            participants = roundMembers.values.toList(),
            winners = emptySet(),
            mines = mines,
            zeroLoserMines = false,
            headline = "搜打撤时间到（${config.matchMinutes} 分钟）",
        )
        }
    }

    private inline fun finalizeRound(scope: MessageScope, action: () -> Unit) {
        var keepRound = false
        try {
            action()
        } catch (error: Exception) {
            keepRound = pendingSettlement?.prepared == false
            logger?.log(
                Level.SEVERE,
                if (keepRound) {
                    "搜打撤：终局快照尚未落盘；保留本局事实并自动重试。"
                } else {
                    "搜打撤：结算未完成；保留已写入的记录供恢复或人工核对。"
                },
                error,
            )
            room(
                scope,
                if (keepRound) {
                    "搜打撤：结算快照暂时无法落盘，本局事实已保留并自动重试。"
                } else {
                    "搜打撤：结算未完成，请联系管理员核对。"
                },
                MessageColor.RED,
            )
        } finally {
            if (!keepRound) {
                clearRound()
                scheduleReturn(scope)
            }
        }
    }

    /** 首次 PREPARED 落盘失败时保留完整终局事实，由房间观察回调有界重试。 */
    private fun retryPendingSettlement() {
        val pending = pendingSettlement ?: return
        val journal = settlementJournal ?: return
        if (timeSource() < pendingSettlementNotBeforeNanos) return

        val current = try {
            journal.find(pending.record.key)
        } catch (error: Exception) {
            scheduleSettlementRetry(pending, error)
            return
        }
        if (current?.state == SettlementJournal.State.COMPLETE) {
            pendingSettlement = null
            pendingSettlementAttempts = 0
            pendingSettlementNotBeforeNanos = 0L
            clearRound()
            scheduleReturn(pending.scope)
            return
        }

        val store = store ?: return
        val config = config ?: return
        try {
            journal.put(pending.record)
            val report = applySettlementRecord(pending.record, store, config, pending.zeroLoserMines)
            journal.put(pending.record.copy(state = SettlementJournal.State.COMPLETE, reason = ""))
            pendingSettlement = null
            pendingSettlementAttempts = 0
            pendingSettlementNotBeforeNanos = 0L
            room(
                pending.scope,
                if (report.isEmpty()) "${pending.headline}：本局没有已绑定账号的玩家参与结算。"
                else "${pending.headline}：\n" + report.joinToString("\n"),
                MessageColor.CYAN,
            )
            logger?.info("搜打撤：延迟落盘的终局结算已完成：${pending.record.key}")
            clearRound()
            scheduleReturn(pending.scope)
        } catch (error: Exception) {
            val reason = persistPreparedFailure(journal, pending.record, error)
            val state = try {
                journal.find(pending.record.key)?.state
            } catch (_: Exception) {
                null
            }
            logger?.log(
                Level.WARNING,
                "搜打撤：终局结算自动重试失败：${pending.record.key}；原因=$reason",
                error,
            )
            scheduleSettlementRetry(
                pending.copy(prepared = state == SettlementJournal.State.PREPARED),
                error,
            )
        }
    }

    private fun scheduleSettlementRetry(
        pending: PendingSettlement,
        error: Exception,
    ) {
        pendingSettlement = pending
        pendingSettlementAttempts += 1
        val delay = SETTLEMENT_RETRY_DELAY_NANOS * pendingSettlementAttempts.coerceAtMost(6)
        pendingSettlementNotBeforeNanos = timeSource() + delay
        if (pendingSettlementAttempts == 1 || pendingSettlementAttempts % 10 == 0) {
            logger?.log(Level.WARNING, "搜打撤：结算将在 ${delay / 1_000_000_000L} 秒后重试", error)
        }
    }

    /** 结算完成后记下待返厅；真正提交发生在后续房间观察回调（MatchFinished 同轮即可）。 */
    private fun scheduleReturn(scope: MessageScope) {
        if (pendingReturnScope != scope) pendingReturnAttempts = 0
        pendingReturnScope = scope
        pendingReturnNotBeforeNanos = 0L
    }

    /**
     * 只能在房间观察回调内提交返厅：宿主用当次快照校验代次、阶段与租约。
     * 时间到与最后一人结算都会走到这里；意外失败按上限退避重试。
     */
    private fun maybeRequestReturn(snapshot: AutomationSnapshot) {
        val scope = pendingReturnScope ?: return
        if (scope != snapshot.scope) return
        val automation = roomAutomation ?: run {
            pendingReturnScope = null
            logger?.warning("搜打撤：宿主未提供返厅自动化能力，本局结算后留在对局内。")
            return
        }
        if (timeSource() < pendingReturnNotBeforeNanos) return
        val delay = config?.returnDelaySeconds ?: 10
        when (val result = automation.requestReturnToLobby(snapshot, delay)) {
            RoomReturnResult.ACCEPTED -> {
                pendingReturnScope = null
                pendingReturnAttempts = 0
                awaitingReturnScope = scope
                logger?.info("搜打撤：已请求 ${delay} 秒后返回战役室。")
            }
            RoomReturnResult.STALE -> {
                // 同一快照已提交过或租约已失效；不无限重试。
                pendingReturnScope = null
            }
            RoomReturnResult.WRONG_PHASE -> {
                pendingReturnScope = null
                logger?.warning("搜打撤：当前阶段不允许返厅（$result）。")
            }
            RoomReturnResult.NOT_ALLOWED,
            RoomReturnResult.INVALID_ARGUMENT,
            RoomReturnResult.UNAVAILABLE -> {
                pendingReturnScope = null
                logger?.warning("搜打撤：返厅请求失败（$result）。")
            }
            RoomReturnResult.FAILED -> {
                pendingReturnAttempts += 1
                if (pendingReturnAttempts < MAX_RETURN_ATTEMPTS) {
                    pendingReturnNotBeforeNanos = timeSource() + TimeUnit.SECONDS.toNanos(RETURN_RETRY_DELAY_SECONDS)
                    logger?.warning(
                        "搜打撤：返厅请求失败（$result），${RETURN_RETRY_DELAY_SECONDS} 秒后重试" +
                            "（${pendingReturnAttempts}/${MAX_RETURN_ATTEMPTS}）。",
                    )
                } else {
                    pendingReturnScope = null
                    logger?.warning("搜打撤：返厅请求连续失败，已放弃；本局停留在对局内。")
                }
            }
        }
    }

    /** 只处理本插件发起的返厅失败；被拒绝时按有上限的节奏重试。 */
    private fun returnFailed(event: RoomEvent.ReturnFailed) {
        if (returnOperationId != event.operationId) return
        returnOperationId = null
        awaitingReturnScope = null
        if (event.reason == RoomReturnFailure.REJECTED && event.scope.phase == RoomPhase.IN_MATCH) {
            logger?.warning("搜打撤：返厅被拒绝（${event.reason}），将重试。")
            scheduleReturn(event.scope)
        } else {
            logger?.warning("搜打撤：返厅失败（${event.reason}），未自动重试。")
        }
    }

    /** 两条路径在宿主线程串行裁决；时间到已占键时，下一轮的胜负不追溯覆盖原结果。 */
    private fun claimSettlement(clock: MatchClock): Boolean {
        if (clock.settled) return false
        clock.settled = true
        return settled.add("finished:${clock.matchKey}")
    }

    private fun clearRound() {
        timerTicket?.close()
        timerTicket = null
        timerRetryAttempts = 0
        timerRetryNotBeforeNanos = 0L
        roundMembers.clear()
        rounds.clear()
        clock = null
    }

    private fun journalMembers(): List<SettlementJournal.Member> = roundMembers.values.map {
        SettlementJournal.Member(it.username, it.participantId.orEmpty(), it.slot, it.name)
    }

    private fun markSettlementReview(key: String, reason: String) {
        settlementJournal?.put(SettlementJournal.Record(key, SettlementJournal.State.REVIEW, journalMembers(), reason))
        logger?.warning("搜打撤：$key 需要人工核对：$reason")
    }

    private fun settlementStatus(): CommandResponse {
        val scan = try {
            settlementJournal?.scan() ?: SettlementJournal.Scan(emptyList(), emptyList())
        } catch (error: Exception) {
            logger?.log(Level.WARNING, "搜打撤：读取结算记录状态失败", error)
            return rejected("读取结算记录失败：${error.message ?: error.javaClass.simpleName}")
        }
        val records = scan.records
        val archive = try {
            settlementJournal?.inspectArchive(MAX_SETTLEMENT_STATUS_ITEMS)
                ?: SettlementJournal.ArchiveInspection(0, emptyList(), false)
        } catch (error: Exception) {
            logger?.log(Level.WARNING, "搜打撤：抽样检查结算归档失败", error)
            return rejected("检查结算归档失败：${error.message ?: error.javaClass.simpleName}")
        }
        val archiveIssues = settlementJournal?.archiveIssues().orEmpty()
        val counts = SettlementJournal.State.entries.associateWith { state ->
            records.count { it.state == state }
        }
        val prepared = records.filter { it.state == SettlementJournal.State.PREPARED }
        val review = records.filter { it.state == SettlementJournal.State.REVIEW }
        return success(buildString {
            append("结算记录：")
            append(SettlementJournal.State.entries.joinToString("，") { "${it.name}=${counts[it] ?: 0}" })
            append("，CORRUPT=").append(scan.corrupt.size)
            append("，ARCHIVE_SAMPLE=").append(archive.sampled)
                .append(if (archive.truncated) "+" else "")
                .append("，ARCHIVE_CORRUPT=").append(archive.corrupt.size)
                .append("，ARCHIVE_FAILED=").append(archiveIssues.size)
            if (prepared.isNotEmpty()) {
                append("\n待恢复 PREPARED：")
                prepared.take(MAX_SETTLEMENT_STATUS_ITEMS).forEach {
                    append("\n- ").append(it.key).append("（").append(it.members.size).append(" 个账号）")
                    if (it.reason.isNotBlank()) append("：").append(safeText(it.reason))
                }
                if (prepared.size > MAX_SETTLEMENT_STATUS_ITEMS) {
                    append("\n- 另有 ").append(prepared.size - MAX_SETTLEMENT_STATUS_ITEMS).append(" 条")
                }
            }
            if (review.isNotEmpty()) {
                append("\n需人工核对 REVIEW：")
                review.take(MAX_SETTLEMENT_STATUS_ITEMS).forEach {
                    append("\n- ").append(it.key).append("：").append(safeText(it.reason).replace('\n', ' '))
                }
            }
            if (scan.corrupt.isNotEmpty()) {
                append("\n损坏的记录：")
                scan.corrupt.take(MAX_SETTLEMENT_STATUS_ITEMS).forEach {
                    append("\n- ").append(it.file.fileName).append("：")
                        .append(safeText(it.reason).replace('\n', ' '))
                }
                if (scan.corrupt.size > MAX_SETTLEMENT_STATUS_ITEMS) {
                    append("\n- 另有 ").append(scan.corrupt.size - MAX_SETTLEMENT_STATUS_ITEMS).append(" 条")
                }
            }
            if (archive.corrupt.isNotEmpty()) {
                append("\n归档抽样发现损坏：")
                archive.corrupt.take(MAX_SETTLEMENT_STATUS_ITEMS).forEach {
                    append("\n- ").append(it.file.fileName).append("：")
                        .append(safeText(it.reason).replace('\n', ' '))
                }
            }
            if (archiveIssues.isNotEmpty()) {
                append("\n归档移动失败：")
                archiveIssues.take(MAX_SETTLEMENT_STATUS_ITEMS).forEach {
                    append("\n- ").append(it.file).append("：")
                        .append(safeText(it.reason).replace('\n', ' '))
                }
            }
        })
    }

    private fun settlementRetry(store: AccountStore, call: CommandCall): CommandResponse {
        val key = call.argument("matchKey")?.trim().orEmpty()
        if (key.isEmpty()) return rejected("请输入 settlement-status 中显示的 matchKey。")
        val journal = settlementJournal ?: return rejected("结算记录尚未初始化。")
        val record = try {
            journal.find(key)
        } catch (error: Exception) {
            logger?.log(Level.WARNING, "搜打撤：读取结算记录失败：$key", error)
            return rejected("读取结算记录失败：${error.message ?: error.javaClass.simpleName}")
        } ?: return rejected("找不到结算记录：$key")
        if (record.state != SettlementJournal.State.PREPARED) {
            return rejected("结算记录当前状态为 ${record.state}，只有 PREPARED 可以重试。")
        }
        val config = config ?: return rejected("插件配置尚未初始化。")
        return try {
            val reports = applySettlementRecord(record, store, config)
            journal.put(record.copy(state = SettlementJournal.State.COMPLETE, reason = ""))
            if (pendingSettlement?.record?.key == key) pendingSettlement = null
            logger?.info("搜打撤：手工重试完成终局结算 $key")
            success(
                "已恢复 ${record.key}。\n" + reports.joinToString("\n").ifEmpty { "没有需要发放的账号。" },
            )
        } catch (error: Exception) {
            val reason = persistPreparedFailure(journal, record, error)
            logger?.log(
                Level.SEVERE,
                "搜打撤：手工重试终局结算失败 $key；记录保持 PREPARED。原因=$reason",
                error,
            )
            rejected("重试失败，记录仍为 PREPARED：${error.message ?: error.javaClass.simpleName}")
        }
    }

    /** 只重放已冻结的事实；未取得终局快照的对局不能推断奖励。 */
    private fun recoverSettlements(journal: SettlementJournal, accountStore: AccountStore) {
        val config = config ?: return
        val archived = journal.archiveCompleted()
        if (archived > 0) {
            logger?.info("搜打撤：已归档 $archived 条 COMPLETE 终局记录。")
        }
        journal.archiveIssues().take(MAX_SETTLEMENT_STATUS_ITEMS).forEach {
            logger?.warning("搜打撤：终局记录归档失败 ${it.file}：${it.reason}")
        }
        val scan = journal.scan()
        scan.corrupt.forEach {
            logger?.warning("搜打撤：忽略损坏的终局记录 ${it.file.fileName}：${it.reason}")
        }
        scan.records.forEach { record ->
            when (record.state) {
                SettlementJournal.State.OPEN -> {
                    journal.put(record.copy(state = SettlementJournal.State.REVIEW, reason = "插件中断，缺少终局快照"))
                    logger?.warning("搜打撤：${record.key} 中断，缺少终局快照，需人工核对。")
                }
                SettlementJournal.State.PREPARED -> {
                    try {
                        applySettlementRecord(record, accountStore, config)
                        journal.put(record.copy(state = SettlementJournal.State.COMPLETE, reason = ""))
                        logger?.info("搜打撤：已恢复终局结算 ${record.key}；奖励保存在待结算中。")
                    } catch (error: Exception) {
                        val reason = persistPreparedFailure(journal, record, error)
                        logger?.log(
                            Level.SEVERE,
                            "搜打撤：恢复结算失败，记录保持 PREPARED：${record.key}；" +
                                "原因=$reason；使用 settlement-status / settlement-retry 处理。",
                            error,
                        )
                    }
                }
                SettlementJournal.State.REVIEW -> logger?.warning("搜打撤：${record.key} 需人工核对：${record.reason}")
                SettlementJournal.State.COMPLETE -> Unit
            }
        }
    }

    private fun persistPreparedFailure(
        journal: SettlementJournal,
        record: SettlementJournal.Record,
        error: Exception,
    ): String {
        val reason = settlementFailureReason(error)
        try {
            journal.put(record.copy(reason = reason))
        } catch (persistError: Exception) {
            error.addSuppressed(persistError)
            logger?.log(Level.WARNING, "搜打撤：保存 PREPARED 失败原因失败：${record.key}", persistError)
        }
        return reason
    }

    private fun settlementFailureReason(error: Exception): String =
        safeText("结算失败：" + (error.message ?: error.javaClass.simpleName))
            .replace('\n', ' ')
            .take(1024)

    private fun memberFor(participant: ResultParticipant): RoundMember? =
        roundMembers.values.firstOrNull { it.participantId == participant.participantId }

    /**
     * 开局名单到账号的解析顺序：先按当前连接的一次性绑定码关系，再按客户端指纹，
     * 最后为尚未收到 PlayerJoined 的名册成员补建账号。绑定关系只匹配同 session 和 playerId，
     * 不会把旧连接的账号带给后来者。
     */
    private fun resolveMemberAccount(
        store: AccountStore,
        scope: MessageScope,
        member: RoomMember,
    ): AccountView? {
        store.accountForPlayer(scope.sessionId, member.target.playerId)?.let { return it }
        member.clientFingerprint?.let { uuid ->
            store.accountByUuid(uuid)?.let { return it }
            // 人满自动开可能在最后一个人进服的瞬间就开局，PlayerJoined 未必先到；
            // 这里按开局名册补建档，避免这名玩家整局不记账、领不到结算。
            store.ensurePlayer(uuid, member.name)?.let { account ->
                logger?.info("搜打撤在开局名册里补建账号：${account.username} slot=${member.slot}")
                return account
            }
        }
        logger?.warning("搜打撤跳过没有账号的开局成员：${member.name} slot=${member.slot}")
        return null
    }

    private fun livePlayer(call: CommandCall): LivePlayer? {
        val actor = call.actor ?: return null
        val target = actor.target ?: return null
        val player = players[actor.playerId] ?: LivePlayer(
            id = actor.playerId,
            name = actor.name,
            slot = actor.slot,
            target = target,
            scope = currentScope(actor),
            uuid = actor.clientFingerprint,
            username = null,
            authenticated = false,
        ).also {
            // 命令先于事件到达时补一条连接事实；后续 PlayerJoined 会覆盖成权威快照。
            // 这里必须真正落表，否则 bind/login 建立的会话状态会随临时对象一起丢掉。
            players[actor.playerId] = it
        }
        if (player.uuid == null) player.uuid = actor.clientFingerprint
        player.name = actor.name
        player.slot = actor.slot
        player.target = target
        return player
    }

    private fun currentAccount(store: AccountStore, player: LivePlayer): AccountView? {
        player.username?.let { username -> store.account(username)?.let { return it } }
        val uuid = player.uuid ?: return null
        return store.accountByUuid(uuid)
    }

    private fun checkConflict(uuid: String, selfId: String): Boolean =
        players.values.count { it.uuid == uuid && it.id != selfId } > 0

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

    private fun StringBuilder.appendSettle(result: SettleResult): StringBuilder {
        if (result is SettleResult.Settled) {
            append("，已入账 ").append(result.amount).append(" 金币")
            append("（资金 ").append(result.account.coins).append('/').append(result.account.capacity)
            append("，待结算 ").append(result.account.pending).append("）")
            if (result.promotions.isNotEmpty()) {
                append("；晋升 ").append(result.promotions.joinToString(" → ")).append(" → ")
                    .append(result.account.rank)
                append("，容量 ").append(result.account.capacity)
            }
        }
        return this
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

    private companion object {
        const val MAX_LOGIN_FAILURES = 5
        const val LOGIN_BLOCK_SECONDS = 60L

        /** 部署辅助单位由基地 autoTrigger 在开局首帧生成，给一点有界等待。 */
        /** 查询每隔 120ms 一次，保证不超过宿主每插件 10 次/秒的查询限流。 */
        const val DEPLOY_LOOKUP_ATTEMPTS = 5
        const val DEPLOY_LOOKUP_DELAY_MILLIS = 120L
        const val DEPLOY_ANCHOR_ATTEMPTS = 5

        /** 宿主生成后再等一点：锁步命令要一两个 tick 才落地。 */
        const val DEPLOY_SPAWN_LOOKUP_ATTEMPTS = 6

        /** 对局计时回调间隔；读秒以秒为单位，1 秒足够。 */
        const val TIMER_TICK_MILLIS = 1_000L
        const val TIMER_RETRY_DELAY_NANOS = 2_000_000_000L

        /** PREPARED 首次落盘失败后的基础重试间隔；连续失败线性退避。 */
        val SETTLEMENT_RETRY_DELAY_NANOS = TimeUnit.SECONDS.toNanos(2)

        /** 返厅失败后的重试上限与间隔；避免无限刷日志，也避免一次失败就卡死房间。 */
        const val MAX_RETURN_ATTEMPTS = 3
        const val RETURN_RETRY_DELAY_SECONDS = 2L
        const val MAX_SETTLEMENT_STATUS_ITEMS = 20
    }
}
