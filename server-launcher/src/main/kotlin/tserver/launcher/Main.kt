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
import tserver.api.application.OperationState
import tserver.api.application.RoomSnapshot
import tserver.api.application.ServerAction
import tserver.runtime.GameSession
import tserver.runtime.application.BackendExecution
import tserver.runtime.message.MessageGrants
import tserver.runtime.message.MessageLane
import tserver.runtime.message.MessageSender
import tserver.runtime.message.MessageSubmission
import tserver.runtime.message.SessionMessageTransport
import tserver.runtime.message.SessionMessages
import tserver.runtime.plugin.PluginCatalog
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
    // Web 配置独立于官方引擎配置；非法值在启动前明确失败，且不回显 token。
    val webConfiguration = try { WebConfiguration.load(serverDir) } catch (error: Exception) {
        System.err.println("Web 配置无效：${error.message}"); return 1
    }
    val commandPrefixes = System.getenv("TSERVER_COMMAND_PREFIXES")?.split(',')?.map { it.trim() }
        ?: listOf(".", "/")
    val lock = Any()
    lateinit var controls: HostConsoleCommands<HostedGameRoom>
    // 插件目录只扫描一次：应用插件常驻，房间宿主只取 room 生命周期项，避免两套结论。
    val catalog = serverDir?.let { root ->
        try {
            PluginCatalog.scan(root.resolve("plugins"), configuration.disabledPlugins)
        } catch (error: Exception) {
            System.err.println("插件目录扫描失败：${error.javaClass.simpleName}：${error.message}")
            null
        }
    }
    val host = RoomHost {
        HostedGameRoom(Official115Adapter(EngineDirectory.resolve(), publicInfoQueryEnabled,
            serverDir?.resolve("maps"), commandPrefixes, listenPort = configuration.listenPort,
            modsDir = serverDir?.resolve("mods"), enabledMods = configuration.enabledMods,
            allowedUnitActions = configuration.allowedUnitActions),
            configuration, serverDir, catalog) { controls.install(it.registry) }
    }
    val hostId = java.util.UUID.randomUUID().toString()
    // 应用后端与操作队列都只在当前编排线程使用；HTTP 只投递，不等待房间锁。
    val backend = RoomHostApplicationBackend(hostId, host)
    val web = WebApplicationRuntime(webConfiguration, backend, serverDir?.resolve("plugins"), catalog)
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
    // 退出/Hook：先关 HTTP 并撤销插件与队列，再回收房间；Hook 只记录，不改变退出码。
    val shutdown = Thread({
        closeWeb(web)
        synchronized(lock) { println("TServer 关闭：${host.shutdown().toChinese()}") }
    }, "tserver-shutdown")
    Runtime.getRuntime().addShutdownHook(shutdown)
    var exitCode = 0
    try {
        // Web 必须先于引擎初始化：房间失败或未自动开房时管理面仍然可用。
        val address = try {
            web.start()
        } catch (error: Exception) {
            backend.recordStartupFailure("管理面启动失败")
            System.err.println("Web 启动失败：${error.message}")
            return 1
        }
        if (address != null) {
            println("管理面：http://${address.hostString}:${address.port}（需要管理员 token，不回显）")
        }
        backend.markReady()
        synchronized(lock) {
            updateScope()
            web.publish()
        }
        if (configuration.autoOpen) {
            val opened = synchronized(lock) { backend.execute(ServerAction.OpenRoom(backend.hostContext())) }
            val failed = opened !is BackendExecution.Finished || opened.result.state != OperationState.COMPLETED
            if (failed) {
                val detail = (opened as? BackendExecution.Finished)?.result?.detail ?: "开房失败"
                if (!webConfiguration.enabled) {
                    System.err.println("开房失败且管理面未启用，退出。")
                    return 1
                }
                // 保留应用主循环与控制台：可以查看失败状态并显式重试。
                println("开房失败（$detail）；管理面与控制台仍可用。")
            }
            synchronized(lock) { updateScope(); web.publish() }
        } else {
            println("未自动开房（room.auto_open=false）；可通过管理面或控制台显式开房。")
        }
        if (System.getenv("TSERVER_ONCE") != "1") {
            console.start()
            println("控制台：help 查看当前命令；room help 查看房间命令（无需前缀，兼容 . 和 /）。")
            val idle = CountDownLatch(1)
            while (host.state != HostState.STOPPED) {
                synchronized(lock) {
                    updateScope()
                    // 应用操作只在编排线程执行：开/关/重建/返厅都走同一队列，HTTP 不持锁等待。
                    try {
                        web.drainOperations(8)
                    } catch (error: Exception) {
                        java.util.logging.Logger.getLogger("tserver.launcher")
                            .log(java.util.logging.Level.WARNING, "应用操作执行失败，保留管理面", error)
                    }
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
                    // 本轮房间/操作变化后统一发布；网络线程只读已发布快照，不采样引擎。
                    try {
                        web.publish()
                    } catch (error: Exception) {
                        java.util.logging.Logger.getLogger("tserver.launcher")
                            .log(java.util.logging.Level.WARNING, "应用状态发布失败", error)
                    }
                }
                idle.await(100, TimeUnit.MILLISECONDS)
            }
        }
    } finally {
        console.close()
        controls.close()
        backend.markStopping()
        val webClosed = closeWeb(web)
        val cleanup = synchronized(lock) { host.shutdown() }
        println("服务器清理：${cleanup.toChinese()}")
        // 组件清理失败必须反映到退出码，不能被后续成功覆盖。
        if (!webClosed) exitCode = 1
        if (cleanup is Rejected) exitCode = 1
        try { Runtime.getRuntime().removeShutdownHook(shutdown) } catch (_: IllegalStateException) { }
    }
    return if (restartRequested && exitCode == 0) EngineProcess.RESTART_EXIT_CODE else exitCode
}

/**
 * 关闭管理面。组件内部继续回收其余项并保留失败项；这里返回是否全部完成，
 * 让正常退出把清理失败计入非 0 退出码，同时不吞掉 JVM 致命错误。
 */
private fun closeWeb(web: WebApplicationRuntime): Boolean =
    try {
        web.close()
        true
    } catch (error: Exception) {
        System.err.println("管理面清理失败：${error.javaClass.simpleName}：${error.message}")
        false
    }

/** 每个房间都重新组装所有会话服务，旧插件、消息目标和命令队列不迁入新房。 */
private class HostedGameRoom(
    private val adapter: Official115Adapter,
    private val configuration: ServerConfiguration,
    private val serverDir: java.nio.file.Path?,
    /** 与应用宿主共享的目录扫描结果；房间宿主只加载 room 生命周期项。 */
    private val applicationCatalog: PluginCatalog?,
    private val configureCommands: (tserver.runtime.command.SessionCommands) -> Unit,
) : ApplicationHostedRoom {
    val session = GameSession(adapter.ports(), hostPolicy = configuration.hostPolicy.createPolicy(),
        outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION,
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

    /**
     * 供应用层读取的不可变房间快照，只在房间循环里随已采样的 MatchSnapshot 更新；
     * 网络线程只读这个缓存，不触发额外采样。
     *
     * 构造时先放一个兜底快照（只读生命周期报告，不采样名册）。否则开房在加载引擎前
     * 失败且清理未确认时，应用快照会因没有房间而掩盖残留实例。
     */
    @Volatile
    private var cachedSnapshot: RoomSnapshot? = initialRoomSnapshot()

    override fun roomSnapshot(): RoomSnapshot? = cachedSnapshot

    /** 返厅会推进对局代次：编排线程立即刷新缓存，同一批次的后续操作才能看到新上下文。 */
    override fun returnToLobby(delaySeconds: Int): OperationResult =
        try {
            session.returnToLobby(delaySeconds)
        } finally {
            refreshRoomSnapshot()
        }

    override fun lifecycleOperation(): tserver.runtime.SessionEndOperation? = session.lifecycleStatus()

    /** 结束确认同样可能推进代次；网络线程仍只读发布后的缓存。 */
    override fun pollLifecycle(): tserver.runtime.SessionEndOperation? =
        try {
            session.pollLifecycle()
        } finally {
            refreshRoomSnapshot()
        }

    override fun open(): OperationResult {
        val loaded = session.load()
        println("引擎加载：${loaded.toChinese()}；当前阶段：${session.phase().toChinese()}")
        if (loaded is Rejected) return loaded
        val opened = session.openLobby()
        println("战役室：${opened.toChinese()}；当前阶段：${session.phase().toChinese()}")
        if (opened is Rejected) return opened
        messages = SessionMessages(SessionMessageTransport(session)).also { cleanup += it }
        replies = messages.sender("core-replies", MessageGrants(direct = true), MessageLane.CORE).also { cleanup += it }
        commands = tserver.runtime.command.SessionCommands(session, messages,
            tserver.runtime.command.DebugCommandPolicy(configuration.debugAllowRoomController)).also { cleanup += it }
        // 先注册宿主命令，再启用插件；插件冲突只使该插件启用失败。
        configureCommands(commands)
        notifications = tserver.runtime.notification.SessionNotifications(session, messages).also { cleanup += it }
        val plugins = serverDir?.let {
            tserver.runtime.plugin.PluginHost(it.resolve("plugins"), commands, configuration.disabledPlugins,
                notifications = notifications, catalog = applicationCatalog)
                .also { cleanup += it }
        }
        plugins?.start()
        adapter.setReturnAnnouncementsManaged(plugins?.enabledPluginIds()?.contains("tserver-room-messages") == true)
        refreshRoomSnapshot()
        printConnectionMethods(configuration.listenPort)
        println("[房间] 新房已开放；会话=${session.report().sessionId.value}")
        println("胜负观察：启用标准淘汰规则推断（测试），仅记录和播报事件。")
        return Accepted
    }

    override fun close(): OperationResult {
        adapter.setReturnAnnouncementsManaged(false)
        // 关闭前保留一份最近快照，清理失败时管理面仍能看到当时的玩家与阶段。
        refreshRoomSnapshot()
        // 单个组件失败也继续回收其他组件；失败引用保留给显式重试。
        cleanup.toList().asReversed().forEach { resource ->
            try { resource.close(); cleanup.remove(resource) }
            catch (error: Exception) { System.err.println("房间服务清理失败：${error.javaClass.simpleName}：${error.message}") }
        }
        val result = session.destroy()
        return if (cleanup.isEmpty()) result else Rejected(tserver.game.RejectReason.RELEASE_FAILED)
    }

    /** 构造时的兜底快照：只读生命周期报告，不采样名册，也不加载引擎。 */
    private fun initialRoomSnapshot(): RoomSnapshot {
        val report = try { session.report() } catch (error: Exception) { null }
        return pendingRoomSnapshot(
            sessionId = report?.sessionId?.value.orEmpty(),
            generation = report?.generation?.value ?: 0L,
        )
    }

    /**
     * 只在房间循环内调用。会话/代次始终取生命周期报告，名册采样失败时保留上一次玩家，
     * 不向应用层抛错，也不让旧 generation 继续对外发布。
     */
    private fun refreshRoomSnapshot() {
        val report = try { session.report() } catch (error: Exception) { return }
        val context = tserver.api.application.RoomContext(report.sessionId.value, report.generation.value)
        val snapshot = try { session.snapshot() } catch (error: Exception) {
            // 采样失败时仍同步会话/代次，但只有同一代次才保留旧名册。
            cachedSnapshot = fallbackRoomSnapshot(context, report.phase, cachedSnapshot)
            return
        }
        cachedSnapshot = snapshot.toRoomSnapshot(context, report.phase)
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
        // 复用本轮已采样的快照，避免为应用层再采样一次玩家列表。
        cachedSnapshot = snapshot.toRoomSnapshot(
            tserver.api.application.RoomContext(snapshot.sessionId.value, snapshot.generation.value), phase)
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
