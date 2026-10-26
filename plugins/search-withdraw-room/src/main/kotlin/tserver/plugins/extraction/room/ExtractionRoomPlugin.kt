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
import tserver.api.RoomMember
import tserver.api.RoomMessage
import tserver.api.RoomPhase
import tserver.api.TextArgument
import tserver.api.TextArgumentType
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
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
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.logging.Level

/**
 * 搜打撤房间测试插件。
 *
 * 身份链：玩家进服 → 客户端指纹（packet 110 的 networkClientId）定位账号 → 没有就自动建「游民」。
 * 指纹只是标识不是凭据，所以花金币前必须 `sw register <密码>` 设密码，之后每次进服用 `sw login <密码>`。
 * 铁锈战争没有固定等待房，注册只能这样由玩家在游戏内自己完成。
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
    private val loginAttempts = LinkedHashMap<String, Attempts>()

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
                "搜打撤房间插件已启用；Deploy=${loaded.deployTypeKey}，Action=${loaded.actionPrefix + "{1..10}"}，" +
                    "军衔档位=" + loaded.ranks.joinToString("/") { "${it.name}:${it.capacity}" },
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
        loginAttempts.clear()
        messages = null
        gameplay = PluginGameplay.Unsupported
        store = null
        config = null
    }

    private fun registerCommands(commands: PluginCommands, store: AccountStore, config: ExtractionConfig) {
        registrations += commands.register(PluginCommand(
            name = "sw register",
            description = "注册搜打撤账号：给当前客户端身份设置密码并晋升为${config.memberRank.name}",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("搜打撤注册", "搜打撤 注册"),
            arguments = listOf(TextArgument(
                name = "密码",
                purpose = "8–128 位、不含空格；换机后凭它取回账号",
                example = "myPassword123",
            )),
            examples = listOf("sw register myPassword123"),
        )) { call -> register(store, config, call) }

        registrations += commands.register(PluginCommand(
            name = "sw login",
            description = "用密码登录当前客户端身份对应的搜打撤账号",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("搜打撤登录", "搜打撤 登录"),
            arguments = listOf(TextArgument(
                name = "密码",
                purpose = "注册时设置的密码",
                example = "myPassword123",
            )),
            examples = listOf("sw login myPassword123"),
        )) { call -> login(store, call) }

        registrations += commands.register(PluginCommand(
            name = "sw logout",
            description = "退出当前连接的搜打撤登录状态",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("搜打撤登出", "搜打撤 登出"),
            examples = listOf("sw logout"),
        )) { call -> logout(call) }

        registrations += commands.register(PluginCommand(
            name = "sw bind",
            description = "换机后可用一次性绑定码把当前游戏连接指向已有账号",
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
            description = "查看搜打撤账号、军衔、金币、滞纳、投入与本局部署状态",
            access = CommandAccess.EVERYONE,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("搜打撤状态", "搜打撤 状态"),
            examples = listOf("sw status"),
        )) { call -> status(store, config, call) }

        registrations += commands.register(PluginCommand(
            name = "sw unlink",
            description = "解除当前游戏连接与已有账号的绑定",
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
                TextArgument(name = "用户名", purpose = "账号别名，sw status 里可见", example = "tester"),
                TextArgument(
                    name = "金币",
                    type = TextArgumentType.NON_NEGATIVE_INTEGER,
                    purpose = "本次发放数量",
                    example = "20",
                ),
            ),
            examples = listOf("sw grant tester 20"),
        )) { call -> grant(store, call) }

        registrations += commands.register(PluginCommand(
            name = "sw rank",
            description = "测试服控制台：设置账号军衔（余额容量随军衔变化）",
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
            examples = listOf("sw rank tester 队长"),
        )) { call -> rank(store, call) }
    }

    private fun register(store: AccountStore, config: ExtractionConfig, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("注册只能在游戏内由真实玩家执行。")
        val uuid = player.uuid
            ?: return rejected("服务器没有收到你的客户端身份，暂时不能注册；请更换客户端或稍后重试。")
        if (checkConflict(uuid, player.id)) {
            return rejected("检测到同一客户端身份同时在线，请关闭另一个客户端后重新进入房间。")
        }
        val password = call.argument("密码")?.trim().orEmpty()
        if (password.isEmpty()) return rejected("请输入密码：sw register <密码>")
        return when (val result = store.register(uuid, player.name, password)) {
            is RegisterResult.Created -> {
                player.authenticated = true
                player.username = result.account.username
                accepted(
                    "注册成功：${result.account.rank}，账号 ${result.account.username}，" +
                        "余额 ${result.account.coins}/${result.account.capacity}。" +
                        "下次进服用 sw login <密码> 登录。",
                )
            }
            RegisterResult.AlreadyExists -> rejected("该客户端已注册过账号，请使用 sw login <密码> 登录。")
            RegisterResult.Full -> rejected("测试服账号数量已达上限 ${config.maxAccounts}。")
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
        if (password.isEmpty()) return rejected("请输入密码：sw login <密码>")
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
                accepted(
                    "登录成功：${result.account.rank} ${result.account.displayName}，" +
                        "账号 ${result.account.username}，余额 ${result.account.coins}/${result.account.capacity}。",
                )
            }
            LoginResult.Invalid -> {
                attempts.failures += 1
                if (attempts.failures >= MAX_LOGIN_FAILURES) {
                    attempts.failures = 0
                    attempts.blockedUntil = now + TimeUnit.SECONDS.toNanos(LOGIN_BLOCK_SECONDS)
                }
                rejected("登录失败：密码错误，或该客户端还没有设置密码（先用 sw register）。")
            }
        }
    }

    private fun logout(call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("登出只能在游戏内由真实玩家执行。")
        val hasPassword = store?.hasPassword(player.uuid.orEmpty()) == true
        player.authenticated = !hasPassword
        return success(
            if (hasPassword) "已登出。重新投入金币前请先 sw login <密码>。"
            else "当前是未设密码的游民账号，无需登出；使用 sw register <密码> 提升余额上限。",
        )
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
                accepted(
                    "绑定成功：账号 ${result.account.username}（${result.account.rank}），" +
                        "余额 ${result.account.coins}/${result.account.capacity}。" +
                        "使用 sw spend <0..${config?.maxSpend ?: 10}> 设置下一局投入。",
                )
            }
            BindResult.ExpiredCode -> rejected("绑定码已过期，请在网页重新生成。")
            BindResult.InvalidCode -> rejected("绑定码无效，或已经被使用。")
        }
    }

    private fun spend(store: AccountStore, config: ExtractionConfig, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("投入设置只能在游戏内由真实玩家执行。")
        val account = currentAccount(store, player)
            ?: return rejected("当前连接还没有账号；请先 sw register <密码>。")
        if (!player.authenticated) {
            return rejected("请先 sw login <密码> 登录后再设置投入。")
        }
        val coins = call.argument("金币")?.toIntOrNull()
            ?: return rejected("金币数必须是整数。")
        if (coins !in 0..config.maxSpend) return rejected("金币数必须在 0..${config.maxSpend}。")
        if (coins > account.coins) {
            return rejected(
                "余额不足：当前 ${account.coins} 金币（${account.rank} 上限 ${account.capacity}）。",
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
                "搜打撤测试模式：初始金币=${config.startingCoins}，单局最多投入=${config.maxSpend}，" +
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
            append("账号 ").append(account.username).append("（").append(account.rank).append("）")
            append("：金币 ").append(account.coins).append("/").append(account.capacity)
            if (account.overflow > 0) {
                append("，滞纳 ").append(account.overflow).append("/").append(config.overflowCap)
                append("（晋升后回流）")
            }
            append("，下一局投入 ").append(account.matchSpend).append(" 金币")
            append(if (account.hasPassword) "，已设密码" else "，未设密码（sw register）")
            append(if (player.authenticated) "，已登录" else "，未登录（sw login）")
            if (round != null) {
                append("；本局投入 ").append(round.coins).append(" 金币（").append(round.status).append("）")
            }
        })
    }

    private fun unlink(store: AccountStore, call: CommandCall): CommandResponse {
        val player = livePlayer(call) ?: return rejected("解绑只能在游戏内由真实玩家执行。")
        val account = currentAccount(store, player)
            ?: return rejected("当前连接没有已绑定账号。")
        store.unlink(account.username)
        player.authenticated = !account.hasPassword
        return success("已解除账号 ${account.username} 的绑定。")
    }

    private fun grant(store: AccountStore, call: CommandCall): CommandResponse {
        val username = call.argument("用户名")?.trim().orEmpty()
        val coins = call.argument("金币")?.toLongOrNull()
            ?: return rejected("金币数必须是非负整数。")
        val account = store.grant(username, coins)
            ?: return rejected("找不到账号 $username。")
        return success("已给 ${account.username} 发放 $coins 金币；当前 ${account.coins}/${account.capacity}。")
    }

    private fun rank(store: AccountStore, call: CommandCall): CommandResponse {
        val username = call.argument("用户名")?.trim().orEmpty()
        val rankName = call.argument("军衔")?.trim().orEmpty()
        return when (val result = store.promote(username, rankName)) {
            is PromoteResult.Promoted -> success(
                "${result.account.username}：${result.previousRank} → ${result.account.rank}，" +
                    "余额 ${result.account.coins}/${result.account.capacity}" +
                    if (result.account.overflow > 0) "，滞纳 ${result.account.overflow}" else "",
            )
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
                is RoomEvent.PlayerLeft -> players.remove(event.player.target.playerId)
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
            player.authenticated = false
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
        player.authenticated = !account.hasPassword

        direct(player.target, scope, "欢迎 ${account.rank} ${member.name} 介入战局!", MessageColor.CYAN)
        when {
            !account.hasPassword -> direct(
                player.target,
                scope,
                "提示：使用 sw register <密码> 注册为${config.memberRank.name}，" +
                    "余额上限 ${account.capacity} → ${config.memberRank.capacity}。",
                MessageColor.GREEN,
            )
            !player.authenticated -> direct(
                player.target,
                scope,
                "提示：账号 ${account.username} 已注册，请使用 sw login <密码> 登录后才会扣款出兵。",
                MessageColor.GREEN,
            )
        }
    }

    private fun matchStarted(event: RoomEvent.MatchStarted) {
        val store = store ?: return
        val config = config ?: return
        val matchKey = matchKey(event.scope, event.number)
        rounds.clear()
        roundParticipants.clear()
        event.players.forEach { member ->
            val account = resolveMemberAccount(store, event.scope, member) ?: return@forEach
            val participantId = member.participantId
            if (participantId.isNullOrBlank()) {
                logger?.warning("搜打撤跳过缺少参赛身份的账号：${account.username} player=${member.target.playerId}")
                return@forEach
            }
            roundParticipants[account.username] = participantId
            val target = member.target
            val live = players[member.target.playerId]
            val authByBinding = account.boundPlayer?.let {
                it.sessionId == event.scope.sessionId && it.playerId == member.target.playerId
            } == true
            val authenticated = when {
                authByBinding -> true
                live == null -> !account.hasPassword
                member.clientFingerprint != null && live.uuid != null ->
                    live.authenticated && live.uuid == member.clientFingerprint
                else -> live.authenticated
            }
            if (!authenticated) {
                rounds[account.username] = RoundDeployment(account.username, 0, "未登录，按 0 投入")
                direct(
                    target,
                    event.scope,
                    "搜打撤：账号 ${account.username} 未登录，本局按 0 投入。请使用 sw login <密码> 登录。",
                    MessageColor.RED,
                )
                return@forEach
            }
            if (account.matchSpend <= 0) {
                rounds[account.username] = RoundDeployment(account.username, 0, "未投入")
                return@forEach
            }
            when (val charge = store.charge(account.username, matchKey, account.matchSpend)) {
                is ChargeResult.Insufficient -> {
                    rounds[account.username] = RoundDeployment(account.username, 0, "金币不足，按 0 投入")
                    direct(
                        target,
                        event.scope,
                        "搜打撤：金币不足（余额 ${charge.account.coins}，需要 ${account.matchSpend}），本局按 0 投入开战。",
                        MessageColor.RED,
                    )
                }
                is ChargeResult.AlreadyCharged, is ChargeResult.AlreadyRefunded -> Unit
                ChargeResult.Missing -> Unit
                is ChargeResult.Charged ->
                    deploy(event.scope, target, member.slot, charge.account, charge.amount, matchKey)
            }
        }
        if (config.ranks.isEmpty()) logger?.warning("搜打撤军衔配置为空")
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
        member.clientFingerprint?.let { uuid -> store.accountByUuid(uuid)?.let { return it } }
        val bound = store.boundAccounts(scope.sessionId).firstOrNull {
            it.boundPlayer?.playerId == member.target.playerId
        }
        if (bound == null) {
            logger?.warning("搜打撤跳过没有账号的开局成员：${member.name} slot=${member.slot}")
        }
        return bound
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
            val account = accountForParticipant(store, participant) ?: return@forEach
            val mineCount = counts[participant.slot] ?: 0
            val reward = mineCount.toLong() * config.mineRewardCoins
            when (val result = store.award(account.username, matchKey(event.scope, event.number), reward)) {
                is AwardResult.Awarded -> {
                    report += "${participant.name}：占据 $mineCount 个矿井，获得 $reward 金币" +
                        "（${result.account.rank} 余额 ${result.account.coins}/${result.account.capacity}" +
                        (if (result.account.overflow > 0) "，滞纳 ${result.account.overflow}" else "") + "）"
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

    private fun accountForParticipant(store: AccountStore, participant: ResultParticipant): AccountView? {
        val username = roundParticipants.entries.firstOrNull { it.value == participant.participantId }?.key
            ?: return null
        return store.account(username)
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
    }
}
