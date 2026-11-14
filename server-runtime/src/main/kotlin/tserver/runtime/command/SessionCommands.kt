package tserver.runtime.command

import tserver.runtime.toApiAuthenticatedAccount

import tserver.game.EnginePhase
import tserver.game.LobbyOperationKind
import tserver.game.MessageAppearance
import tserver.game.MessageConnectionRef
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.MessageLane
import tserver.runtime.message.MessageSender
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import java.util.logging.Logger
import tserver.runtime.GameSession
import tserver.runtime.toPublicStartAttempt
import tserver.runtime.gameplay.PluginGameplayAdapter

/** 每会话一个实例。submit/drain 由会话编排器调用，不从网络回调查询引擎。 */
class SessionCommands private constructor(
    private val session: GameSession,
    private val messages: SessionMessages,
    private val ownsMessages: Boolean,
    private val debugPolicy: DebugCommandPolicy,
) : AutoCloseable {
    constructor(session: GameSession, debugPolicy: DebugCommandPolicy = DebugCommandPolicy()) :
        this(session, SessionMessages(SessionMessageTransport(session)), true, debugPolicy)
    constructor(session: GameSession, messages: SessionMessages, debugPolicy: DebugCommandPolicy = DebugCommandPolicy()) :
        this(session, messages, false, debugPolicy)

    private val callbackTiming = tserver.runtime.CallbackTiming(Logger.getLogger(SessionCommands::class.java.name))
    private val replies: MessageSender = messages.sender("core-commands", MessageGrants(direct = true), MessageLane.CORE)
    private val connectionReplies = mutableMapOf<MessageConnectionRef, MessageSender>()
    val registry = CommandRegistry()
    internal fun pluginIoScope(): tserver.runtime.io.IoScope {
        val report = session.report()
        return tserver.runtime.io.IoScope(
            room = report.sessionId.value.takeIf { report.phase != EnginePhase.DESTROYED },
            generation = report.generation.value.takeIf { report.phase == EnginePhase.IN_MATCH },
            epoch = report.epoch.value.takeIf { report.phase == EnginePhase.IN_MATCH })
    }
    private val automation = mutableListOf<tserver.runtime.room.PluginRoomAutomationAdapter>()

    internal class AutomationBoundary internal constructor(
        internal val callbacks: List<Pair<tserver.runtime.room.PluginRoomAutomationAdapter, Long>>,
    )
    internal fun captureAutomationBoundary(): AutomationBoundary = AutomationBoundary(
        automation.toList().mapNotNull { adapter -> adapter.captureObserver()?.let { adapter to it } })

    /** 在通知阶段之后使用同轮快照驱动插件，所有回调仍在唯一会话线程。 */
    fun observePlugins(snapshot: tserver.game.MatchSnapshot, confirmedScope: tserver.api.MessageScope? = null) =
        observePlugins(snapshot, confirmedScope, captureAutomationBoundary())

    internal fun observePlugins(snapshot: tserver.game.MatchSnapshot, confirmedScope: tserver.api.MessageScope?, boundary: AutomationBoundary) {
        val coordinator = session.automationCoordinator
        val ownsBoundary = coordinator.idle
        if (ownsBoundary) coordinator.begin(snapshot)
        try {
            boundary.callbacks.forEach { (adapter, revision) -> adapter.observeCaptured(snapshot, confirmedScope, revision) }
            if (ownsBoundary) {
                coordinator.executeLobby()
                coordinator.executeLifecycle()
            }
        } finally { if (ownsBoundary && !coordinator.idle) coordinator.abort() }
    }

    /** Creation-time check against the opened backend, never an inferred class/DTO capability. */
    internal fun configureLobbyWriters(selection: tserver.runtime.room.RoomWriteSelection) {
        if (selection.owners.isNotEmpty()) {
            val supported = session.lobbyOperationSupport()
            val domains: List<Triple<String, String?, Set<LobbyOperationKind>>> = listOf(
                // Retain the original teams/settings contract; new optional actions stay per-operation capabilities.
                Triple("teams", selection.teams, setOf(LobbyOperationKind.SET_TEAM, LobbyOperationKind.MOVE_PLAYER,
                    LobbyOperationKind.SET_TEAMS_LOCKED)),
                Triple("settings", selection.settings, setOf(LobbyOperationKind.UPDATE_SETTINGS)),
                Triple("members", selection.members, setOf(LobbyOperationKind.ADD_AI, LobbyOperationKind.REMOVE_AI)),
                Triple("moderation", selection.moderation, setOf(LobbyOperationKind.KICK_PLAYER)),
            )
            domains.filter { it.second != null }.forEach { (domain, _, required) ->
                val missing = required - supported
                check(missing.isEmpty()) {
                    "Lobby writer domain $domain is unsupported by this backend; missing=" + missing.map { it.name }.sorted().joinToString(",")
                }
            }
        }
        session.automationCoordinator.configure(selection)
    }

    internal fun supportsNativeLobbyGate(): Boolean = session.supportsNativeLobbyGate()

    internal fun matchStartDiagnostic() = session.report().startAttempt?.toPublicStartAttempt()

    /** Owner-thread immutable metadata only; no engine sampling, plugin calls or receipt drains. */
    internal fun lobbyAutomationDiagnosticSnapshot() = session.automationCoordinator.diagnosticSnapshot()

    internal fun pluginRoomAutomation(owner: String, active: () -> Boolean): tserver.api.PluginRoomAutomation =
        tserver.runtime.room.PluginRoomAutomationAdapter(owner, session, active)
            .also { automation += it }
    private val adminMessages: AdminMessageCommands
    private val pluginPermissions = mutableMapOf<String, tserver.api.CommandAccess>()
    private val permissions = CommandPermissionPolicy { invocation, permission ->
        when (val source = invocation.source) {
            CommandSource.Console -> true
            is CommandSource.Player -> {
                val snapshot = session.snapshot()
                val online = snapshot.players.any {
                    it.id == source.id && it.remoteHuman && it.connected && it.ai != true &&
                        it.generation == snapshot.generation
                }
                online && when (permission) {
                    "tserver.command.help", "tserver.room.view", "tserver.room.map.list",
                    "tserver.room.players.view" -> true
                    "tserver.room.map.set", "tserver.room.kick", "tserver.room.removeai",
                    "tserver.room.settings", "tserver.room.player.manage", "tserver.room.ai.manage",
                    "tserver.room.message" ->
                        snapshot.controller == source.id
                    else -> when (pluginPermissions[permission]) {
                        tserver.api.CommandAccess.EVERYONE -> true
                        tserver.api.CommandAccess.ROOM_CONTROLLER -> snapshot.controller == source.id
                        tserver.api.CommandAccess.DEBUG -> debugPolicy.allowRoomController && snapshot.controller == source.id
                        else -> false
                    }
                }
            }
        }
    }
    private val guard = object : CommandExecutionGuard {
        override fun rejection(invocation: CommandInvocation): CommandMessage? {
            val report = session.report()
            return when {
            report.phase == EnginePhase.DESTROYED -> CommandMessage(CommandStatus.STALE, "服务端已关闭")
            invocation.scope == null || invocation.scope != CommandScope(report.sessionId, report.generation) ->
                CommandMessage(CommandStatus.STALE, "会话或对局代次已过期，请重新输入")
            else -> null
            }
        }
        override fun rejection(invocation: CommandInvocation, definition: CommandDefinition): CommandMessage? {
            rejection(invocation)?.let { return it }
            if (definition.phases.isEmpty() || session.phase() in definition.phases) return null
            val where = definition.phases.joinToString("或") {
                if (it == EnginePhase.IN_MATCH) "对局内" else "战役室内"
            }
            return CommandMessage(CommandStatus.DENIED, "${definition.name}不可用：该命令只能在${where}使用。")
        }
    }
    val dispatcher = CommandDispatcher(registry, permissions, guard, CommandRateLimit())

    private class InputObserver(val owner: String, val active: () -> Boolean,
        val listener: tserver.api.PlayerCommandInputListener)
    private val inputObservers = mutableListOf<InputObserver>()
    private val inputThread = Thread.currentThread()
    private var inputSequence = 0L

    private fun observeInput(input: tserver.game.PlayerTextCommand): Long {
        check(Thread.currentThread() === inputThread)
        val sequence = ++inputSequence
        if (input.rawText.length > 1024) return sequence
        val snapshot = session.snapshot()
        if (input.sessionId != snapshot.sessionId || input.generation != snapshot.generation) return sequence
        val player = snapshot.players.singleOrNull { it.id == input.player && it.connected && it.remoteHuman && it.ai != true }
            ?: return sequence
        // Input is a connection fact; requiring an account is the consumer business policy.
        val account = player.authenticatedAccount.toApiAuthenticatedAccount()
        val target = session.messageSnapshot()?.recipients?.singleOrNull { it.player == player.id }?.let {
            tserver.api.MessageTarget(it.sessionId.value, it.instanceId, it.player.value)
        } ?: return sequence
        val actor = tserver.api.CommandActor(player.id.value, player.name.orEmpty(), player.slot,
            (player.team as? tserver.game.LobbyTeam.Fixed)?.index, snapshot.controller == player.id, target,
            player.participantId?.value, player.clientFingerprint, account)
        val event = tserver.api.PlayerCommandInput(actor, input.rawText, sequence, input.historyComplete)
        inputObservers.toList().forEach { observer ->
            if (observer in inputObservers && observer.active()) try {
                callbackTiming.measure("plugin "+observer.owner+" raw input") { observer.listener.onInput(event) }
            } catch (error: Exception) { logger.log(java.util.logging.Level.WARNING, "Plugin raw input observer failed: "+observer.owner, error) }
        }
        return sequence
    }

    fun submitPlayer(input: tserver.game.PlayerTextCommand): CommandMessage {
        val sequence = observeInput(input)
        if (!input.dispatchCommand) {
            return CommandMessage(CommandStatus.SUCCESS, "")
        }
        return dispatcher.submit(input.text, playerInvocation(input, sequence))
    }

    internal fun submitPlayer(input: tserver.game.PlayerTextCommand, boundary: CommandDispatcher.Boundary): CommandMessage {
        val sequence = observeInput(input)
        if (!input.dispatchCommand) {
            session.completeTextCommand(input, tserver.game.RoomRequestResult.Accepted)
            return CommandMessage(CommandStatus.SUCCESS, "")
        }
        return dispatcher.submitCaptured(input.text, playerInvocation(input, sequence), boundary)
    }

    private fun playerInvocation(input: tserver.game.PlayerTextCommand, sequence: Long): CommandInvocation {
        // Capture the currently authenticated connection at acceptance time. A reply may cross
        // match generations, but can never be redirected to a later reconnect.
        val recipients = session.messageSnapshot()?.recipients.orEmpty()
        connectionReplies.keys.filter { it !in recipients }.forEach {
            connectionReplies.remove(it)?.takeIf { sender -> sender !== replies }?.close()
        }
        val target = recipients.firstOrNull { it.player == input.player }
        val sender = target?.let { connection ->
            connectionReplies.getOrPut(connection) {
                try {
                    messages.sender("core-commands:${connection.instanceId}:${connection.player.value}",
                        MessageGrants(direct = true), MessageLane.CORE)
                } catch (_: IllegalStateException) {
                    // 达到全局发送者上限时使用保留的有界回执通道；不改为公开广播。
                    replies
                }
            }
        }
        return CommandInvocation(CommandSource.Player(input.player), CommandScope(input.sessionId, input.generation),
            CommandReply { message ->
                session.completeTextCommand(input, when (message.status) {
                    CommandStatus.SUCCESS, CommandStatus.ACCEPTED -> tserver.game.RoomRequestResult.Accepted
                    CommandStatus.FAILED -> tserver.game.RoomRequestResult.Unknown(tserver.game.RoomRequestUnknownReason.EXECUTION_UNCERTAIN)
                    CommandStatus.STALE -> tserver.game.RoomRequestResult.Rejected(tserver.game.RejectReason.STALE_GENERATION)
                    else -> tserver.game.RoomRequestResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
                })
                if (target != null && sender != null) enqueueReply(sender, target, message.text)
            }, rawText = input.rawText, inputSequence = sequence,
        )
    }

    /** Compatibility-constructor tests can explicitly drive the private message queue. */
    fun flushMessages(maxFrames: Int = 24): Int = if (ownsMessages) messages.drain(maxFrames) else 0

    private fun enqueueReply(sender: MessageSender, target: MessageConnectionRef, text: String) {
        // 异步插件以空回执完成命令接收，稍后通过私信返回结果。
        if (text.isBlank()) return
        if (text.startsWith("命令帮助 ") && text.contains('\n')) {
            sender.send(target, text.substringBefore('\n'), MessageAppearance.ServerLabel(tserver.game.ChatColor.CYAN))
            enqueueReply(sender, target, text.substringAfter('\n'))
            return
        }
        when (val submission = sender.send(target, text, MessageAppearance.ServerLabel(tserver.game.ChatColor.WHITE))) {
            is tserver.runtime.message.MessageSubmission.Rejected -> logger.warning("命令回执入队失败：${submission.reason}")
            is tserver.runtime.message.MessageSubmission.Accepted -> submission.completion.whenComplete { report, error ->
                if (error != null) logger.warning("命令回执发送失败：${error.javaClass.simpleName}")
                else if (report.failure != null) logger.warning("命令回执发送失败：${report.failure}")
            }
        }
    }

    init {
        registry.register("tserver", command("help") {
            domain = CommandDomain.ROOM
            sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
            text = "命令帮助"
            description = "查看当前来源可用的命令"
            aliases("帮助")
            permission = "tserver.command.help"
            examples("help 2", "help")
            val page = optional("页码", CommandTypes.integer(1), default = 1,
                purpose = "帮助页码，从 1 开始，每页 5 项",
                example = "2")
            execute { context ->
                val commands = registry.visible(context.invocation, permissions).filter {
                    it.phases.isEmpty() || session.phase() in it.phases
                }
                val pages = maxOf(1, (commands.size + 4) / 5)
                val number = context[page]
                if (number > pages) CommandMessage(CommandStatus.INVALID_ARGUMENT, "页码超出范围：1 到 $pages")
                else CommandMessage(CommandStatus.SUCCESS, buildString {
                    append("命令帮助 $number/$pages")
                    commands.drop((number - 1) * 5).take(5).forEach {
                        append('\n').append(it.usage()).append("：").append(it.description)
                    }
                })
            }
        })
        registry.register("tserver", command("status") {
            domain = CommandDomain.ROOM
            sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
            text = "房间状态"
            description = "查看阶段、人数和对局 tick"
            aliases("状态")
            permission = "tserver.room.view"
            examples("status")
            execute {
                val report = session.report()
                val snapshot = session.snapshot()
                val phase = when (report.phase) {
                    EnginePhase.ABSENT -> "未加载"
                    EnginePhase.READY -> "已就绪"
                    EnginePhase.LOBBY -> "战役室"
                    EnginePhase.IN_MATCH -> "对局中"
                    EnginePhase.DESTROYED -> "已关闭"
                }
                CommandMessage(CommandStatus.SUCCESS,
                    "阶段：$phase；人数：${snapshot.players.count { it.connected && it.remoteHuman }}；" +
                        "代次：${report.generation.value}；tick：${report.tick ?: "-"}" +
                        startAttemptStatus(report.startAttempt))
            }
        })
        registerRoomStartCommands(registry, session)
        registerMapCommands(registry, session)
        registerPlayerModerationCommands(registry, session)
        registerAdminLobbyCommands(registry, session)
        adminMessages = AdminMessageCommands(registry, session, messages)
    }

    /** 归属由加载器绑定；插件无法选择其他插件或核心的命名空间。 */
    internal fun pluginCommands(owner: String, active: () -> Boolean): tserver.api.PluginCommands =
        object : tserver.api.PluginCommands {
            override fun observePlayerInput(listener: tserver.api.PlayerCommandInputListener): tserver.api.Registration {
                check(Thread.currentThread() === inputThread && active())
                require(inputObservers.size < 128 && inputObservers.count { it.owner == owner } < 8)
                val observer = InputObserver(owner, active, listener)
                inputObservers.add(observer)
                return tserver.api.Registration {
                    check(Thread.currentThread() === inputThread)
                    inputObservers.remove(observer)
                }
            }
            override fun register(command: tserver.api.PluginCommand, handler: tserver.api.PluginCommandHandler): tserver.api.Registration {
                val spec = command
                check(active()) { "插件已停用" }
                require(spec.phases.isNotEmpty()) { "插件命令必须声明有效阶段" }
                val permissionKey = "plugin:$owner:${spec.name}"
                val definition = tserver.runtime.command.command(spec.name) {
                    // 当前插件命令随房间存活；CONSOLE 访问只限制来源，不授予宿主能力。
                    domain = CommandDomain.ROOM
                    sources = when (spec.access) {
                        tserver.api.CommandAccess.CONSOLE -> setOf(CommandSourceKind.CONSOLE)
                        else -> setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
                    }
                    description = spec.description
                    permission = permissionKey
                    phases = spec.phases.map {
                        when (it) {
                            tserver.api.RoomPhase.LOBBY -> EnginePhase.LOBBY
                            tserver.api.RoomPhase.IN_MATCH -> EnginePhase.IN_MATCH
                        }
                    }.toSet()
                    aliases(*spec.aliases.toTypedArray())
                    if (spec.examples.isNotEmpty()) examples(*spec.examples.toTypedArray())
                    val validation = CommandInvocation(CommandSource.Console, null, CommandReply { })
                    val defaults = mutableMapOf<String, String>()
                    val arguments = spec.arguments.associate { argument ->
                        require(argument.optional || argument.defaultValue == null)
                        require(argument.type == tserver.api.TextArgumentType.TEXT || argument.choices.isEmpty()) {
                            "插件参数不能同时声明选项与类型"
                        }
                        val baseType = when {
                            argument.choices.isNotEmpty() -> CommandTypes.choices(argument.choices.associateWith { it })
                            argument.type == tserver.api.TextArgumentType.INTEGER_SECONDS -> CommandTypes.integerSeconds()
                            argument.type == tserver.api.TextArgumentType.NON_NEGATIVE_INTEGER -> CommandTypes.integer(0)
                            argument.type == tserver.api.TextArgumentType.POSITIVE_INTEGER -> CommandTypes.integer(1)
                            else -> CommandTypes.text
                        }
                        val type = baseType.validatedRawText()
                        fun validate(value: String, what: String) {
                            require(type.parse(value, validation) is ArgumentResult.Value) {
                                "插件参数「${argument.name}」的$what 无效"
                            }
                        }
                        argument.defaultValue?.let {
                            validate(it, "默认值")
                            defaults[argument.name] = it
                        }
                        argument.example?.let { validate(it, "示例") }
                        argument.name to if (argument.optional) optional(argument.name, type,
                            purpose = argument.purpose, example = argument.example ?: type.example)
                        else required(argument.name, type,
                            purpose = argument.purpose, example = argument.example ?: type.example)
                    }
                    execute { context ->
                        check(active()) { "插件已停用" }
                        val executionThread = Thread.currentThread()
                        var callActive = true
                        val call = object : tserver.api.CommandCall {
                            override val rawText get() = context.invocation.rawText
                            override val inputSequence get() = context.invocation.inputSequence
                            override fun argument(name: String): String? = arguments[name]?.let { context[it] }
                                ?: defaults[name]
                            override val actor: tserver.api.CommandActor? = when (val source = context.invocation.source) {
                                CommandSource.Console -> null
                                is CommandSource.Player -> {
                                    val snapshot = session.snapshot()
                                    val player = snapshot.players.firstOrNull {
                                        it.id == source.id && it.generation == snapshot.generation &&
                                            it.connected && it.remoteHuman
                                    }
                                    val target = session.messageSnapshot()?.recipients
                                        ?.firstOrNull { it.player == source.id }
                                        ?.let { connection ->
                                            tserver.api.MessageTarget(
                                                connection.sessionId.value,
                                                connection.instanceId,
                                                connection.player.value,
                                            )
                                        }
                                    player?.let {
                                        tserver.api.CommandActor(
                                            playerId = it.id.value,
                                            name = it.name.orEmpty(),
                                            slot = it.slot,
                                            team = (it.team as? tserver.game.LobbyTeam.Fixed)?.index,
                                            controller = snapshot.controller == it.id,
                                            target = target,
                                            participantId = it.participantId?.value,
                                            clientFingerprint = it.clientFingerprint,
                                            authenticatedAccount = it.authenticatedAccount.toApiAuthenticatedAccount(),
                                        )
                                    }
                                }
                            }
                            override val room = object : tserver.api.RoomActions {
                                override fun setGamePaused(paused: Boolean): tserver.api.RoomPauseResult {
                                    if (!callActive || !active() || Thread.currentThread() !== executionThread) return tserver.api.RoomPauseResult.STALE
                                    val scope = context.invocation.scope ?: return tserver.api.RoomPauseResult.STALE
                                    if (scope.sessionId != session.report().sessionId) return tserver.api.RoomPauseResult.STALE
                                    val actor = when (val source = context.invocation.source) {
                                        CommandSource.Console -> tserver.game.RoomActor.Server
                                        is CommandSource.Player -> tserver.game.RoomActor.Player(source.id)
                                    }
                                    return when (session.requestGamePause(actor, scope.generation, paused)) {
                                        tserver.game.GamePauseResult.APPLIED -> tserver.api.RoomPauseResult.APPLIED
                                        tserver.game.GamePauseResult.WRONG_PHASE -> tserver.api.RoomPauseResult.WRONG_PHASE
                                        tserver.game.GamePauseResult.NOT_ALLOWED -> tserver.api.RoomPauseResult.NOT_ALLOWED
                                        tserver.game.GamePauseResult.STALE -> tserver.api.RoomPauseResult.STALE
                                        tserver.game.GamePauseResult.UNSUPPORTED -> tserver.api.RoomPauseResult.UNAVAILABLE
                                        tserver.game.GamePauseResult.UNKNOWN -> tserver.api.RoomPauseResult.UNKNOWN
                                    }
                                }
                                override fun requestReturnToLobby(delaySeconds: Int): tserver.api.RoomReturnResult {
                                    if (!callActive || !active() || Thread.currentThread() !== executionThread) return tserver.api.RoomReturnResult.STALE
                                    val scope = context.invocation.scope ?: return tserver.api.RoomReturnResult.STALE
                                    if (scope.sessionId != session.report().sessionId) return tserver.api.RoomReturnResult.STALE
                                    val actor = when (val source = context.invocation.source) {
                                        CommandSource.Console -> tserver.game.RoomActor.Server
                                        is CommandSource.Player -> tserver.game.RoomActor.Player(source.id)
                                    }
                                    return when (val result = session.requestReturnToLobby(actor, scope.generation, delaySeconds)) {
                                        tserver.game.OperationResult.Accepted -> tserver.api.RoomReturnResult.ACCEPTED
                                        is tserver.game.OperationResult.Rejected -> when (result.reason) {
                                            tserver.game.RejectReason.NOT_AUTHORIZED -> tserver.api.RoomReturnResult.NOT_ALLOWED
                                            tserver.game.RejectReason.STALE_GENERATION -> tserver.api.RoomReturnResult.STALE
                                            tserver.game.RejectReason.UNSUPPORTED -> tserver.api.RoomReturnResult.UNAVAILABLE
                                            tserver.game.RejectReason.INVALID_ARGUMENT -> tserver.api.RoomReturnResult.INVALID_ARGUMENT
                                            tserver.game.RejectReason.INVALID_STATE, tserver.game.RejectReason.DESTROYED -> tserver.api.RoomReturnResult.WRONG_PHASE
                                            else -> tserver.api.RoomReturnResult.FAILED
                                        }
                                    }
                                }

                            }
                        }
                        val response = try { callbackTiming.measure("plugin $owner command") { handler.execute(call) } } finally { callActive = false }
                        CommandMessage(when (response.status) {
                            tserver.api.ReplyStatus.SUCCESS -> CommandStatus.SUCCESS
                            tserver.api.ReplyStatus.ACCEPTED -> CommandStatus.ACCEPTED
                            tserver.api.ReplyStatus.REJECTED -> CommandStatus.DENIED
                        }, response.text)
                    }
                }
                val registration = registry.register(owner, definition)
                pluginPermissions[permissionKey] = spec.access
                val closed = java.util.concurrent.atomic.AtomicBoolean()
                return tserver.api.Registration {
                    if (closed.compareAndSet(false, true)) { registration.close(); pluginPermissions.remove(permissionKey) }
                }
            }
        }

    /**
     * 每个插件租约独占一个适配器与 operationId 账本。插件只能看到 api DTO；
     * [owner] 由加载器传入，调用者无法改用其他插件的上下文。
     */
    internal fun pluginGameplay(owner: String, active: () -> Boolean): tserver.api.gameplay.PluginGameplay {
        require(owner.isNotBlank()) { "插件 owner 不能为空" }
        return PluginGameplayAdapter(session, active)
    }

    override fun close() {
        automation.forEach { it.close() }
        automation.clear()
        inputObservers.clear()
        dispatcher.close()
        registry.unregisterOwner("tserver")
        connectionReplies.values.filter { it !== replies }.distinct().forEach { it.close() }
        connectionReplies.clear()
        adminMessages.close()
        replies.close()
        if (ownsMessages) messages.close()
    }

    private fun startAttemptStatus(attempt: tserver.game.MatchStartAttempt?): String {
        if (attempt == null) return ""
        val state = when (attempt.state) {
            tserver.game.MatchStartState.LOADING -> "请求已受理/加载中，尚未确认开局完成"
            tserver.game.MatchStartState.RUNNING -> "引擎已确认运行"
            tserver.game.MatchStartState.FAILED -> "启动失败；START_FAILED_REBUILD_REQUIRED；需由控制台执行 room restart 受控重建，不能直接重试 start"
        }
        return "\n开局尝试 #" + attempt.attemptId + "（代次" + attempt.generation.value + "）" +
            attempt.state.name + "：" + state +
            (attempt.mapId?.let { "；地图=" + safeAdminText(it) } ?: "") +
            (attempt.failureCode?.let { "；失败码=" + it.name } ?: "") +
            (attempt.failureReason?.let { "；原因=" + safeAdminText(it) } ?: "") +
            "；rebuildRequired=" + attempt.rebuildRequired
    }

    private companion object { val logger = Logger.getLogger(SessionCommands::class.java.name) }
}
