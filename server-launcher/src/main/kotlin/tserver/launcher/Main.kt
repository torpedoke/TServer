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
    // 解析引擎目录然后创建 适配器.
    val publicInfoQueryEnabled = when (val value = System.getenv("TSERVER_PUBLIC_INFO_QUERY")) {
        null, "0", "false" -> false
        "1", "true" -> true
        else -> {
            System.err.println("TSERVER_PUBLIC_INFO_QUERY 只接受 0、1、false、true，实际为：$value")
            return 1
        }
    }
    val serverDir = ServerDirectory.resolve()
    serverDir?.let { ServerDirectory.prepare(it) }
    val commandPrefixes = System.getenv("TSERVER_COMMAND_PREFIXES")?.split(',')?.map { it.trim() }
        ?: listOf(".", "/")
    val adapter = Official115Adapter(EngineDirectory.resolve(), publicInfoQueryEnabled, serverDir?.resolve("maps"), commandPrefixes)
    // 将适配器的能力接口交给游戏会话, 创建会话对象.
    val session = GameSession(adapter.ports())
    val shutdown = Thread({
        println("TServer 关闭= ${session.destroy()}")
    }, "tserver-shutdown")
    Runtime.getRuntime().addShutdownHook(shutdown)
    var exitCode = 0
    try {
        println("服务器阶段：${session.phase().toChinese()}")
        val load: OperationResult = session.load()
        println("引擎加载：${load.toChinese()}；当前阶段：${session.phase().toChinese()}")

        when (load) {
            // 拒绝启动
            is Rejected -> {
                println("启动失败：引擎加载被拒绝")
                exitCode = 1
            }
            // 允许启动
            is Accepted -> {
                println("引擎加载成功，准备开放战役室")
                // 创建战役室, 开放连接( 不是公开房间 )
                val opened = session.openLobby()
                println("战役室：${opened.toChinese()}；当前阶段：${session.phase().toChinese()}")
                if (opened is Rejected) exitCode = 1
                else if (System.getenv("TSERVER_ONCE") != "1") {
                    printConnectionMethods()
                    println("按 Ctrl+C 停止服务端。")
                    runSessionLoop(session)
                }
            }
        }
    } finally {
        // main 正常结束或提前 return 时，都释放初始化线程和类加载器。
        val cleanup = session.destroy()
        println("服务器清理：${cleanup.toChinese()}")
        if (cleanup is Rejected) exitCode = 1
        try { Runtime.getRuntime().removeShutdownHook(shutdown) } catch (_: IllegalStateException) { }
    }
    return exitCode
}

/** 当前由主线程串行编排，官方网络与游戏线程只通过适配器交互。 */
private fun runSessionLoop(session: GameSession) {
    val messages = SessionMessages(SessionMessageTransport(session))
    val welcome = messages.sender("core-welcome", MessageGrants(broadcast = true))
    val replies = messages.sender("core-replies", MessageGrants(direct = true), MessageLane.CORE)
    val commands = tserver.runtime.command.SessionCommands(session, messages)
    val currentScope = java.util.concurrent.atomic.AtomicReference<tserver.runtime.command.CommandScope?>()
    fun updateScope() {
        val report = session.report()
        currentScope.set(tserver.runtime.command.CommandScope(report.sessionId, report.generation))
    }
    updateScope()
    val console = ConsoleCommandInput(System.`in`.reader(Charsets.UTF_8), { currentScope.get() })
    try {
        console.start()
        println("控制台可输入 help 或 status（无需前缀）。")
        runSessionLoop(session, commands, console, messages, welcome, replies, ::updateScope)
    } finally {
        console.close()
        commands.close()
        welcome.close()
        replies.close()
        messages.close()
    }
}

private fun runSessionLoop(
    session: GameSession,
    commands: tserver.runtime.command.SessionCommands,
    console: ConsoleCommandInput,
    messages: SessionMessages,
    welcome: MessageSender,
    replies: MessageSender,
    updateScope: () -> Unit,
) {
    val idle = CountDownLatch(1)
    var lastController: PlayerId? = null
    var lastPhase = session.phase()
    var lastControllerFailure: OperationResult? = null
    val roster = RoomRosterWatch()
    while (session.phase() != EnginePhase.DESTROYED) {
        val processed = session.processPendingRoomRequests()
        updateScope()
        session.drainTextCommands().forEach(commands::submitPlayer)
        repeat(8) {
            val line = console.poll() ?: return@repeat
            commands.dispatcher.submit(line.text, tserver.runtime.command.CommandInvocation(
                tserver.runtime.command.CommandSource.Console, line.scope,
                tserver.runtime.command.CommandReply { println("[命令] ${it.text}") },
            ))
        }
        commands.dispatcher.drain()
        val failure = processed.controllerUpdate?.takeIf { it is Rejected }
        if (failure != null && failure != lastControllerFailure) {
            println("房间控制权更新：${failure.toChinese()}")
        }
        lastControllerFailure = failure
        val snapshot = session.snapshot()
        // 名册视图与欢迎语当前由组装点驱动；配置化之后移交 runtime／插件。
        roster.observe(snapshot) { player ->
            val name = player.name ?: player.id.value
            submitCoreMessage(welcome, broadcast = true, text = "欢迎 ${name} 进入战役室；房主可用 -qc start 开局。",
                appearance = MessageAppearance.ServerLabel(ChatColor.GREEN))
        }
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
        val phase = session.phase()
        if (phase != lastPhase) {
            println("服务器阶段：${phase.toChinese()}")
            lastPhase = phase
        }
        messages.drain()
        idle.await(100, TimeUnit.MILLISECONDS)
    }
}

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

private fun printConnectionMethods() {
    val port = 5123 // 官方 PC 1.15 当前使用固定端口；配置化后从引擎实际监听读取。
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

    fun observe(snapshot: MatchSnapshot, onJoined: (PlayerView) -> Unit) {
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
                onJoined(player)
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
