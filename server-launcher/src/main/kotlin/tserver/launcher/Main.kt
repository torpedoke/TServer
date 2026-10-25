package tserver.launcher

import tserver.game.EnginePhase
import tserver.game.ChatColor
import tserver.game.LobbyTeam
import tserver.game.MessageAppearance
import tserver.game.MatchGeneration
import tserver.game.MatchSnapshot
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.game.OperationResult.Rejected
import tserver.game.PlayerId
import tserver.game.PlayerView
import tserver.game.RoomActor


import tserver.headless.official115.Official115Adapter
import tserver.runtime.GameSession
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.MessageLane
import tserver.runtime.message.MessageSender
import tserver.runtime.message.MessageSubmission
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import kotlin.system.exitProcess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.net.NetworkInterface

fun main() {
    installLogMirror()
    // 先让引擎进程使用独立的真实工作目录，避免官方相对路径落入项目或玩家安装目录。
    EngineProcess.startIfConfigured()?.let { exitProcess(it) }
    exitProcess(runServer())
}

private fun runServer(): Int {
    println("[宿主] 进程=${ProcessHandle.current().pid()}")
    val publicInfoQueryEnabled = when (val value = System.getenv("TSERVER_PUBLIC_INFO_QUERY")) {
        null, "0", "false" -> false
        "1", "true" -> true
        else -> { System.err.println("TSERVER_PUBLIC_INFO_QUERY 无效：$value"); return 1 }
    }
    val serverDir = ServerDirectory.resolve()
    serverDir?.let { ServerDirectory.prepare(it) }
    val configuration = try { ServerConfiguration.load(serverDir) } catch (error: Exception) {
        System.err.println("服务器配置无效：${error.message}"); return 1
    }
    val commandPrefixes = System.getenv("TSERVER_COMMAND_PREFIXES")?.split(',')?.map { it.trim() }
        ?: listOf(".", "/")
    val lock = Any()
    lateinit var controls: HostConsoleCommands<HostedGameRoom>
    val host = RoomHost {
        HostedGameRoom(Official115Adapter(EngineDirectory.resolve(), publicInfoQueryEnabled,
            serverDir?.resolve("maps"), commandPrefixes, listenPort = configuration.listenPort),
            configuration, serverDir) { controls.install(it.registry) }
    }
    val hostId = java.util.UUID.randomUUID().toString()
    val currentScope = java.util.concurrent.atomic.AtomicReference<tserver.runtime.command.CommandScope?>()
    fun updateScope() {
        val report = host.room?.session?.report()
        // 控制台使用宿主作用域；即便关房后暂时没有会话，也能淘汰旧输入。
        currentScope.set(tserver.runtime.command.CommandScope(
            tserver.game.SessionId("$hostId:${host.revision}:${report?.sessionId?.value.orEmpty()}"),
            report?.generation ?: MatchGeneration(0)))
    }
    var restartRequested = false
    val restartServer: (() -> OperationResult)? = if (EngineProcess.isSupervisedWorker()) {
        { host.shutdown().also { if (it == Accepted) restartRequested = true } }
    } else null
    controls = HostConsoleCommands(host, restartServer) { currentScope.get() }
    val console = ConsoleCommandInput(System.`in`.reader(Charsets.UTF_8), { currentScope.get() })
    val shutdown = Thread({ synchronized(lock) { println("TServer 关闭：${host.shutdown().toChinese()}") } }, "tserver-shutdown")
    Runtime.getRuntime().addShutdownHook(shutdown)
    var exitCode = 0
    try {
        if (synchronized(lock) { host.open() } is Rejected) return 1
        synchronized(lock) { updateScope() }
        if (System.getenv("TSERVER_ONCE") != "1") {
            console.start()
            println("控制台：help 查看当前命令；room help 查看房间命令（无需前缀，兼容 . 和 /）。")
            val idle = CountDownLatch(1)
            while (host.state != HostState.STOPPED) {
                synchronized(lock) {
                    updateScope()
                    repeat(8) {
                        val line = console.poll() ?: return@repeat
                        if (line.scope != currentScope.get()) {
                            println("[命令] 房间或对局已改变，请重新输入命令")
                            return@repeat
                        }
                        val text = consoleCommandText(line.text)
                        val reply = tserver.runtime.command.CommandReply { println("[命令] ${it.text}") }
                        val normalized = controls.normalize(text)
                        if (controls.handles(normalized) || host.state != HostState.OPEN) {
                            controls.dispatcher.submit(normalized, tserver.runtime.command.CommandInvocation(
                                tserver.runtime.command.CommandSource.Console, line.scope, reply))
                        } else {
                            val room = requireNotNull(host.room)
                            val report = room.session.report()
                            room.commands.dispatcher.submit(text, tserver.runtime.command.CommandInvocation(
                                tserver.runtime.command.CommandSource.Console,
                                tserver.runtime.command.CommandScope(report.sessionId, report.generation), reply))
                        }
                    }
                    // 一次只执行一条应用操作，先更新作用域再处理后续输入。
                    controls.dispatcher.drain(1)
                    updateScope()
                    if (host.state == HostState.OPEN) {
                        val room = requireNotNull(host.room)
                        try { room.step() }
                        catch (error: Exception) {
                            if (error is InterruptedException) Thread.currentThread().interrupt()
                            java.util.logging.Logger.getLogger("tserver.launcher")
                                .log(java.util.logging.Level.SEVERE, "房间循环失败，停止当前房间并保留控制台", error)
                            println("房间故障清理：${host.close().toChinese()}；控制台仍可使用 host status、room close、room open、shutdown。")
                            updateScope()
                        }
                    }
                }
                idle.await(100, TimeUnit.MILLISECONDS)
            }
        }
    } finally {
        console.close()
        controls.close()
        val cleanup = synchronized(lock) { host.shutdown() }
        println("服务器清理：${cleanup.toChinese()}")
        if (cleanup is Rejected) exitCode = 1
        try { Runtime.getRuntime().removeShutdownHook(shutdown) } catch (_: IllegalStateException) { }
    }
    return if (restartRequested && exitCode == 0) EngineProcess.RESTART_EXIT_CODE else exitCode
}

/** 每个房间都重新组装所有会话服务，旧插件、消息目标和命令队列不迁入新房。 */
private class HostedGameRoom(
    private val adapter: Official115Adapter,
    private val configuration: ServerConfiguration,
    private val serverDir: java.nio.file.Path?,
    private val configureCommands: (tserver.runtime.command.SessionCommands) -> Unit,
) : HostedRoom {
    val session = GameSession(adapter.ports(), outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION,
        allowControllerReturn = configuration.allowControllerReturn)
    private val cleanup = mutableListOf<AutoCloseable>()
    private lateinit var messages: SessionMessages
    private lateinit var replies: MessageSender
    lateinit var commands: tserver.runtime.command.SessionCommands
        private set
    private lateinit var notifications: tserver.runtime.notification.SessionNotifications
    private var lastController: PlayerId? = null
    private var lastPhase = session.phase()
    private var lastControllerFailure: OperationResult? = null
    private val roster = RoomRosterWatch()
    private val outcomes = MatchOutcomeWatch()
    private var lastEndOperation: Pair<Long, tserver.runtime.SessionEndState>? = null

    override fun open(): OperationResult {
        val loaded = session.load()
        println("引擎加载：${loaded.toChinese()}；当前阶段：${session.phase().toChinese()}")
        if (loaded is Rejected) return loaded
        val opened = session.openLobby()
        println("战役室：${opened.toChinese()}；当前阶段：${session.phase().toChinese()}")
        if (opened is Rejected) return opened
        messages = SessionMessages(SessionMessageTransport(session)).also { cleanup += it }
        replies = messages.sender("core-replies", MessageGrants(direct = true), MessageLane.CORE).also { cleanup += it }
        commands = tserver.runtime.command.SessionCommands(session, messages).also { cleanup += it }
        // 先注册宿主命令，再启用插件；插件冲突只使该插件启用失败。
        configureCommands(commands)
        notifications = tserver.runtime.notification.SessionNotifications(session, messages).also { cleanup += it }
        val plugins = serverDir?.let {
            tserver.runtime.plugin.PluginHost(it.resolve("plugins"), commands, configuration.disabledPlugins, notifications = notifications)
                .also { cleanup += it }
        }
        plugins?.start()
        adapter.setReturnAnnouncementsManaged(plugins?.enabledPluginIds()?.contains("tserver-room-messages") == true)
        printConnectionMethods(configuration.listenPort)
        println("[房间] 新房已开放；会话=${session.report().sessionId.value}")
        println("胜负观察：启用标准淘汰规则推断（测试），仅记录和播报事件。")
        return Accepted
    }

    override fun close(): OperationResult {
        adapter.setReturnAnnouncementsManaged(false)
        // 单个组件失败也继续回收其他组件；失败引用保留给显式重试。
        cleanup.toList().asReversed().forEach { resource ->
            try { resource.close(); cleanup.remove(resource) }
            catch (error: Exception) { System.err.println("房间服务清理失败：${error.javaClass.simpleName}：${error.message}") }
        }
        val result = session.destroy()
        return if (cleanup.isEmpty()) result else Rejected(tserver.game.RejectReason.RELEASE_FAILED)
    }

    override fun isCloseConfirmed(): Boolean = cleanup.isEmpty() &&
        session.lifecycleStatus()?.let { it.request.target == tserver.runtime.SessionEndTarget.CLOSE &&
            it.state == tserver.runtime.SessionEndState.COMPLETED } == true

    fun step() {
        val processed = session.processPendingRoomRequests()
        session.drainTextCommands().forEach(commands::submitPlayer)
        commands.dispatcher.drain()
        val failure = processed.controllerUpdate?.takeIf { it is Rejected }
        if (failure != null && failure != lastControllerFailure) println("房间控制权更新：${failure.toChinese()}")
        lastControllerFailure = failure
        val snapshot = session.snapshot()
        val matchEvents = session.pollMatchEvents(snapshot)
        matchEvents.forEach(::printMatchEvent)
        notifications.observe(snapshot, matchEvents)
        outcomes.observe(snapshot)
        roster.observe(snapshot)
        if (snapshot.controller != lastController) {
            println("房间控制者：${snapshot.controller?.value ?: "无"}")
            lastController = snapshot.controller
        }
        processed.startRequests.forEach { outcome ->
            println("玩家 ${outcome.request.actor.value} 请求开局：${outcome.result.toChinese()}")
            reportRejection(session, replies, outcome.request.actor, "开局请求", outcome.result)
        }
        processed.lobbyActions.forEach { outcome ->
            println("房间操作 ${outcome.request.action}：${outcome.result.toChinese()}")
            val actor = (outcome.request.actor as? RoomActor.Player)?.id
            if (actor != null) reportRejection(session, replies, actor, "房间操作", outcome.result)
        }
        processed.kicks.forEach { outcome ->
            println("踢出玩家 ${outcome.request.target.value}：${outcome.result.toChinese()}")
            val actor = (outcome.request.actor as? RoomActor.Player)?.id
            if (actor != null) reportRejection(session, replies, actor, "踢出玩家", outcome.result)
        }
        val phase = session.phase()
        session.lifecycleStatus()?.let { operation ->
            val key = operation.id to operation.state
            if (key != lastEndOperation) {
                val status = when (operation.state) {
                    tserver.runtime.SessionEndState.PENDING -> "处理中"
                    tserver.runtime.SessionEndState.COMPLETED -> "已完成"
                    tserver.runtime.SessionEndState.FAILED -> "失败：${operation.failure}"
                }
                println("[生命周期] 操作=${operation.request.target} 编号=${operation.id}：$status")
                lastEndOperation = key
            }
        }
        if (phase != lastPhase) { println("服务器阶段：${phase.toChinese()}"); lastPhase = phase }
        messages.drain()
    }
}
/** 对局结果原始观察日志；展示官方采样字段，不自行推断整局胜负。 */
private class MatchOutcomeWatch {
    private var generation: MatchGeneration? = null
    private var previous: Map<tserver.game.MatchParticipantId, Pair<tserver.game.PlayerMatchState, Boolean>> = emptyMap()

    fun observe(snapshot: MatchSnapshot) {
        if (snapshot.generation != generation) {
            generation = snapshot.generation
            previous = emptyMap()
        }
        if (snapshot.participants.isEmpty()) return
        val current = snapshot.participants.asSequence()
            .filter { !it.spectator.orFalse() }
            .mapNotNull { player -> player.participantId?.let { id ->
                player.matchState?.let { id to (it.copy(sampledTick = null) to player.connected) }
            } }
            .toMap()
        current.forEach { (id, value) ->
            if (previous[id] != value) {
                val player = snapshot.participants.firstOrNull { it.participantId == id } ?: return@forEach
                val state = requireNotNull(player.matchState)
                println(
                    "[对局状态采样] 代次=${snapshot.generation.value} tick=${state.sampledTick ?: "-"} " +
                        "参赛者=${id.value} 连接身份=${player.id.value} 槽位=${player.slot} 队伍=${teamText(player.team)} " +
                        "在线=${if (value.second) "是" else "否"} " +
                        "投降(E)=${state.surrendered} 科技失败(F)=${state.defeatedByTech} " +
                        "单位全灭(G)=${state.wipedOut} 胜利广播标记(H)=${state.victory} " +
                        "手动共享控制(I)=${state.sharedControlManual} 自动共享控制(J)=${state.sharedControlAutomatic}",
                )
            }
        }
        previous = current
    }
}

private fun printMatchEvent(event: tserver.runtime.MatchEvent) {
    val prefix = "代次=${event.context.generation.value} tick=${event.context.tick}"
    when (event) {
        is tserver.runtime.MatchEvent.PlayerState -> {
            val action = when (event.kind) {
                tserver.runtime.PlayerMatchEventKind.SURRENDERED -> "已执行投降"
                tserver.runtime.PlayerMatchEventKind.TECH_DEFEATED -> "科技失败标记已设置"
                tserver.runtime.PlayerMatchEventKind.WIPED_OUT -> "单位全灭"
                tserver.runtime.PlayerMatchEventKind.VICTORY_ANNOUNCED -> "官方已播报胜利"
            }
            println("[对局事件] $prefix 玩家=${event.participant.name ?: event.participant.id.value} " +
                "参赛者=${event.participant.id.value}：$action")
        }
        is tserver.runtime.MatchEvent.Finished -> {
            val result = event.result
            val source = when (result.source) {
                tserver.runtime.MatchResultSource.OFFICIAL_VICTORY_ANNOUNCEMENT -> "官方胜利播报标记"
                tserver.runtime.MatchResultSource.INFERRED_STANDARD_ELIMINATION -> "标准淘汰规则推断"
            }
            fun names(players: List<tserver.runtime.MatchParticipant>) = players.joinToString { player ->
                "${player.name ?: player.id.value}（${teamText(player.team)}）"
            }
            val detail = if (result.draw) "无存活队伍，记录平局"
                else "胜方：${names(result.winners)}；败方：${names(result.losers)}"
            println("[对局结果] $prefix 来源=$source；$detail；结果已记录，等待后续操作。")
        }
    }
}

private fun Boolean?.orFalse(): Boolean = this == true

private fun OperationResult.toChinese(): String = when (this) {
    Accepted -> "成功"
    is Rejected -> "拒绝（${reason.toChinese()}）"
}

private fun tserver.game.EnginePhase.toChinese(): String = when (this) {
    tserver.game.EnginePhase.ABSENT -> "未加载"
    tserver.game.EnginePhase.READY -> "已就绪"
    tserver.game.EnginePhase.LOBBY -> "战役室已开放"
    tserver.game.EnginePhase.IN_MATCH -> "对局中"
    tserver.game.EnginePhase.DESTROYED -> "已销毁"
}

private fun tserver.game.RejectReason.toChinese(): String = when (this) {
    tserver.game.RejectReason.UNSUPPORTED -> "暂不支持"
    tserver.game.RejectReason.INVALID_STATE -> "当前阶段不允许此操作"
    tserver.game.RejectReason.STALE_GENERATION -> "对局代次已过期"
    tserver.game.RejectReason.DESTROYED -> "服务器已关闭"
    tserver.game.RejectReason.INVALID_CONFIGURATION -> "运行配置无效"
    tserver.game.RejectReason.LOAD_FAILED -> "引擎加载失败"
    tserver.game.RejectReason.RELEASE_FAILED -> "资源释放失败"
    tserver.game.RejectReason.OPEN_FAILED -> "战役室开放失败"
    tserver.game.RejectReason.NOT_AUTHORIZED -> "没有房间控制权限"
    tserver.game.RejectReason.INVALID_ARGUMENT -> "操作参数无效"
}

private fun printConnectionMethods(port: Int) {

    val privateIps = NetworkInterface.getNetworkInterfaces().toList()
        .asSequence()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList().asSequence() }
        .filter { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
        .map { it.hostAddress }
        .distinct()
        .toList()

    println("连接方式：")
    if (privateIps.isEmpty()) println("  内网：未检测到 IPv4 地址")
    else privateIps.forEach { println("  内网：$it:$port") }
    val publicIp = System.getenv("TSERVER_PUBLIC_IP")?.takeIf { it.isNotBlank() }
    if (publicIp == null) println("  公网：未配置公网 IP；需路由器端口转发 TCP/UDP $port")
    else println("  公网：$publicIp:$port（需确认 TCP/UDP $port 已转发）")
    println("  本机测试：127.0.0.1:$port")
    println("  其他：同一局域网可使用任一内网地址；跨网络可使用已配置公网地址或组网工具分配的地址")
}

/** 名册心跳；ping 每次采样都会变，因此它不参与「是否变化」的判定。 */
private const val ROSTER_HEARTBEAT_NANOS = 5_000_000_000L

/**
 * 战役室名册的命令行视图。只在成员进出、字段变化或心跳到期时输出，
 * 不随每个 100ms 采样刷屏。命令行输出是当前唯一的运维界面。
 */
private class RoomRosterWatch {
    private var generation: MatchGeneration? = null
    private var previous: Map<PlayerId, String> = emptyMap()
    private var lastPrintAt = 0L

    fun observe(snapshot: MatchSnapshot) {
        if (snapshot.generation != generation) {
            generation = snapshot.generation
            println("名册代次：${snapshot.generation.value}")
        }
        val current = snapshot.players.associateBy { it.id }
        val stable = current.mapValues { (_, player) -> stableKey(player) }
        val joined = current.keys - previous.keys
        val left = previous.keys - current.keys
        val changed = stable.any { (id, key) -> previous[id] != key }
        if (joined.isNotEmpty() || left.isNotEmpty() || changed) {
            joined.forEach { id ->
                val player = current.getValue(id)
                println("玩家加入：${describe(player)}")
            }
            left.forEach { println("玩家离开：${it.value}") }
            previous = stable
            printRoster(snapshot)
            lastPrintAt = System.nanoTime()
            return
        }
        val now = System.nanoTime()
        if (current.isNotEmpty() && now - lastPrintAt > ROSTER_HEARTBEAT_NANOS) {
            printRoster(snapshot)
            lastPrintAt = now
        }
    }

    private fun stableKey(player: PlayerView): String = listOf(
        player.name, player.slot, player.team, player.ai, player.spectator,
        player.connected, player.remoteHuman,
    ).joinToString("|")

    private fun printRoster(snapshot: MatchSnapshot) {
        val controller = snapshot.controller
        println(
            "[名册] ${snapshot.players.size} 人  代次=${snapshot.generation.value}  " +
                "tick=${snapshot.tick ?: "-"}  控制者=${controller?.value ?: "无"}",
        )
        snapshot.players.forEach { player ->
            val mark = if (player.id == controller) "*" else " "
            println("  $mark ${describe(player)}")
        }
    }

    private fun describe(player: PlayerView): String = buildString {
        append(player.id.value)
        append(" 槽位=").append(player.slot)
        append(" 名字=").append(player.name ?: "未采样")
        append(" 队伍=").append(teamText(player.team))
        append(" ping=").append(player.pingMillis?.takeIf { it >= 0 }?.let { "${it}ms" } ?: "-")
        append(if (player.ai == true) " AI" else " 真人")
        if (player.spectator == true) append(" 旁观")
        if (!player.connected) append(" 离线")
    }
}

/**
 * 被拒绝的操作回一句系统消息。此前玩家只看到"没反应"，无法区分"没收到"和"被拒绝"。
 * 当前通过会话消息服务定向发送；目标只从当前连接快照解析。
 */
private fun reportRejection(session: GameSession, replies: MessageSender, actor: PlayerId, what: String, result: OperationResult) {
    if (result !is Rejected) return
    val target = session.messageSnapshot()?.recipients?.firstOrNull { it.player == actor } ?: return
    submitCoreMessage(replies, broadcast = false,
        target = target,
        text = "你的$what 被拒绝：${result.reason.toChinese()}",
        appearance = MessageAppearance.ServerLabel(ChatColor.YELLOW))
}

private fun submitCoreMessage(
    sender: MessageSender,
    broadcast: Boolean,
    text: String,
    appearance: MessageAppearance,
    target: tserver.game.MessageConnectionRef? = null,
) {
    val submission = if (broadcast) sender.broadcast(text, appearance)
        else target?.let { sender.send(it, text, appearance) } ?: return
    when (submission) {
        is MessageSubmission.Rejected -> System.err.println("消息入队失败：${submission.reason}")
        is MessageSubmission.Accepted -> submission.completion.whenComplete { report, error ->
            if (error != null) System.err.println("消息发送失败：${error.javaClass.simpleName}")
            else if (report.failure != null) System.err.println("消息发送失败：${report.failure}")
        }
    }
}

private fun teamText(team: LobbyTeam?): String = when (team) {
    null -> "未采样"
    LobbyTeam.Auto -> "自动"
    is LobbyTeam.Fixed -> "固定(${team.index})"
}

/**
 * 可选的运行日志镜像：由 TSERVER_LOG_FILE 指定路径时，把标准输出同时追加写入该文件，
 * UTF-8 无 BOM。不设置该变量时行为完全不变，控制台仍是唯一输出。
 */
private fun installLogMirror() {
    val path = System.getenv("TSERVER_LOG_FILE")?.takeIf { it.isNotBlank() } ?: return
    val file = java.nio.file.Path.of(path).toAbsolutePath()
    file.parent?.let { java.nio.file.Files.createDirectories(it) }
    val console = System.out
    val mirror = java.io.FileOutputStream(file.toFile(), true)
    val tee = object : java.io.OutputStream() {
        override fun write(b: Int) {
            console.write(b)
            mirror.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            console.write(b, off, len)
            mirror.write(b, off, len)
        }

        override fun flush() {
            console.flush()
            mirror.flush()
        }

        override fun close() {
            flush()
        }
    }
    System.setOut(java.io.PrintStream(tee, true, java.nio.charset.StandardCharsets.UTF_8))
    // 官方引擎与我们自己的 java.util.logging 都写 System.err，同样要镜像，否则日志缺半截。
    val consoleErr = System.err
    val errTee = object : java.io.OutputStream() {
        override fun write(b: Int) {
            consoleErr.write(b)
            mirror.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            consoleErr.write(b, off, len)
            mirror.write(b, off, len)
        }

        override fun flush() {
            consoleErr.flush()
            mirror.flush()
        }

        override fun close() {
            flush()
        }
    }
    System.setErr(java.io.PrintStream(errTee, true, java.nio.charset.StandardCharsets.UTF_8))
}
