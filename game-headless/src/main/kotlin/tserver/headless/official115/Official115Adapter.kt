package tserver.headless.official115

import tserver.game.EnginePhase
import tserver.game.EngineReport
import tserver.game.ChatColor
import tserver.game.ChatFrame
import tserver.game.ChatSendFailure
import tserver.game.ChatSendResult
import tserver.game.GamePorts
import tserver.game.HostLifecycle
import tserver.game.LobbyCatalog
import tserver.game.LobbyMapOption
import tserver.game.LobbyAction
import tserver.game.LobbyAssignment
import tserver.game.LobbyRequest
import tserver.game.LobbyTeam
import tserver.game.RoomActor
import tserver.game.PlayerView
import tserver.game.LockstepCommand
import tserver.game.LockstepSubmitter
import tserver.game.MatchGeneration
import tserver.game.MatchObservation
import tserver.game.MatchSnapshot
import tserver.game.MessageAppearance
import tserver.game.MessageConnectionRef
import tserver.game.MessageRoomSnapshot
import tserver.game.OperationResult
import tserver.game.PlayerId
import tserver.game.RejectReason
import tserver.game.RoomControl
import tserver.game.RoomControllerAssignment
import tserver.game.ControllerStartRequest
import tserver.game.SessionId
import tserver.game.Submission
import java.nio.file.Files
import java.nio.file.Path
import java.io.IOException
import java.util.logging.Level
import java.util.logging.Logger
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue

/** 官方 PC 1.15 适配器.
 *
 * 让官方游戏引擎在没有图形界面的环境里运行,
 * 把官方引擎接到 game-contract，提供加载,开房,观察和命令提交等能力.
 *
 * 运行目录由 launcher 决定后传入：[load] 校验资源并准备官方类加载器。
 * load 创建 GameEngine 并启动官方游戏线程；openLobby 调用官方网络开房，尚未执行 ASM。官方引擎读
 * `assets/` 依赖它自己的进程工作目录，与这里定位安装目录是两件事.*/
class Official115Adapter internal constructor(
    private val gameDir: Path?,
    private val customMapsDir: Path? = null,
    commandPrefixes: List<String> = listOf(".", "/"),
    private val createEngine: (Official115ClassLoader, Official115Bindings) -> Official115Engine,
) :
    //主机生命周期    // 观察匹配
    HostLifecycle, MatchObservation,
    // 锁步提交器      // 房间控制
    LockstepSubmitter, RoomControl {
    /** @param listenPort 官方房主监听端口；TCP 与 UDP 共用，校验后才交给运行时。 */
    constructor(gameDir: Path? = null, publicInfoQueryEnabled: Boolean = false, customMapsDir: Path? = null,
        commandPrefixes: List<String> = listOf(".", "/"), listenPort: Int = 5123) : this(
        gameDir, customMapsDir, commandPrefixes, { loader, checked ->
            Official115EngineRuntime(loader, checked, requireNotNull(gameDir).toAbsolutePath().normalize(),
                publicInfoQueryEnabled, customMapsDir, listenPort)
        }) {
        Official115ListenPorts.requireValid(listenPort)
    }

    @Volatile
    private var destroyed = false

    /** load() 校验通过后记住的运行目录. */
    private var engineDir: Path? = null

    /** 由适配器持有，destroy() 时关闭；不交给 runtime 或插件。 */
    private var gameLoader: Official115ClassLoader? = null

    /** 与加载器一起保存的入口绑定。 */
    private var bindings: Official115Bindings? = null

    private var initialization: Official115Initialization? = null
    @Volatile
    private var engine: Official115Engine? = null
    @Volatile
    private var ready = false
    private val startRequests = ArrayBlockingQueue<ControllerStartRequest>(32)
    private val lobbyRequests = ArrayBlockingQueue<LobbyRequest>(32)
    private val textCommands = ArrayBlockingQueue<tserver.game.PlayerTextCommand>(64)
    private val chatPrefixes = commandPrefixes.distinct().sortedByDescending { it.length }.also { prefixes ->
        require(prefixes.all { prefix -> prefix.isNotBlank() && prefix.length <= 8 &&
            prefix.first() !in "-[" && prefix.none { it.isWhitespace() || it.isISOControl() } }) {
            "聊天命令前缀无效，- 与 [ 保留给原版兼容入口"
        }
    }
    @Volatile
    private var mapEntries: List<Official115MapEntry> = emptyList()
    private val identities = IdentityHashMap<Any, PlayerIdentity>()
    private val instanceId = UUID.randomUUID().toString()
    private val sessionId = SessionId("official-115-$instanceId")
    private var nextJoinSequence = 0L
    private var controllerConnection: Any? = null
    private var controller: PlayerId? = null
    private var generation = MatchGeneration(0)
    private var pendingStart = false

    private data class PlayerIdentity(val id: PlayerId, val joinSequence: Long, val generation: MatchGeneration, val slot: Int)

    fun ports(): GamePorts = GamePorts(this, this, this, this)

    // 报告
    override fun report(): EngineReport = EngineReport(
        phase = when {
            destroyed -> EnginePhase.DESTROYED
            engine?.inMatch == true -> EnginePhase.IN_MATCH
            engine?.lobbyOpen == true -> EnginePhase.LOBBY
            ready -> EnginePhase.READY
            else -> EnginePhase.ABSENT
        },
        sessionId = sessionId,
        generation = generation,
        tick = engine?.tick,
    )

    /**
     * 校验资源与入口，在专用初始化线程准备环境、创建引擎并启动游戏线程。
     * Accepted 表示加载完成，阶段为 READY；不创建战役室或开始对局。
     */
    @Synchronized
    override fun load(): OperationResult {
        //如果适配器已经销毁, 立即返回"拒绝: 已销毁", return 会结束这次函数执行
        if (destroyed) { println("拒绝: 已销毁")
            return OperationResult.Rejected(RejectReason.DESTROYED) }
        // 已准备好时重复调用不创建另一份加载器。
        if (ready) return OperationResult.Accepted
        val dir = gameDir?.toAbsolutePath()?.normalize()
        // 检查路径：游戏 JAR、资源目录、依赖目录缺一不可。
        if (dir == null || !Files.isDirectory(dir) ||
            !Files.isRegularFile(dir.resolve("game-lib.jar")) ||
            !Files.isDirectory(dir.resolve("assets")) ||
            !Files.isDirectory(dir.resolve("libs"))
        ) {
            return OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION)
        }
        return try {
            val loader = Official115ClassLoader.open(dir)
            // 先登记所有权，后续任一步失败都由 releaseResources() 清理。
            gameLoader = loader
            val checked = Official115Bindings.inspect(loader)
            bindings = checked
            val worker = Official115Initialization()
            initialization = worker
            val runtime = createEngine(loader, checked)
            engine = runtime
            worker.call { runtime.start() }
            mapEntries = Official115MapCatalog.scanDirectories(dir, customMapsDir)
            runtime.installCallbacks(object : Official115CallbackSink {
                override fun controller(connection: Any?): Boolean = connection != null && connection === controllerConnection
                override fun chat(connection: Any?, first: String?, second: String?): Boolean {
                    // 官方 ad 的调用点：ac.a(connection, player.v, message)；第一个字符串是玩家名。
                    if (SAMPLING) println("[采样/聊天] name=[$first] text=[$second]")
                    val prefix = second?.let { text -> chatPrefixes.firstOrNull { text.startsWith(it) } }
                    if (prefix != null) {
                        // 这里只入队，不能从网络回调等待游戏线程；身份不从昵称或文本推断。
                        val text = second.substring(prefix.length).trim()
                        if (text.length <= 1024) synchronized(textCommands) {
                            offerLobby(connection) { identity ->
                                if (textCommands.count { it.player == identity.id } < 8) {
                                    textCommands.offer(tserver.game.PlayerTextCommand(identity.id, sessionId, identity.generation, text))
                                }
                            }
                        }
                        return false
                    }
                    val command = Official115CommandText.name(second)
                    if (command.isEmpty()) return true
                    val argument = Official115CommandText.argument(second)
                    when {
                        command == "start" -> {
                            if (argument.isNotEmpty()) {
                                LOG.info("开局命令不接受参数，已忽略：[$second]")
                                return false
                            }
                            offerLobby(connection) { identity ->
                                startRequests.offer(ControllerStartRequest(identity.id, identity.generation))
                            }
                            // 授权、过期代次与未知连接都消费，避免第二个钩子重复执行同一请求。
                            return false
                        }
                        command == "move" || command == "team" -> {
                            val parsed = Official115MemberCommands.parse(command, argument)
                            if (parsed == null) {
                                LOG.info("成员操作参数无效，已忽略：[$second]")
                                return false
                            }
                            // 不在网络回调等待游戏线程。使用最近名册绑定真实身份，执行时复查旧槽位。
                            synchronized(identities) {
                                val actor = identities[connection] ?: return false
                                val target = identities.values.singleOrNull { it.slot == parsed.sourceSlot }
                                if (target == null) {
                                    LOG.info("成员操作目标不存在或名册尚未更新")
                                    return false
                                }
                                val action = parsed.position?.let {
                                    LobbyAction.MovePlayer(target.id, it, parsed.team, parsed.sourceSlot)
                                } ?: LobbyAction.SetTeam(target.id, requireNotNull(parsed.team), parsed.sourceSlot)
                                lobbyRequests.offer(LobbyRequest(RoomActor.Player(actor.id), actor.generation, action))
                            }
                            return false
                        }
                        command == "addai" -> {
                            if (argument.isNotEmpty()) {
                                LOG.info("加 AI 命令不接受参数，已忽略：[$second]")
                                return false
                            }
                            offerLobby(connection) { identity ->
                                lobbyRequests.offer(
                                    LobbyRequest(
                                        actor = RoomActor.Player(identity.id),
                                        generation = identity.generation,
                                        action = LobbyAction.AddAi,
                                    ),
                                )
                            }
                            return false
                        }
                        Official115LobbySettings.isMapCommand(command) -> {
                            if (Official115CommandText.isMapBrowserProbe(argument)) {
                                // 代理房主切换 Type 也会清空地图名；该值不包含目标类型。
                                LOG.info("未选择有效地图；自定义地图需通过服务端选图入口选择。")
                                return false
                            }
                            val selected = Official115MapCatalog.resolveSelection(mapEntries, argument)
                            if (selected !is Official115MapResolution.Found) {
                                LOG.info("选图失败：地图不存在或名称有歧义：[$argument]")
                                return false
                            }
                            offerLobby(connection) { identity ->
                                lobbyRequests.offer(LobbyRequest(
                                    RoomActor.Player(identity.id), identity.generation,
                                    LobbyAction.UpdateSettings(tserver.game.LobbySettingsPatch(map = selected.entry.selection())),
                                ))
                            }
                            return false
                        }
                        command in Official115LobbySettings.RULE_COMMANDS -> {
                            val patch = Official115LobbySettings.patch(command, argument)
                            if (patch == null) {
                                LOG.info("房间规则参数无效，已忽略：[$second]")
                                return false
                            }
                            offerLobby(connection) { identity ->
                                lobbyRequests.offer(
                                    LobbyRequest(
                                        actor = RoomActor.Player(identity.id),
                                        generation = identity.generation,
                                        action = LobbyAction.UpdateSettings(patch),
                                    ),
                                )
                            }
                            return false
                        }
                        else -> return true
                    }
                }
                override fun startSucceeded() { pendingStart = true }
            })
            engineDir = dir
            ready = true
            OperationResult.Accepted
        } catch (error: Throwable) {
            // 中断状态待清理完成后恢复，避免 awaitTermination 立刻中断。
            val wasInterrupted = Thread.interrupted()
            val interrupted = error is InterruptedException || wasInterrupted
            try {
                releaseResources()
            } catch (cleanup: Exception) {
                error.addSuppressed(cleanup)
                // 清理未完成时禁止重载，保留资源引用供 destroy() 重试。
                destroyed = true
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
            if (error is Error && error !is LinkageError) throw error
            LOG.log(Level.WARNING, "官方无头环境准备失败：$dir", error)
            OperationResult.Rejected(RejectReason.LOAD_FAILED)
        }
    }

    /** 实际开房在官方游戏线程执行；返回成功且 socket 已监听后才报告 LOBBY。 */
    @Synchronized
    override fun openLobby(): OperationResult {
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (!ready) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        return try {
            val runtime = requireNotNull(engine)
            val accepted = requireNotNull(initialization).call { runtime.openLobby() }
            if (accepted && runtime.lobbyOpen) OperationResult.Accepted
            else OperationResult.Rejected(RejectReason.OPEN_FAILED)
        } catch (error: Throwable) {
            // 超时后不确定请求是否已执行；关闭整个会话，禁止自动重发或报告开房成功。
            destroyed = true
            val wasInterrupted = Thread.interrupted()
            try { releaseResources() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            if (wasInterrupted || error is InterruptedException) Thread.currentThread().interrupt()
            if (error is Error && error !is LinkageError) throw error
            LOG.log(Level.WARNING, "官方开房失败，会话已关闭", error)
            OperationResult.Rejected(RejectReason.OPEN_FAILED)
        }
    }

    /** 本切片不开局。 */
    override fun startMatch(): OperationResult = unavailable()

    /** 本切片不回战役室。 */
    override fun returnToLobby(): OperationResult = unavailable()

    /** 停止官方线程，再释放初始化线程和加载器。失败时保留引用供再次清理。 */
    @Synchronized
    override fun destroy(): OperationResult {
        destroyed = true
        return try {
            releaseResources()
            OperationResult.Accepted
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        } catch (error: Exception) {
            LOG.log(Level.WARNING, "释放官方运行资源失败", error)
            OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        }
    }

    private fun releaseResources() {
        ready = false
        startRequests.clear()
        lobbyRequests.clear()
        textCommands.clear()
        engine?.let { runtime -> requireNotNull(initialization).call { runtime.close() } }
        engine = null
        // 官方线程与初始化线程都退出后，才能关闭类加载器。
        initialization?.close()
        initialization = null
        gameLoader?.close()
        gameLoader = null
        bindings = null
        engineDir = null
        mapEntries = emptyList()
    }

    /** 复用 load 时的目录采样；不扫描磁盘，不暴露官方条目或活的引擎对象。 */
    @Synchronized
    override fun lobbyCatalog(): LobbyCatalog? {
        if (!ready || destroyed) return null
        val maps = mapEntries.map { LobbyMapOption(it.selection(), it.title) }
        return LobbyCatalog(generation, java.util.Collections.unmodifiableList(maps), emptyList())
    }

    /** 引擎未加载，玩家列表为空。名册字段只在游戏线程采样后映射，不在这里再反射。 */
    override fun snapshot(): MatchSnapshot {
        val report = report()
        // 未就绪或已销毁时不向引擎要连接：那会走游戏线程队列并超时。
        val records = if (ready && !destroyed) engine?.connections().orEmpty() else emptyList()
        synchronized(identities) {
            // 引擎不再持有的连接对象直接退役，避免身份表随长时间运行无限增长。
            val live = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            records.filter { it.connected && (it.remoteHuman || it.ai) }.forEach { record -> live.add(record.connection) }
            identities.keys.removeAll { it !in live }
            records.forEach { record ->
                if (record.connected && (record.remoteHuman || record.ai)) {
                    identities.getOrPut(record.connection) {
                        nextJoinSequence += 1
                        PlayerIdentity(PlayerId("official-115-$nextJoinSequence"), nextJoinSequence, generation, record.slot)
                    }
                    identities[record.connection] = identities.getValue(record.connection).copy(slot = record.slot)
                }
            }
        }
        val players = synchronized(identities) {
            records.mapNotNull { record ->
                val identity = identities[record.connection] ?: return@mapNotNull null
                PlayerView(
                    id = identity.id,
                    generation = identity.generation,
                    slot = record.slot,
                    connected = record.connected,
                    remoteHuman = record.remoteHuman,
                    joinSequence = identity.joinSequence,
                    name = record.name,
                    // -3 是观战，不是一支“自动队伍”；观战身份由独立字段表达。
                    team = record.teamIndex?.let { if (it == -3) null else if (it < 0) LobbyTeam.Auto else LobbyTeam.Fixed(it) },
                    pingMillis = record.pingMillis,
                    ai = record.ai,
                    spectator = record.spectator,
                )
            }
        }
        return MatchSnapshot(
            sessionId = report.sessionId,
            generation = report.generation,
            tick = report.tick,
            players = players,
            controller = controller?.takeIf { id -> players.any { it.id == id && it.connected && it.remoteHuman } },
        )
    }

    /** Snapshot only real connected remote humans in a ready lobby or active match. */
    override fun messageSnapshot(): MessageRoomSnapshot? {
        if (destroyed || !ready) return null
        val report = report()
        if (report.phase != EnginePhase.LOBBY && report.phase != EnginePhase.IN_MATCH) return null
        val records = try { engine?.connections().orEmpty() } catch (_: Exception) { return null }
        synchronized(identities) {
            val live = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            records.filter { it.connected && (it.remoteHuman || it.ai) }.forEach { live.add(it.connection) }
            identities.keys.removeAll { it !in live }
            records.filter { it.connected && (it.remoteHuman || it.ai) }.forEach { record ->
                identities.getOrPut(record.connection) {
                    nextJoinSequence += 1
                    PlayerIdentity(PlayerId("official-115-$nextJoinSequence"), nextJoinSequence, generation, record.slot)
                }
                identities[record.connection] = identities.getValue(record.connection).copy(slot = record.slot)
            }
            val recipients = records.asSequence()
                .filter { it.connected && it.remoteHuman }
                .mapNotNull { record ->
                    val identity = identities[record.connection] ?: return@mapNotNull null
                    MessageConnectionRef(report.sessionId, instanceId, identity.id)
                }.toList()
            return MessageRoomSnapshot(report.sessionId, instanceId, report.generation, report.phase, recipients)
        }
    }

    /** Explicit target only. The engine rechecks connection liveness and membership on the game thread. */
    override fun sendMessage(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult {
        if (destroyed || !ready || report().phase !in setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)) {
            return ChatSendResult.Rejected(ChatSendFailure.NOT_READY)
        }
        if (target.sessionId != sessionId || target.instanceId != instanceId) {
            return ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET)
        }
        if (!validChatText(frame.text)) return ChatSendResult.Rejected(ChatSendFailure.INVALID_CONTENT)
        val connection = synchronized(identities) {
            identities.entries.firstOrNull { it.value.id == target.player }?.key
        } ?: return ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET)
        // 引擎会在同一个游戏线程任务内检查真人、断开标记和连接表，再发送；
        // 不在每一帧前额外采样整张名册，避免消息分段放大跨线程往返。
        val (sender, colorIndex) = when (val appearance = frame.appearance) {
            MessageAppearance.Plain -> null to -1
            is MessageAppearance.ServerLabel -> "SERVER" to officialChatColorIndex(appearance.color)
        }
        val runtime = engine ?: return ChatSendResult.Rejected(ChatSendFailure.NOT_READY)
        val submitted = try {
            runtime.sendTargetedChat(connection, frame.text, sender, colorIndex)
        } catch (_: Exception) {
            return ChatSendResult.Rejected(ChatSendFailure.ENGINE_FAILURE)
        }
        return if (submitted) ChatSendResult.Submitted
        else ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET)
    }

    override fun submit(command: LockstepCommand): Submission = Submission.Rejected(reason())

    override fun drainTextCommands(): List<tserver.game.PlayerTextCommand> =
        ArrayList<tserver.game.PlayerTextCommand>().also { textCommands.drainTo(it) }

    override fun sendPrivateChat(player: PlayerId, generation: MatchGeneration, text: String): OperationResult {
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (generation != this.generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        if (text.isBlank() || text.length > 240 || text.any { it.isISOControl() }) {
            return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        }
        val connection = synchronized(identities) {
            identities.entries.firstOrNull { it.value.id == player && it.value.generation == generation }?.key
        } ?: return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        return if (engine?.sendPrivateChat(connection, text) == true) OperationResult.Accepted
            else OperationResult.Rejected(RejectReason.INVALID_STATE)
    }

    /** 系统聊天广播；未开房、已销毁或引擎不是服务端时明确拒绝，不假装成功。 */
    override fun sendChat(text: String): OperationResult {
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (text.isBlank()) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        val phase = report().phase
        if (phase != EnginePhase.LOBBY && phase != EnginePhase.IN_MATCH) {
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        return if (engine?.sendChat(text) == true) OperationResult.Accepted
        else OperationResult.Rejected(RejectReason.INVALID_STATE)
    }

    @Synchronized
    override fun assignController(assignment: RoomControllerAssignment): OperationResult {
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (report().phase != EnginePhase.LOBBY || assignment.generation != generation) {
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        val connection = assignment.player?.let { id -> synchronized(identities) { identities.entries.firstOrNull { it.value.id == id }?.key } }
        if (assignment.player != null && connection == null) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        controller = assignment.player
        controllerConnection = connection
        engine?.assignController(connection)
        return OperationResult.Accepted
    }

    override fun drainStartRequests(): List<ControllerStartRequest> {
        val drained = ArrayList<ControllerStartRequest>(startRequests.size)
        startRequests.drainTo(drained)
        return drained
    }

    @Synchronized
    override fun startMatchAsController(request: ControllerStartRequest): OperationResult {
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (report().phase != EnginePhase.LOBBY || request.generation != generation || request.actor != controller) {
            return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        if (engine?.startMatch() != true) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        // 新对局即新代次：旧代次的玩家身份与未完成请求立即失效，不重放到新对局。
        generation = MatchGeneration(generation.value + 1)
        synchronized(identities) {
            identities.replaceAll { _, identity -> identity.copy(generation = generation) }
        }
        pendingStart = true
        return OperationResult.Accepted
    }

    override fun disconnect(player: PlayerId, generation: MatchGeneration): OperationResult = unavailable()

    override fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult = unavailable()

    /** 房主房间操作：先查阶段、代次与身份，再交给引擎；引擎失败不得伪装成功。 */
    @Synchronized
    override fun applyLobbyAction(request: LobbyRequest): OperationResult {
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (report().phase != EnginePhase.LOBBY) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (request.generation != generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        val actor = request.actor
        val action = request.action
        val targetId = when (action) {
            is LobbyAction.MovePlayer -> action.player
            is LobbyAction.SetTeam -> action.player
            else -> null
        }
        val roster = snapshot()
        if (actor is RoomActor.Player && (roster.players.none {
                it.id == actor.id && it.connected && it.remoteHuman
            } || actor.id != controller && actor.id != targetId)) {
            return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        }
        return when (action) {
            is LobbyAction.MovePlayer, is LobbyAction.SetTeam -> {
                val expectedSlot = when (action) {
                    is LobbyAction.MovePlayer -> action.expectedSlot
                    is LobbyAction.SetTeam -> action.expectedSlot
                }
                val targetView = roster.players.singleOrNull { it.id == targetId && it.connected }
                    ?: return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
                if (expectedSlot != null && expectedSlot != targetView.slot) {
                    return OperationResult.Rejected(RejectReason.INVALID_STATE)
                }
                val connections = synchronized(identities) {
                    val target = identities.entries.singleOrNull { it.value.id == targetId }?.key
                    val source = if (actor is RoomActor.Player)
                        identities.entries.singleOrNull { it.value.id == actor.id }?.key else null
                    target to source
                }
                if (actor is RoomActor.Player && connections.second == null) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
                val record = engine?.connections()?.singleOrNull {
                    it.connection === connections.first && it.connected && it.slot == targetView.slot
                } ?: return OperationResult.Rejected(RejectReason.INVALID_STATE)
                return if (action is LobbyAction.MovePlayer) {
                    engine!!.updateMember(record, connections.second, action.position, action.team)
                } else {
                    engine!!.updateMember(record, connections.second, null, (action as LobbyAction.SetTeam).team)
                }
            }
            LobbyAction.AddAi ->
                if (engine?.addAi() == true) OperationResult.Accepted
                else OperationResult.Rejected(RejectReason.INVALID_STATE)

            is LobbyAction.UpdateSettings -> {
                val selection = action.patch.map
                if (selection != null) {
                    if (selection.type == tserver.game.LobbyMapType.SAVED_GAME ||
                        action.patch.copy(map = null) != tserver.game.LobbySettingsPatch()) {
                        return OperationResult.Rejected(RejectReason.UNSUPPORTED)
                    }
                    val entry = mapEntries.singleOrNull { it.selection() == selection }
                        ?: return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
                    val connection = if (actor == RoomActor.Server) null else controllerConnection
                    return if (engine?.selectMap(entry, connection) == true) OperationResult.Accepted
                        else OperationResult.Rejected(RejectReason.INVALID_STATE)
                }
                val rules = Official115LobbySettings.rules(action.patch)
                if (rules.isEmpty()) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
                if (engine?.applyRoomRules(rules) == true) OperationResult.Accepted
                else OperationResult.Rejected(RejectReason.INVALID_STATE)
            }

            else -> OperationResult.Rejected(RejectReason.UNSUPPORTED)
        }
    }

    /** 回调只入队：身份、代次与权限校验留给房间编排线程与游戏线程。 */
    private inline fun offerLobby(connection: Any?, enqueue: (PlayerIdentity) -> Unit) {
        val identity = synchronized(identities) { identities[connection] } ?: return
        enqueue(identity)
    }

    override fun drainLobbyRequests(): List<LobbyRequest> {
        val drained = ArrayList<LobbyRequest>(lobbyRequests.size)
        lobbyRequests.drainTo(drained)
        return drained
    }

    private fun unavailable(): OperationResult = OperationResult.Rejected(reason())

    private fun reason(): RejectReason = if (destroyed) RejectReason.DESTROYED else RejectReason.UNSUPPORTED

    private fun validChatText(text: String): Boolean {
        if (text.isEmpty() || text.length > 180) return false
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char.isISOControl()) return false
            when {
                char.isHighSurrogate() -> {
                    if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return false
                    index += 2
                }
                char.isLowSurrogate() -> return false
                else -> index++
            }
        }
        return true
    }

    private fun officialChatColorIndex(color: ChatColor): Int = when (color) {
        ChatColor.DEFAULT -> -1
        ChatColor.GREEN -> 0
        ChatColor.RED -> 1
        ChatColor.BLUE -> 2
        ChatColor.YELLOW -> 3
        ChatColor.CYAN -> 4
        ChatColor.WHITE -> 5
        ChatColor.BLACK -> 6
        ChatColor.PINK -> 7
        ChatColor.ORANGE -> 8
        ChatColor.PURPLE -> 9
        ChatColor.GRAY -> 10
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(Official115Adapter::class.java.name)

        /** 诊断采样开关；默认关闭，不进入正常运行输出。 */
        val SAMPLING: Boolean = System.getenv("TSERVER_SAMPLE") == "1"
    }
}
