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
import tserver.api.Registration
import tserver.api.ReplyStatus
import tserver.api.ResultParticipant
import tserver.api.RoomEvent
import tserver.api.RoomEventListener
import tserver.api.RoomMember
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.api.RoomAutomationListener
import tserver.api.TextArgument
import tserver.api.TextArgumentType
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitSpawnSubmission
import tserver.api.gameplay.UnitView
import tserver.plugins.extraction.shared.AccountStore
import tserver.plugins.extraction.shared.AccountView
import tserver.plugins.extraction.shared.AwardResult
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
     * 一局的时间线与存活状态。
     *
     * 计时用墙钟（玩家感受到的时间）；存活判定走低频单位采样，因为宿主对插件有
     * 每秒单位查询次数上限，必须给部署查询留余量。
     */
    private class MatchClock(
        val scope: MessageScope,
        val number: Long,
        val matchKey: String,
        val startedAt: Long,
        /** 0 表示不限时。 */
        val durationMillis: Long,
        /** 开局后这段时间内不做全员战败判定，避免单位还没落地时误判。 */
        val graceUntil: Long,
    ) {
        /** 已播报过的剩余毫秒标记，保证每个播报点只播一次。 */
        val announced = HashSet<Long>()
        var lastCountdown: Int = Int.MAX_VALUE
        /** 上一次存活采样的时刻；null 表示本局还没采过。 */
        var lastPoll: Long? = null
        /** 至少见过一次「有存活单位」的槽位；只有全员都见过才允许判全员战败。 */
        val everAlive = HashSet<Int>()
        /** 连续两次采样都只剩这一方，才确认全灭。 */
        var candidateSlot: Int? = null
        var settled: Boolean = false
    }

    @Volatile
    private var active = false
    private var store: AccountStore? = null
    private var config: ExtractionConfig? = null
    private var gameplay: PluginGameplay = PluginGameplay.Unsupported
    private var messages: PluginMessages? = null
    private var logger: java.util.logging.Logger? = null
    private var subscription: Registration? = null
    private var automationSubscription: Registration? = null
    private val registrations = mutableListOf<Registration>()
    private val players = LinkedHashMap<String, LivePlayer>()
    private val rounds = LinkedHashMap<String, RoundDeployment>()
    private val roundMembers = LinkedHashMap<String, RoundMember>()
    private var clock: MatchClock? = null
    private val settled = LinkedHashSet<String>()
    private val loginAttempts = LinkedHashMap<String, Attempts>()
    private val authenticated = LinkedHashSet<String>()

    /** 对局计时用的单调时钟；测试可替换成受控时间源。 */
    internal var timeSource: () -> Long = System::nanoTime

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
            // 宿主房间循环每轮广播一次快照；借它当对局计时与存活判定的时钟，不自己起线程。
            automationSubscription = context.roomAutomation.subscribe(RoomAutomationListener(::onRoomTick))
            registerCommands(context.commands, accountStore, loaded)
            context.logger.info(
                "搜打撤房间插件已启用；Deploy=${loaded.deployTypeKey}，Action=${loaded.actionPrefix + "{1..10}"}，" +
                    "军衔档位=" + loaded.ranks.joinToString("/") { "${it.name}:${it.capacity}(${it.wins}胜)" } +
                    "；对局时长=${loaded.matchMinutes} 分钟，读秒=${loaded.countdownSeconds} 秒",
            )
        } catch (error: Throwable) {
            active = false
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
        automationSubscription?.close()
        automationSubscription = null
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
        store = null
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
                else -> Unit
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
        account.username in authenticated || account.webAuthenticated(clockNow())

    private fun matchStarted(event: RoomEvent.MatchStarted) {
        val store = store ?: return
        val config = config
        val matchKey = matchKey(event.scope, event.number)
        rounds.clear()
        roundMembers.clear()
        val now = timeSource()
        clock = config?.let { loaded ->
            MatchClock(
                scope = event.scope,
                number = event.number,
                matchKey = matchKey,
                startedAt = now,
                durationMillis = TimeUnit.MINUTES.toMillis(loaded.matchMinutes.toLong()),
                graceUntil = now + TimeUnit.SECONDS.toNanos(ELIMINATION_GRACE_SECONDS),
            )
        }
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
            val target = member.target
            if (account.matchSpend <= 0) {
                rounds[account.username] = RoundDeployment(account.username, 0, "未投入")
                return@forEach
            }
            when (val charge = store.charge(account.username, matchKey, account.matchSpend)) {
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
            }
            if (trigger == null) {
                refund(store, account.username, matchKey, target, scope,
                    "生成 ${config.deployTypeKey} 后仍未出现，本局按 0 投入")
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
     * 引擎判定对局结束：按各自矿井数量结算。
     *
     * 与「全员战败即时结算」「时间到结算」共用同一把幂等键，谁先到谁结算，其余路径自动跳过。
     */
    private fun matchFinished(event: RoomEvent.MatchFinished) {
        val config = config ?: return
        val key = "finished:${matchKey(event.scope, event.number)}"
        if (!settled.add(key)) return
        clock?.settled = true
        val mines = readMines(config)
        if (mines == null) {
            room(event.scope, "搜打撤：无法读取矿井归属，本局未发放金币。", MessageColor.RED)
            clearRound()
            return
        }
        settleRound(
            scope = event.scope,
            matchKey = matchKey(event.scope, event.number),
            participants = (event.winners + event.losers).mapNotNull(::memberFor),
            winners = event.winners.mapNotNull { memberFor(it)?.username }.toSet(),
            mines = mines,
            zeroLoserMines = false,
            headline = "搜打撤结算",
        )
    }

    /** 读不到矿井就返回 null：宁可本局不发金币，也不猜归属。 */
    private fun readMines(config: ExtractionConfig): Map<Int, Int>? =
        when (val result = gameplay.readUnits(UnitQuery(limit = UnitQuery.MAX_LIMIT))) {
            is UnitQueryResult.Available -> countMines(result.snapshot.units, config.extractorTypes)
            is UnitQueryResult.Rejected -> {
                logger?.warning("搜打撤读取矿井失败：${failureText(result.reason)}")
                null
            }
        }

    /**
     * 统一发奖：按账号发奖、记胜场、在线已登录的当场入账。
     *
     * [zeroLoserMines] 为真时败方矿井作废（全员战败的即时结算），否则各算各的矿井。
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
        val report = mutableListOf<String>()
        participants.distinctBy { it.username }.forEach { member ->
            val account = store.account(member.username) ?: return@forEach
            val won = member.username in winners
            if (won) store.recordWin(account.username, matchKey)
            val mineCount = if (zeroLoserMines && !won) 0 else mines[member.slot] ?: 0
            val reward = mineCount.toLong() * config.mineRewardCoins
            when (val result = store.award(account.username, matchKey, reward)) {
                is AwardResult.Awarded -> {
                    // 已登录的玩家当场入账，未登录的先攒在待结算。
                    val settledNow = if (onlineAuthenticated(account)) {
                        store.settle(account.username)
                    } else {
                        null
                    }
                    val after = (settledNow as? SettleResult.Settled)?.account ?: result.account
                    report += buildString {
                        append(member.name).append('：')
                        if (won) append("胜利，")
                        append("占据 ").append(mineCount).append(" 个矿井，获得 ").append(reward).append(" 金币")
                        if (zeroLoserMines && !won) append("（战败，矿井作废）")
                        append("（").append(after.rank).append(" 资金 ").append(after.coins).append('/')
                            .append(after.capacity).append("，待结算 ").append(after.pending)
                        if (after.canPromote) append("，胜场已够可 .login 升级")
                        append("）")
                    }
                }
                is AwardResult.AlreadySettled -> Unit
                AwardResult.Missing -> Unit
            }
        }
        room(
            scope,
            if (report.isEmpty()) "$headline：本局没有已绑定账号的玩家参与结算。"
            else "$headline：\n" + report.joinToString("\n"),
            MessageColor.CYAN,
        )
        clearRound()
    }

    /**
     * 宿主房间循环回调（约每秒 10 次）。这里驱动对局计时、播报、读秒与全员战败判定。
     *
     * 只有 [MatchClock] 存在（本局已由本插件记账开局）时才动作，且必须同一 scope。
     */
    private fun onRoomTick(snapshot: AutomationSnapshot) {
        if (!active) return
        val clock = clock ?: return
        if (clock.settled || snapshot.scope != clock.scope) return
        val config = config ?: return
        val now = timeSource()
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(now - clock.startedAt)
        val remainingMillis = if (clock.durationMillis > 0) clock.durationMillis - elapsedMillis else Long.MAX_VALUE
        announceRemaining(clock, config, remainingMillis)
        if (clock.durationMillis > 0 && remainingMillis <= 0) {
            finishByTime(clock, config)
            return
        }
        detectElimination(clock, config, now)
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

    /**
     * 时间到：按当前矿井数量结算。
     *
     * 宿主目前没有给插件「主动结束对局」的能力，所以这一局在引擎侧仍可能打完；
     * 之后的 MatchFinished 会因为同一把幂等键被跳过，不会二次发奖。
     */
    private fun finishByTime(clock: MatchClock, config: ExtractionConfig) {
        if (!claimSettlement(clock)) return
        val mines = readMines(config)
        if (mines == null) {
            room(clock.scope, "搜打撤：时间到，但无法读取矿井归属，本局未发放金币。", MessageColor.RED)
            clearRound()
            return
        }
        settleRound(
            scope = clock.scope,
            matchKey = clock.matchKey,
            participants = roundMembers.values.toList(),
            winners = emptySet(),
            mines = mines,
            zeroLoserMines = false,
            headline = "搜打撤时间到（${config.matchMinutes} 分钟）",
        )
    }

    /**
     * 只剩一方存活就立刻结算：胜者只算矿井数量，败者矿井作废。
     *
     * 判定要满足三条，避免开局单位还没落地时误判：过了开局宽限期、每个参赛者都至少
     * 被见过一次存活、连续两次采样都只剩同一方。
     */
    private fun detectElimination(clock: MatchClock, config: ExtractionConfig, now: Long) {
        if (!config.settleOnElimination) return
        if (roundMembers.size < 2) return
        if (now < clock.graceUntil) return
        val lastPoll = clock.lastPoll
        if (lastPoll != null && now - lastPoll < TimeUnit.MILLISECONDS.toNanos(ELIMINATION_POLL_MILLIS)) return
        clock.lastPoll = now
        val snapshot = when (val result = gameplay.readUnits(UnitQuery(limit = UnitQuery.MAX_LIMIT))) {
            is UnitQueryResult.Available -> result.snapshot
            // 限流或读取失败都不猜，下一轮再判。
            is UnitQueryResult.Rejected -> return
        }
        val aliveSlots = snapshot.units.asSequence()
            .filter { !it.dead && it.ownerSlot != null }
            .mapNotNull { it.ownerSlot }
            .toSet()
        roundMembers.values.forEach { member -> if (member.slot in aliveSlots) clock.everAlive += member.slot }
        val aliveMembers = roundMembers.values.filter { it.slot in aliveSlots }
        if (aliveMembers.size != 1 || !roundMembers.values.all { it.slot in clock.everAlive }) {
            clock.candidateSlot = null
            return
        }
        val winner = aliveMembers.first()
        if (clock.candidateSlot != winner.slot) {
            clock.candidateSlot = winner.slot
            return
        }
        if (!claimSettlement(clock)) return
        settleRound(
            scope = clock.scope,
            matchKey = clock.matchKey,
            participants = roundMembers.values.toList(),
            winners = setOf(winner.username),
            mines = countMines(snapshot.units, config.extractorTypes),
            zeroLoserMines = true,
            headline = "搜打撤：${winner.name} 消灭了所有对手，立刻结算",
        )
    }

    /** 一局只结算一次：即时结算与 MatchFinished 共用这把键。 */
    private fun claimSettlement(clock: MatchClock): Boolean {
        if (clock.settled) return false
        clock.settled = true
        return settled.add("finished:${clock.matchKey}")
    }

    private fun clearRound() {
        roundMembers.clear()
        rounds.clear()
        clock = null
    }

    private fun memberFor(participant: ResultParticipant): RoundMember? =
        roundMembers.values.firstOrNull { it.participantId == participant.participantId }
            ?: roundMembers.values.firstOrNull { it.slot == participant.slot }

    private fun countMines(units: List<UnitView>, extractorTypes: Set<String>): Map<Int, Int> {
        val counts = LinkedHashMap<Int, Int>()
        units.asSequence()
            .filter { !it.dead && it.ownerSlot != null && it.typeKey in extractorTypes }
            .forEach { unit -> counts[unit.ownerSlot!!] = (counts[unit.ownerSlot!!] ?: 0) + 1 }
        return counts
    }

    /**
     * 开局名单到账号的解析顺序：先按客户端指纹（主路径），再退回一次性绑定码建立的关系。
     * 绑定码路径留在换机（指纹变化）时使用。
     */
    private fun resolveMemberAccount(
        store: AccountStore,
        scope: MessageScope,
        member: RoomMember,
    ): AccountView? {
        member.clientFingerprint?.let { uuid ->
            store.accountByUuid(uuid)?.let { return it }
            // 人满自动开可能在最后一个人进服的瞬间就开局，PlayerJoined 未必先到；
            // 这里按开局名册补建档，避免这名玩家整局不记账、领不到结算。
            store.ensurePlayer(uuid, member.name)?.let { account ->
                logger?.info("搜打撤在开局名册里补建账号：${account.username} slot=${member.slot}")
                return account
            }
        }
        val bound = store.boundAccounts(scope.sessionId).firstOrNull {
            it.boundPlayer?.playerId == member.target.playerId
        }
        if (bound == null) {
            logger?.warning("搜打撤跳过没有账号的开局成员：${member.name} slot=${member.slot}")
        }
        return bound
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

        /** 开局后这段时间内不判全员战败：单位落地、读取都可能有延迟。 */
        const val ELIMINATION_GRACE_SECONDS = 20L

        /** 存活轮询间隔：宿主每插件每秒只给 10 次单位查询，必须给部署查询留余量。 */
        const val ELIMINATION_POLL_MILLIS = 1_000L
    }
}
