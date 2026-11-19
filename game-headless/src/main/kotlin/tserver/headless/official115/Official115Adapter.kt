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
import tserver.game.LobbyWritePrecondition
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
import tserver.game.OperationFailureCode
import tserver.game.EXECUTION_NOT_STARTED
import tserver.game.operationRejectionDetail
import tserver.game.rebuildRejection
import tserver.game.PlayerId
import tserver.game.PlayerKickRequest
import tserver.game.validKickReason
import tserver.game.RejectReason
import tserver.game.RoomControl
import tserver.game.RoomRequestId
import tserver.game.RoomRequestKind
import tserver.game.RoomRequestOfferResult
import tserver.game.RoomRequestReceipt
import tserver.game.RoomRequestReceiptStats
import tserver.game.RoomRequestResult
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
    private val officialMapsEnabled: Boolean = true,
    commandPrefixes: List<String> = listOf(".", "/"),
    private val modsDir: Path? = null,
    private val enabledMods: Set<String> = emptySet(),
    private val serverOnlyActions: Set<String> = emptySet(),
    private val requestedRegistrationCapacity: Int? = null,
    private val actionRules: tserver.game.UnitActionRuleTable = tserver.game.UnitActionRuleTable.compile(emptySet(), serverOnlyActions),
    private val serverNamespace: String? = null,
    private val createEngine: (Official115ClassLoader, Official115Bindings) -> Official115Engine,
) :
    //主机生命周期    // 观察匹配
    HostLifecycle, MatchObservation,
    // 锁步提交器      // 房间控制
    LockstepSubmitter, RoomControl, tserver.game.UnitGameplay {
    /** @param listenPort 官方房主监听端口；TCP 与 UDP 共用，校验后才交给运行时。
     * @param serverNamespace 部署持久化的 packet 161 server UUID；应与 Entry 一致，null 保留官方默认。 */
    constructor(gameDir: Path? = null, publicInfoQueryEnabled: Boolean = false, customMapsDir: Path? = null,
        officialMapsEnabled: Boolean = true,
        commandPrefixes: List<String> = listOf(".", "/"), listenPort: Int = 5123,
        modsDir: Path? = null, enabledMods: Set<String> = emptySet(), allowedUnitActions: Set<String> = emptySet(),
        serverOnlyActions: Set<String> = allowedUnitActions,
        spawnUnitTypes: Set<String>? = null,
        requestedCapacity: Int? = null, serverNamespace: String? = null) : this(
        gameDir, customMapsDir, officialMapsEnabled, commandPrefixes, modsDir, enabledMods, serverOnlyActions, requestedCapacity,
        tserver.game.UnitActionRuleTable.compile(allowedUnitActions, serverOnlyActions), serverNamespace, { loader, checked ->
            Official115EngineRuntime(loader, checked, requireNotNull(gameDir).toAbsolutePath().normalize(),
                publicInfoQueryEnabled, customMapsDir, listenPort,
                Official115Mods(loader, checked, modsDir, enabledMods), allowedUnitActions, spawnUnitTypes,
                requestedCapacity, serverNamespace)
        }) {
        Official115ListenPorts.requireValid(listenPort)
        require(requestedCapacity == null || requestedCapacity > 0) { "requestedCapacity 必须为正数" }
        Official115ServerNamespace.requireValid(serverNamespace)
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
    private val roomInput = Official115RoomInputInbox()
    private val rawInputs = java.util.concurrent.ArrayBlockingQueue<tserver.game.PlayerTextCommand>(64)
    private val rawInputGap = java.util.concurrent.atomic.AtomicBoolean()
    private val textCaptureSequence = java.util.concurrent.atomic.AtomicLong()
    private data class PendingConnectionEvent(
        val kind: tserver.game.ConnectionEvent.Kind,
        val connection: Any,
        val previousName: String? = null,
        val generation: MatchGeneration,
    )
    private val connectionEvents = ArrayBlockingQueue<PendingConnectionEvent>(256)
    private val droppedConnectionEvents = java.util.concurrent.atomic.AtomicLong()
    private val chatPrefixes = commandPrefixes.distinct().sortedByDescending { it.length }.also { prefixes ->
        require(prefixes.all { prefix -> prefix.isNotBlank() && prefix.length <= 8 &&
            prefix.first() !in "-[" && prefix.none { it.isWhitespace() || it.isISOControl() } }) {
            "聊天命令前缀无效，- 与 [ 保留给原版兼容入口"
        }
    }
    @Volatile
    private var mapEntries: List<Official115MapEntry> = emptyList()
    private val identities = IdentityHashMap<Any, PlayerIdentity>()
    /** 关闭事实先于下一次 drain 到达时，阻止采样把同一连接误认成新连接。 */
    private val callbackClosed = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    /** 本代次参赛玩家缓存；网络连接消失后仍保留最后的官方状态采样。 */
    // 对局内不允许换槽：以官方槽位关联本代参赛身份，跨 quick resync 对象重建。
    // 连接 PlayerId 仍随重连退役，避免旧消息目标被投递给新连接。
    private val matchParticipants = linkedMapOf<Int, tserver.game.PlayerView>()
    private var participantMatchId: String? = null
    private var participantGeneration: MatchGeneration? = null
    @Volatile private var startTransition = false
    private val instanceId = UUID.randomUUID().toString()
    /** 每个适配器唯一；关房重建后的旧连接引用不会命中新会话。 */
    private val sessionId = SessionId("official-115-$instanceId")
    private var nextJoinSequence = 0L
    @Volatile private var controllerConnection: Any? = null
    private var controller: PlayerId? = null
    @Volatile private var availablePlayerSlots: Int? = null
    /** 官方对局内槽位固定；用于重连后恢复控制角色和回调快速准入，不用作操作目标。 */
    @Volatile private var matchControllerSlot: Int? = null
    @Volatile private var publishedReport = EngineReport(EnginePhase.ABSENT, sessionId, MatchGeneration(0), null)
    private val generation get() = publishedReport.generation
    private val epoch get() = publishedReport.epoch
    private val epochLock = Any()
    private var observedResyncCount = -1
    @Volatile private var pendingStart = false
    @Volatile private var returning = false
    private var returnDelaySeconds = 0
    /** 默认 false：保留官方英文返厅通知，供提示插件启停失败时回退。 */
    @Volatile private var returnAnnouncementsManaged = false
    @Volatile private var checksumAdmission: Official115ChecksumAdmissionPolicy? = null
    @Volatile private var directModSync: Official115DirectModSyncHandler? = null
    @Volatile private var registrationAdmission: tserver.game.RegistrationAdmission? = null
    private val admissionConnections = IdentityHashMap<Any, tserver.room.ConnectionId>()
    /** Guarded by admissionConnections; populated only after this exact connection commits admission. */
    private val admissionAccounts = IdentityHashMap<Any, tserver.game.AuthenticatedPlayerAccount?>()
    @Volatile private var matchStartEnabled = true
    @Volatile private var entryChat: ((PlayerId, String) -> Unit)? = null

    /** Entry workers permanently disable starting before any listener is opened. */
    fun disableMatchStart() { check(!ready); matchStartEnabled = false }
    /** Callback only enqueues entry input; it must never wait for the room/game thread. */
    fun setEntryChat(handler: (PlayerId, String) -> Unit) { check(!ready); entryChat = handler }

    /** 在开放监听前安装；运行中不能替换准入权威。 */
    fun setRegistrationAdmission(policy: tserver.game.RegistrationAdmission) {
        check(!ready) { "Admission must be configured before opening the engine" }
        registrationAdmission = policy
    }

    private fun registrationConnectionId(connection: Any): tserver.room.ConnectionId? = synchronized(admissionConnections) {
        admissionConnections[connection] ?: if (admissionConnections.size >= 512) null else
            tserver.room.ConnectionId(UUID.randomUUID().toString()).also { admissionConnections[connection] = it }
    }

    /** Called inside the official registered callback, after c.z has been bound/restored.
     * Do not sample connections() here: it waits for the game thread under official locks. */
    private fun registrationSlot(connection: Any): Int? = try {
        val player = connection.javaClass.getField("z").get(connection)
        player?.javaClass?.getField("k")?.getInt(player)?.takeIf { it >= 0 }
    } catch (_: Exception) { null }

    /** Ordinary registration slot ceiling, not total spectator capacity. Null before load/after close.
     * Caller should construct a fail-closed local ledger only after a successful load. */
    fun registrationCapacity(): Int? = if (ready && !destroyed)
        engine?.registrationCapacity()?.takeIf { it > 0 } else null

    /** Actual loaded backend support, not the caller's configuration declaration. False before load. */
    fun supportsDeferredRegistration(): Boolean = ready && !destroyed &&
        registrationAdmission is tserver.game.DeferredRegistrationAdmission && engine?.supportsDeferredRegistration() == true

    /** Host-loop bounded nonblocking resume pump; never waits for the game thread. */
    fun pollDeferredRegistrations(): Int = if (ready && !destroyed) engine?.pollDeferredRegistrations() ?: 0 else 0

    private data class PlayerIdentity(
        val id: PlayerId,
        val joinSequence: Long,
        val generation: MatchGeneration,
        val slot: Int,
        // 仅由名册采样更新；注册事件尚未采样时不能据此透传原版踢人。
        val connected: Boolean = false,
        val remoteHuman: Boolean = false,
        val ai: Boolean = false,
    )

    fun ports(): GamePorts = GamePorts(this, this, this, this, this)

    /** 已加载 Mod 的不可变导出描述；此处不执行 IO 或引擎采样。 */
    fun modExports(): List<Official115ModExport>? = engine?.modExports

    /** 只由图鉴权通过后安装；null 表示严格保留原版包 110 校验。 */
    fun setChecksumAdmission(policy: Official115ChecksumAdmissionPolicy?) {
        checksumAdmission = policy
        engine?.setChecksumAdmission(policy)
    }

    /** Install before loading/opening the engine; the handler never runs on a game thread. */
    fun setDirectModSync(handler: Official115DirectModSyncHandler) {
        check(engine == null && !ready) { "Direct mod sync must be configured before engine startup" }
        directModSync = handler
    }

    /** 当前真实单位表校验和；只在开房成功后非空。 */
    fun unitsChecksum(): Int? = engine?.unitsChecksum()
    /** Direct sync shares the nonblocking ordinary-slot sample used by API11 admission. */
    fun admissionCapacity(): Int? = registrationCapacity()

    /** 接受开局后代次先推进、地图稍后加载；这个窗口也不能再接收预同步。 */
    fun acceptsPreJoinModSync(): Boolean = engine?.startAttempt?.rebuildRequired != true && !pendingStart && !returning && report().phase == EnginePhase.LOBBY

    private fun failedStart(): OperationResult.Rejected? = if (destroyed) null else
        engine?.startAttempt?.takeIf { it.rebuildRequired }?.rebuildRejection()

    /** Queue at most one lightweight game-thread refresh, then return a single immutable publication. */
    override fun report(): EngineReport {
        refreshReport(await = false)
        val last = publishedReport
        if ((last.phase == EnginePhase.LOBBY || last.phase == EnginePhase.IN_MATCH) && engine?.gameThreadAlive == false) {
            return last.copy(phase = EnginePhase.READY, tick = null, matchTimeOrigin = null)
        }
        return last
    }

    @Synchronized
    override fun snapshot(): MatchSnapshot {
        // Reentrant observation during acceptance is not a confirmed new-generation boundary.
        // Other host lifecycle calls serialize on this monitor; the game task never takes it.
        if (startTransition) return MatchSnapshot(sessionId, generation, null, emptyList())
        val runtime = if (ready && !destroyed) engine else null
        val scope = generation
        var report = publishedReport
        val observation = runtime?.observe { facts -> report = publishReport(runtime, scope, facts) }
        availablePlayerSlots = observation?.registrationCapacity
        val matching = report.phase == EnginePhase.IN_MATCH
        val start = observation?.start?.takeIf { matching && it.facts?.generation == generation }
        val records = observation?.connections.orEmpty()
        reconcileIdentities(records)
        val (accounts, registeredConnections) = synchronized(admissionConnections) {
            IdentityHashMap(admissionAccounts) to IdentityHashMap<Any, tserver.room.ConnectionId>().also { copy ->
                admissionConnections.forEach { (connection, id) -> if (admissionAccounts.containsKey(connection)) copy[connection] = id }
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
                    team = record.teamIndex?.let { if (it == -3) null else if (it < 0) LobbyTeam.Auto else LobbyTeam.Fixed(it) },
                    pingMillis = record.pingMillis,
                    ai = record.ai,
                    spectator = record.spectator,
                    matchState = record.matchState,
                    clientFingerprint = record.fingerprint,
                    authenticatedAccount = if (record.connected && record.remoteHuman && !record.ai)
                        accounts[record.connection] else null,
                    registrationConnection = if (record.connected && record.remoteHuman && !record.ai)
                        registeredConnections[record.connection] else null,
                )
            }
        }
        val participants = synchronized(matchParticipants) {
            val logicalId = start?.origin?.matchId
            if (participantGeneration != generation || (logicalId != null && participantMatchId != logicalId)) {
                matchParticipants.clear()
                participantGeneration = generation
                participantMatchId = logicalId
            }
            if (report.phase != EnginePhase.IN_MATCH) {
                matchParticipants.clear()
                participantMatchId = null
                players
            } else {
                // Seed with the actual start facts, including AI/spectators and people with no connection.
                // Current outcome reads update participant state, never the frozen start collection.
                start?.participants?.forEach { player -> matchParticipants.putIfAbsent(player.slot, player) }
                matchParticipants.replaceAll { _, player -> player.copy(connected = false, pingMillis = null) }
                records.forEach { record ->
                    if (record.player == null || record.slot < 0) return@forEach
                    val state = record.matchState ?: return@forEach
                    val connectionIdentity = synchronized(identities) { identities[record.connection] }
                    val previous = matchParticipants[record.slot]
                    val identity = connectionIdentity
                        ?: previous?.let {
                            PlayerIdentity(it.id, it.joinSequence, generation, record.slot)
                        }
                        ?: PlayerIdentity(PlayerId("offline-${generation.value}-slot-${record.slot}"), 0L,
                            generation, record.slot)
                    val participantId = matchParticipants[record.slot]?.participantId
                        ?: tserver.game.MatchParticipantId("official-115-${logicalId ?: generation.value}-slot-${record.slot}")
                    matchParticipants[record.slot] = tserver.game.PlayerView(
                        id = identity.id,
                        generation = generation,
                        slot = record.slot,
                        connected = record.connected,
                        remoteHuman = record.remoteHuman,
                        joinSequence = identity.joinSequence,
                        name = record.name,
                        team = record.teamIndex?.let {
                            if (it == -3) null else if (it < 0) LobbyTeam.Auto else LobbyTeam.Fixed(it)
                        },
                        pingMillis = record.pingMillis,
                        ai = record.ai,
                        spectator = record.spectator,
                        matchState = state,
                        participantId = participantId,
                        clientFingerprint = record.fingerprint,
                        // Offline outcome samples retain entrant identity. A new live connection
                        // must bring its own admission principal; slot/name/fingerprint cannot grant it.
                        authenticatedAccount = when {
                            !record.connected || connectionIdentity == null -> previous?.authenticatedAccount
                            !record.remoteHuman || record.ai -> null
                            accounts.containsKey(record.connection) -> accounts[record.connection]
                            else -> previous?.takeIf {
                                // A close callback can precede the next official offline sample.
                                // Only the same connection PlayerId may retain its copied principal.
                                it.id == connectionIdentity.id
                            }?.authenticatedAccount
                        },
                    )
                }
                matchParticipants.values.toList()
            }
        }
        return MatchSnapshot(
            sessionId = report.sessionId,
            generation = report.generation,
            tick = report.tick,
            players = players.map { player -> player.copy(
                participantId = participants.firstOrNull { it.slot == player.slot }?.participantId,
            ) },
            participants = participants,
            controller = if (report.phase == EnginePhase.IN_MATCH) {
                players.firstOrNull { it.slot == matchControllerSlot && it.connected && it.remoteHuman }?.id
            } else controller?.takeIf { id -> players.any { it.id == id && it.connected && it.remoteHuman } },
            teamsLocked = observation?.teamsLocked,
            lobbySettings = observation?.lobbySettings,
            lobbyRules = observation?.lobbyRules,
            startAttempt = report.startAttempt,
            matchRules = observation?.matchRules,
            startFacts = start?.facts,
            startParticipants = start?.participants,
        )
    }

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
        synchronized(identities) { invalidateRoomRequests() }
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
            val loader = Official115ClassLoader.open(dir, requestedCapacity = requestedRegistrationCapacity, serverOnlyActions = serverOnlyActions, actionRules = actionRules,
                registrationSuspensionEnabled = registrationAdmission is tserver.game.DeferredRegistrationAdmission,
                serverNamespace = serverNamespace,
                retirementSerializationEnabled = true)
            // 先登记所有权，后续任一步失败都由 releaseResources() 清理。
            gameLoader = loader
            val checked = Official115Bindings.inspect(loader)
            bindings = checked
            val worker = Official115Initialization()
            initialization = worker
            val runtime = createEngine(loader, checked)
            engine = runtime
            runtime.setReturnAnnouncementsManaged(returnAnnouncementsManaged)
            runtime.setChecksumAdmission(checksumAdmission)
            runtime.setDirectModSync(directModSync)
            runtime.setSlotAdmission(registrationAdmission)
            if (registrationAdmission is tserver.game.DeferredRegistrationAdmission && !runtime.supportsDeferredRegistration()) {
                releaseResources()
                return OperationResult.Rejected(RejectReason.UNSUPPORTED)
            }
            worker.call { runtime.start() }
            (registrationAdmission as? tserver.game.DeferredRegistrationAdmission)?.let { admission ->
                check(runtime.installDeferredRegistration(admission, ::registrationConnectionId, { generation.value })) {
                    "Deferred registration is unsupported by this backend"
                }
            }
            mapEntries = Official115MapCatalog.scanDirectories(dir, customMapsDir, officialMapsEnabled)
            runtime.installCallbacks(callbacksFor(runtime))
            engineDir = dir
            lateinit var initial: Official115ReportFacts
            runtime.observeReport(await = true) { initial = requireNotNull(it) }
            synchronized(epochLock) {
                publishedReport = reportFrom(generation, initial, sampledEpoch(initial.resyncCount))
                ready = true
            }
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
                markDestroyed()
            } finally {
                if (interrupted) Thread.currentThread().interrupt()
            }
            if (error is Error && error !is LinkageError) throw error
            LOG.log(Level.WARNING, "官方无头环境准备失败：$dir", error)
            OperationResult.Rejected(RejectReason.LOAD_FAILED)
        }
    }

    /** Per-runtime callback binding; resource installation remains in load(), identity/state stay here. */
    private fun callbacksFor(runtime: Official115Engine): Official115CallbackSink = object : Official115CallbackSink {
        override fun controller(connection: Any?): Boolean = connection != null && connection === controllerConnection
        override fun chat(connection: Any?, first: String?, second: String?): Boolean {
            entryChat?.let { handler ->
                val player = synchronized(identities) { identities[connection]?.id }
                if (player != null && second != null && second.length <= 256) handler(player, second)
                return false
            }
            val capturedRaw = Official115RawChatCapture.take(connection, second)
            val rawText = capturedRaw.text
            if (!capturedRaw.complete || rawText != null && rawText.length > 1024) offerLobby(connection) { identity ->
                if (!rawInputs.offer(tserver.game.PlayerTextCommand(identity.id, sessionId, identity.generation, "", "",
                    dispatchCommand = false, captureSequence = textCaptureSequence.incrementAndGet(), historyComplete = false))) rawInputGap.set(true)
            }
            val route = Official115ChatRouting.route(rawText, chatPrefixes)
            if (route is Official115ChatRouting.Route.HostCommand) {
                // Authentication and non-blocking submission stay with the adapter.
                if (route.text.length <= 1024) offerLobby(connection) { identity ->
                    offerRoomRequest(identity, tserver.game.PlayerTextCommand(identity.id, sessionId, identity.generation, route.text, rawText.orEmpty(),
                        captureSequence = textCaptureSequence.incrementAndGet()))
                }
                return false
            }
            // Native/ordinary input must also be observable, without executing it as a host command.
            if (capturedRaw.complete && rawText != null && rawText.length <= 1024) offerLobby(connection) { identity ->
                if (!rawInputs.offer(tserver.game.PlayerTextCommand(identity.id, sessionId, identity.generation,
                    "", rawText, dispatchCommand = false, captureSequence = textCaptureSequence.incrementAndGet()))) rawInputGap.set(true)
            }
            if (route is Official115ChatRouting.Route.Chat) return true
            route as Official115ChatRouting.Route.NativeCommand
            val command = route.command
            val argument = route.argument
            when {
                command == "self_move" || command == "self_team" -> {
                    when (val parsed = Official115SelfMemberCommands.parse(command, argument)) {
                        is Official115SelfMemberCommands.Result.Parsed.Move -> offerLobby(connection) { actor ->
                            if (actor.generation == generation && actor.connected && actor.remoteHuman && !actor.ai &&
                                connection !in callbackClosed) offerRoomRequest(actor, LobbyRequest(
                                RoomActor.Player(actor.id), actor.generation, LobbyAction.MovePlayer(actor.id,
                                    parsed.position, parsed.team, expectedSlot = actor.slot,
                                    expectedJoinSequence = actor.joinSequence, selfService = true)))
                        }
                        is Official115SelfMemberCommands.Result.Parsed.SetTeam -> offerLobby(connection) { actor ->
                            if (actor.generation == generation && actor.connected && actor.remoteHuman && !actor.ai &&
                                connection !in callbackClosed) offerRoomRequest(actor, LobbyRequest(
                                RoomActor.Player(actor.id), actor.generation, LobbyAction.SetTeam(actor.id,
                                    parsed.team, expectedSlot = actor.slot, expectedJoinSequence = actor.joinSequence,
                                    selfService = true)))
                        }
                        is Official115SelfMemberCommands.Result.Rejected -> offerLobby(connection) { actor ->
                            if (actor.generation == generation && actor.connected && actor.remoteHuman &&
                                connection !in callbackClosed) roomInput.reject(
                                MessageConnectionRef(sessionId, instanceId, actor.id), parsed.code.name)
                        }
                        Official115SelfMemberCommands.Result.NotHandled -> Unit
                    }
                    // Never fall through into the native parser after admission/policy rejection.
                    return false
                }
                command.takeWhile { !it.isWhitespace() } == "kick" -> {
                    // 原版按钮使用 1 基槽位；这里只绑定当下连接身份，不等待游戏线程。
                    val position = argument.takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
                        ?.toIntOrNull()?.takeIf { it > 0 } ?: return false
                    synchronized(identities) {
                        if (destroyed || !ready || returning) return false
                        val actor = identities[connection]?.takeIf {
                            it.connected && it.remoteHuman && !it.ai && it.generation == generation
                        } ?: return false
                        // 入口只读缓存挡住普通玩家灌队列；最终权限仍由会话与游戏线程复查。
                        val matchSlot = matchControllerSlot
                        val admitted = if (matchSlot != null) matchSlot >= 0 && actor.slot == matchSlot
                            else connection === controllerConnection
                        if (!admitted) return false
                        val target = identities.values.singleOrNull {
                            it.slot == position - 1 && it.connected && it.generation == actor.generation
                        } ?: run {
                            LOG.info("踢出目标不存在或名册尚未更新，请刷新玩家列表后重试")
                            return false
                        }
                        // -qc 的管理命令不能放回原版解析器；绑定 AI 身份，排队后走官方 f(Player)。
                        if (target.ai && !target.remoteHuman) {
                            offerRoomRequest(actor, LobbyRequest(RoomActor.Player(actor.id), actor.generation,
                                LobbyAction.RemovePlayer(target.id)))
                            return false
                        }
                        if (!target.remoteHuman || target.ai) return false
                        offerRoomRequest(actor, PlayerKickRequest(
                            RoomActor.Player(actor.id), sessionId, actor.generation, target.id,
                        ))
                    }
                    return false
                }
                command == "start" -> {
                    if (argument.isNotEmpty()) {
                        LOG.info("开局命令不接受参数，已忽略：[$second]")
                        return false
                    }
                    offerLobby(connection) { identity ->
                        offerRoomRequest(identity, ControllerStartRequest(identity.id, identity.generation))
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
                        offerRoomRequest(actor, LobbyRequest(RoomActor.Player(actor.id), actor.generation, action))
                    }
                    return false
                }
                command == "addai" -> {
                    if (argument.isNotEmpty()) {
                        LOG.info("加 AI 命令不接受参数，已忽略：[$second]")
                        return false
                    }
                    offerLobby(connection) { identity ->
                        offerRoomRequest(identity,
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
                        offerRoomRequest(identity, LobbyRequest(
                            RoomActor.Player(identity.id), identity.generation,
                            LobbyAction.UpdateSettings(tserver.game.LobbySettingsPatch(map = selected.entry.selection())),
                        ))
                    }
                    return false
                }
                command in Official115LobbySettings.RULE_COMMANDS -> {
                    val patch = Official115LobbySettings.patch(command, argument)
                    if (patch == null) {
                        val expected = when (command) {
                            "unitcap", "unit_cap" -> "1..1000000 的整数"
                            "income" -> "大于0的有限数值"
                            "credits" -> "原版资金档位或支持的金额"
                            "fog" -> "off/basic/los"
                            "ai" -> "-2..3"
                            "startingunits" -> "0..255 的目录ID"
                            else -> "true/false 或 on/off"
                        }
                        val explanation = "INVALID_ARGUMENT：" + command + " 需要" + expected + "；未执行。"
                        LOG.info(explanation)
                        offerLobby(connection) { identity -> roomInput.reject(
                            MessageConnectionRef(sessionId, instanceId, identity.id), "INVALID_ARGUMENT", explanation) }
                        return false
                    }
                    offerLobby(connection) { identity ->
                        offerRoomRequest(identity,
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
        override fun beforeRegistration(connection: Any?, query: String?): String? {
            return beforeRegistrationExisting(connection, query, null)
        }
        override fun beforeRegistrationExisting(connection: Any?, query: String?, existingPlayer: Any?): String? {
            if (runtime.startAttempt?.rebuildRequired == true) return "Map loading failed; administrator must rebuild this room"
            val policy = registrationAdmission ?: return null
            if (connection == null) return "Admission unavailable"
            if (!runtime.validateDeferredRegistration(connection)) return "Admission no longer valid"
            val id = registrationConnectionId(connection) ?: return "Admission busy"
            return try {
                val existingSlot = existingPlayer?.let { runtime.existingPlayerSlot(it) }
                policy.beforeRegisterExisting(id, query, existingSlot)
            } catch (_: Exception) { "Admission unavailable" }
        }
        override fun startSucceeded() { if (runtime.startAttempt?.rebuildRequired != true) pendingStart = true }
        override fun startFailed(attempt: tserver.game.MatchStartAttempt) {
            synchronized(epochLock) {
                if (runtime === engine && ready && !destroyed && attempt.generation == generation) {
                    val phase = if (publishedReport.phase == EnginePhase.IN_MATCH) EnginePhase.LOBBY else publishedReport.phase
                    publishedReport = EngineReport(phase, sessionId, generation, null, epoch, startAttempt = attempt)
                }
            }
            LOG.warning("Start attempt failed: attempt=" + attempt.attemptId + " generation=" + attempt.generation.value +
                " code=" + attempt.failureCode + " rebuildRequired=true reason=" + attempt.failureReason)
        }
        override fun playerRegistered(connection: Any?, name: String?, previousName: String?) {
            if (connection != null && !runtime.validateDeferredRegistration(connection)) {
                runtime.rejectRegistration(connection); return
            }
            val policy = registrationAdmission
            var admittedId: tserver.room.ConnectionId? = null
            var account: tserver.game.AuthenticatedPlayerAccount? = null
            if (policy != null && connection != null) {
                val accepted = synchronized(admissionConnections) {
                    val id = admissionConnections[connection] ?: return@synchronized false
                    try {
                        if (!policy.registeredSlot(id, registrationSlot(connection))) return@synchronized false
                        // registeredSlot may consume the ticket. Copy only the post-commit principal,
                        // before closed can remove it; never recover it from a client assertion.
                        account = policy.authenticatedAccount(id)
                        admittedId = id
                        true
                    } catch (_: Exception) { false }
                }
                if (!accepted) { runtime.rejectRegistration(connection); return }
            }
            // Never take the deferred bridge monitor while holding admissionConnections:
            // the bridge also calls registrationConnectionId while holding its own monitor.
            if (connection != null && !runtime.deferredRegistrationSucceeded(connection)) {
                runtime.rejectRegistration(connection); return
            }
            val published = synchronized(admissionConnections) {
                if (admittedId != null && admissionConnections[connection] != admittedId) false
                else {
                    if (connection != null) {
                        admissionAccounts[connection] = account
                    }
                    offerConnectionEvent(connection, tserver.game.ConnectionEvent.Kind.REGISTERED, previousName)
                    true
                }
            }
            if (!published && connection != null) runtime.rejectRegistration(connection)
        }
        override fun connectionClosed(connection: Any?, name: String?) {
            if (connection != null) {
                runtime.deferredConnectionClosed(connection)
                synchronized(admissionConnections) {
                    val id = admissionConnections.remove(connection)
                    admissionAccounts.remove(connection)
                    // Same monitor as registeredSlot + principal capture, so close cannot interleave.
                    try { if (id != null) registrationAdmission?.closed(id) }
                    finally { offerConnectionEvent(connection, tserver.game.ConnectionEvent.Kind.CLOSED) }
                }
            }
            if (connection != null) checksumAdmission?.connectionClosed(connection)
        }
    }

    /** 实际开房在官方游戏线程执行；返回成功且 socket 已监听后才报告 LOBBY。 */
    @Synchronized
    override fun openLobby(): OperationResult {
        failedStart()?.let { return it }
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (!ready) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        return try {
            val runtime = requireNotNull(engine)
            val capacity = requireNotNull(initialization).call { runtime.ensureRegistrationCapacity() }
            if (capacity is OperationResult.Rejected) {
                return capacity
            }
            val opened = requireNotNull(initialization).call(
                timeoutMillis = Official115OperationTimeouts.OPEN_LOBBY_CALL_MILLIS,
            ) { runtime.openLobbyResult() }
            if (opened == OperationResult.Accepted && refreshReport(await = true)?.lobbyOpen == true) OperationResult.Accepted
            else if (opened is OperationResult.Rejected) opened
            else OperationResult.Rejected(RejectReason.OPEN_FAILED)
        } catch (error: Throwable) {
            // 超时后不确定请求是否已执行；关闭整个会话，禁止自动重发或报告开房成功。
            markDestroyed()
            val wasInterrupted = Thread.interrupted()
            try { releaseResources() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            if (wasInterrupted || error is InterruptedException) Thread.currentThread().interrupt()
            if (error is Error && error !is LinkageError) throw error
            LOG.log(Level.WARNING, "官方开房失败，会话已关闭", error)
            OperationResult.Rejected(RejectReason.OPEN_FAILED)
        }
    }

    /** 可信服务端入口；玩家必须使用带身份与代次的 startMatchAsController。 */
    @Synchronized
    override fun startMatch(): OperationResult = startMatchInternal(null)

    /** Conditional server start; expected facts are checked at the final official game-thread boundary. */
    @Synchronized
    override fun startMatch(expected: LobbyWritePrecondition): OperationResult = startMatchInternal(expected)

    private fun startMatchInternal(expected: LobbyWritePrecondition?): OperationResult {
        failedStart()?.let { return it }
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (report().phase != EnginePhase.LOBBY) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        val controllerSlot = synchronized(identities) {
            identities[controllerConnection]?.takeIf { it.connected && it.remoteHuman && !it.ai }?.slot
        }
        return beginMatch(controllerSlot, expected = expected)
    }

    /**
     * 控制本适配器调用官方 {@code d(float)} 时是否隐藏那一条英文返厅倒计时通知。
     *
     * 默认 false，官方通知照常广播；切换只影响本适配器自己的那次同步调用，
     * 不改变计时、返厅包和清理逻辑，也不影响其他系统消息或玩家聊天。
     */
    @Synchronized
    fun setReturnAnnouncementsManaged(enabled: Boolean) {
        returnAnnouncementsManaged = enabled
        engine?.setReturnAnnouncementsManaged(enabled)
    }

    @Synchronized
    override fun setGamePaused(request: tserver.game.GamePauseRequest): tserver.game.GamePauseResult {
        if (request.sessionId != sessionId || request.generation != generation) return tserver.game.GamePauseResult.STALE
        if (destroyed || returning || report().phase != EnginePhase.IN_MATCH) return tserver.game.GamePauseResult.WRONG_PHASE
        val actor = request.actor
        val connection = if (actor is RoomActor.Player) synchronized(identities) {
            identities.entries.singleOrNull { it.value.id == actor.id && it.value.generation == request.generation &&
                it.value.connected && it.value.remoteHuman && !it.value.ai && it.key !in callbackClosed }?.key
        } else null
        if (actor is RoomActor.Player && connection == null) return tserver.game.GamePauseResult.NOT_ALLOWED
        return engine?.setGamePaused(request.paused, connection) ?: tserver.game.GamePauseResult.UNSUPPORTED
    }

    /** 只请求官方返厅；完成由 pollLifecycle 核对并推进代次。 */
    @Synchronized
    override fun returnToLobby(delaySeconds: Int): OperationResult {
        failedStart()?.let { return it }
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (delaySeconds !in 0..3600) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        if (returning) return if (delaySeconds == returnDelaySeconds) OperationResult.Accepted
            else OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (report().phase != EnginePhase.IN_MATCH) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        returning = true
        returnDelaySeconds = delaySeconds
        if (engine?.returnToLobby(delaySeconds) != true) {
            returning = false
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        return OperationResult.Accepted
    }

    @Synchronized
    override fun pollLifecycle() {
        if (!returning || destroyed) return
        if (engine?.pollReturnToLobby() != true) return
        engine?.invalidateDeferredRegistrations()
        discardConnectionEventsForGenerationChange()
        synchronized(matchParticipants) { matchParticipants.clear() }
        synchronized(identities) {
            synchronized(epochLock) {
                returning = false
                advanceGeneration()
            }
            invalidateRoomRequests(generation)
            identities.replaceAll { _, identity -> identity.copy(generation = generation) }
        }
        connectionEvents.clear()
        synchronized(identities) {
            identities.keys.toList().forEach { key -> if (key in callbackClosed) identities.remove(key) }
            callbackClosed.clear()
        }
        controller = null
        controllerConnection = null
        matchControllerSlot = null
        pendingStart = false
    }

    /** 停止官方线程，再释放初始化线程和加载器。失败时保留引用供再次清理。 */
    @Synchronized
    override fun destroy(): OperationResult {
        markDestroyed()
        synchronized(identities) { closeRoomRequests() }
        synchronized(matchParticipants) { matchParticipants.clear() }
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
        synchronized(epochLock) {
            ready = false
            if (!destroyed) publishedReport = EngineReport(EnginePhase.ABSENT, sessionId, generation, null, epoch)
        }
        synchronized(identities) {
            if (destroyed) closeRoomRequests() else invalidateRoomRequests()
        }
        engine?.invalidateDeferredRegistrations()
        engine?.let { runtime -> requireNotNull(initialization).call { runtime.close() } }
        engine = null
        synchronized(matchParticipants) { matchParticipants.clear() }
        participantMatchId = null
        participantGeneration = null
        val staleAdmissionIds = synchronized(admissionConnections) {
            admissionConnections.values.toList().also { admissionConnections.clear(); admissionAccounts.clear() }
        }
        staleAdmissionIds.forEach { id -> runCatching { registrationAdmission?.closed(id) } }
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
        return LobbyCatalog(generation, java.util.Collections.unmodifiableList(maps), emptyList(),
            if (officialMapsEnabled) emptySet() else setOf(tserver.game.LobbyMapType.SKIRMISH))
    }

    private fun startRejection(
        code: OperationFailureCode,
        context: Map<String, String> = emptyMap(),
        executionNotStarted: Boolean = true,
    ): OperationResult.Rejected {
        val values = LinkedHashMap(context)
        if (executionNotStarted) values[EXECUTION_NOT_STARTED] = "true"
        return OperationResult.Rejected(RejectReason.INVALID_STATE,
            operationRejectionDetail(code, "adapter", values))
    }

    private fun markDestroyed() = synchronized(epochLock) {
        destroyed = true
        publishedReport = EngineReport(EnginePhase.DESTROYED, sessionId, generation, null, epoch)
    }

    /** Both accepted start and confirmed return begin in a hosted room. Loading supplies its own origin. */
    private fun advanceGeneration(start: EngineReport? = null, attempt: tserver.game.MatchStartAttempt? = null) {
        val next = MatchGeneration(generation.value + 1)
        publishedReport = when {
            start == null || attempt?.rebuildRequired == true ->
                EngineReport(EnginePhase.LOBBY, sessionId, next, null, epoch, startAttempt = attempt?.takeIf { it.generation == next })
            start.epoch != epoch -> start.copy(epoch = epoch, tick = null)
            else -> start
        }
    }

    private fun refreshReport(await: Boolean): Official115ReportFacts? {
        val runtime = engine ?: return null
        val scope = generation
        if (!ready || destroyed || startTransition) return null
        var sampled: Official115ReportFacts? = null
        runtime.observeReport(await) { facts ->
            publishReport(runtime, scope, facts)
            if (await) sampled = facts
        }
        return sampled
    }

    private fun publishReport(runtime: Official115Engine, scope: MatchGeneration, facts: Official115ReportFacts?): EngineReport =
        synchronized(epochLock) {
            if (runtime !== engine || !ready || destroyed || startTransition || scope != generation) return publishedReport
            if (facts == null) {
                publishedReport = publishedReport.copy(phase = EnginePhase.READY, tick = null, matchTimeOrigin = null)
                return publishedReport
            }
            if (publishedReport.startAttempt?.rebuildRequired == true && facts.startAttempt?.rebuildRequired != true) return publishedReport
            reportFrom(scope, facts, sampledEpoch(facts.resyncCount)).also { publishedReport = it }
        }

    private fun reportFrom(scope: MatchGeneration, facts: Official115ReportFacts, sampled: tserver.game.SimulationEpoch): EngineReport {
        val phase = when {
            (returning || facts.inMatch) && facts.startAttempt?.rebuildRequired != true -> EnginePhase.IN_MATCH
            facts.lobbyOpen -> EnginePhase.LOBBY
            else -> EnginePhase.READY
        }
        val origin = if (returning) facts.origin ?: publishedReport.matchTimeOrigin else facts.origin
        return EngineReport(phase, sessionId, scope, facts.tick.takeIf { phase == EnginePhase.IN_MATCH },
            sampled, origin.takeIf { phase == EnginePhase.IN_MATCH }, facts.startAttempt)
    }

    private fun sampledEpoch(current: Int): tserver.game.SimulationEpoch {
        val previous = observedResyncCount
        observedResyncCount = current
        if (previous < 0 || previous == current) return epoch
        return tserver.game.SimulationEpoch(epoch.value + if (current > previous) (current - previous).toLong() else 1L)
    }

    private fun gameplayContext(current: Int): tserver.game.GameplayContext = synchronized(epochLock) {
        if (!ready || destroyed) return tserver.game.GameplayContext(sessionId, generation, epoch)
        val sampled = sampledEpoch(current)
        // A gameplay guard observes the epoch before returning to its caller. Its count alone
        // cannot date the previous tick in the new epoch.
        if (sampled != epoch) publishedReport = publishedReport.copy(epoch = sampled, tick = null)
        tserver.game.GameplayContext(sessionId, generation, epoch)
    }

    override fun readPlayerResources(query: tserver.game.PlayerResourceQuery): tserver.game.PlayerResourceResult {
        val frozen = query.copy(resourceKeys = query.resourceKeys.toSet())
        if (!frozen.valid()) return tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.INVALID_ARGUMENT)
        val runtime = engine
        if (!ready || destroyed || returning || startTransition || runtime == null) {
            return tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.NOT_READY)
        }
        return try { runtime.readPlayerResources(frozen, ::gameplayContext) } catch (error: Exception) {
            handleUnitFailure(error)
            tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.ENGINE_FAILURE)
        }
    }

    override fun readUnitResources(query: tserver.game.UnitResourceQuery): tserver.game.UnitResourceResult {
        val frozen = query.copy(resourceKeys = query.resourceKeys.toSet())
        if (!frozen.valid()) return tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.INVALID_ARGUMENT)
        val runtime = engine
        if (!ready || destroyed || returning || startTransition || runtime == null) {
            return tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.NOT_READY)
        }
        return try { runtime.readUnitResources(frozen, ::gameplayContext) } catch (error: Exception) {
            handleUnitFailure(error)
            tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.ENGINE_FAILURE)
        }
    }

    override fun readUnits(query: tserver.game.UnitQuery): tserver.game.UnitQueryResult {
        if (!query.valid()) return tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.INVALID_ARGUMENT)
        val runtime = engine
        if (!ready || destroyed || returning || runtime == null) {
            return tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
        }
        return try { runtime.readUnits(query, ::gameplayContext) }
        catch (error: Exception) {
            handleUnitFailure(error)
            tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.ENGINE_FAILURE)
        }
    }

    override fun countUnits(query: tserver.game.UnitCountQuery): tserver.game.UnitCountResult {
        if (!query.valid()) return tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.INVALID_ARGUMENT)
        val runtime = engine
        if (!ready || destroyed || returning || runtime == null) {
            return tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
        }
        // context 回调在真实采样任务内同步更新 volatile epoch，早于 Future.get 返回；
        // 会话的后置校验不能改成比较调用前的 report，也不能为了 resync 放行过期结果。
        return try { runtime.countUnits(query, ::gameplayContext) } catch (error: Exception) {
            handleUnitFailure(error)
            tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.ENGINE_FAILURE)
        }
    }

    override fun readActionRules(): tserver.game.UnitActionRulesResult {
        val runtime = engine
        if (!ready || destroyed || returning || runtime == null) {
            return tserver.game.UnitActionRulesResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
        }
        return try { runtime.readActionRules(::gameplayContext) } catch (error: Exception) {
            handleUnitFailure(error)
            tserver.game.UnitActionRulesResult.Rejected(tserver.game.UnitGameplayFailure.ENGINE_FAILURE)
        }
    }

    override fun submitUnitAction(request: tserver.game.UnitActionRequest): tserver.game.UnitActionSubmission {
        val runtime = engine
        if (!ready || destroyed || returning || runtime == null) {
            return tserver.game.UnitActionSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
        }
        return try { runtime.submitUnitAction(request, ::gameplayContext) }
        // 游戏线程等待超时或官方调用失败可能发生在入队之后，不能报未执行并诱导重试。
        catch (error: Exception) {
            handleUnitFailure(error)
            tserver.game.UnitActionSubmission.Unknown(request.target.context)
        }
    }

    override fun spawnUnit(request: tserver.game.UnitSpawnRequest): tserver.game.UnitSpawnSubmission {
        val runtime = engine
        if (!ready || destroyed || returning || runtime == null) {
            return tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
        }
        return try {
            runtime.spawnUnit(request, ::gameplayContext)
        } catch (error: Exception) {
            // 游戏线程超时或异常可能发生在入队之后，不能返回确定拒绝并诱导退款。
            handleUnitFailure(error)
            tserver.game.UnitSpawnSubmission.Unknown(tserver.game.GameplayContext(sessionId, generation, epoch))
        }
    }

    override fun supportsTrackedSpawns(): Boolean = ready && !destroyed && engine?.trackedSpawnsSupported == true

    @Synchronized
    override fun spawnGuardedUnit(request: tserver.game.GuardedUnitSpawnRequest): tserver.game.UnitSpawnSubmission {
        if (!request.valid()) return tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.INVALID_ARGUMENT)
        val runtime = engine
        if (!ready || destroyed || returning || startTransition || runtime == null)
            return tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
        if (!runtime.trackedSpawnsSupported) return tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
        return try { runtime.spawnGuardedUnit(request, ::gameplayContext) }
        catch (error: Exception) {
            handleUnitFailure(error)
            tserver.game.UnitSpawnSubmission.Unknown(request.expectedContext)
        }
    }

    private fun handleUnitFailure(error: Exception) {
        var cause: Throwable = error
        while (cause is java.lang.reflect.InvocationTargetException || cause is java.util.concurrent.ExecutionException) {
            val nested = cause.cause ?: break
            if (nested === cause) break
            cause = nested
        }
        if (cause is Error) throw cause
        if (cause is InterruptedException) Thread.currentThread().interrupt()
        LOG.log(Level.WARNING, "官方单位读写调用失败", cause)
    }

    /** Snapshot only real connected remote humans in a ready lobby or active match. */
    override fun messageSnapshot(): MessageRoomSnapshot? {
        if (destroyed || !ready) return null
        val report = report()
        if (report.phase != EnginePhase.LOBBY && report.phase != EnginePhase.IN_MATCH) return null
        val records = try { engine?.connections().orEmpty() } catch (_: Exception) { return null }
        reconcileIdentities(records)
        synchronized(identities) {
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
    override fun supportsConnectionRedirect(): Boolean = engine?.supportsRedirect() == true && ready && !destroyed

    override fun redirectConnection(request: tserver.game.ConnectionRedirectRequest): tserver.room.RedirectSubmission {
        if (destroyed || !ready || report().phase !in setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH))
            return tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.NOT_READY)
        val target = request.target
        if (target.sessionId != sessionId || target.instanceId != instanceId)
            return tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.STALE_CONNECTION)
        val runtime = engine ?: return tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.NOT_READY)
        if (!runtime.supportsRedirect()) return tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.UNSUPPORTED)
        val connection = synchronized(identities) {
            identities.entries.firstOrNull { it.value.id == target.player }?.key
        } ?: return tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.STALE_CONNECTION)
        return try {
            if (runtime.sendRedirect(connection, request.endpoint)) tserver.room.RedirectSubmission.Submitted
            else tserver.room.RedirectSubmission.Rejected(tserver.room.RoomFailure.STALE_CONNECTION)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            tserver.room.RedirectSubmission.Unknown
        }
    }

    override fun sendMessage(target: MessageConnectionRef, frame: ChatFrame): ChatSendResult {
        if (destroyed || !ready || report().phase !in setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)) {
            return ChatSendResult.Rejected(ChatSendFailure.NOT_READY)
        }
        if (target.sessionId != sessionId || target.instanceId != instanceId) {
            return ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET)
        }
        val messageAppearance = frame.appearance
        if (!validChatText(frame.text) || (messageAppearance is MessageAppearance.ServerLabel &&
                !tserver.game.validMessageLabel(messageAppearance.label))
        ) return ChatSendResult.Rejected(ChatSendFailure.INVALID_CONTENT)
        val connection = synchronized(identities) {
            identities.entries.firstOrNull { it.value.id == target.player }?.key
        } ?: return ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET)
        // 引擎会在同一个游戏线程任务内检查真人、断开标记和连接表，再发送；
        // 不在每一帧前额外采样整张名册，避免消息分段放大跨线程往返。
        val (sender, colorIndex) = when (val appearance = frame.appearance) {
            MessageAppearance.Plain -> null to -1
            is MessageAppearance.ServerLabel -> appearance.label to officialChatColorIndex(appearance.color)
        }
        val runtime = engine ?: return ChatSendResult.Rejected(ChatSendFailure.NOT_READY)
        val submitted = try {
            runtime.sendTargetedChat(connection, frame.text, sender, colorIndex)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            return ChatSendResult.Rejected(ChatSendFailure.ENGINE_FAILURE)
        }
        return if (submitted) ChatSendResult.Submitted
        else ChatSendResult.Rejected(ChatSendFailure.STALE_TARGET)
    }

    override fun submit(command: LockstepCommand): Submission {
        val lifecycleReason = reason()
        if (lifecycleReason != RejectReason.UNSUPPORTED || refreshReport(await = true)?.inMatch != true) {
            return Submission.Rejected(lifecycleReason)
        }
        if (command.generation != generation || command.epoch != epoch) {
            return Submission.Rejected(RejectReason.STALE_GENERATION)
        }
        return Submission.Rejected(RejectReason.UNSUPPORTED)
    }

    override fun drainTextCommands(): List<tserver.game.PlayerTextCommand> {
        return roomInput.drainText()
    }

    override fun supportsPlayerTextInputs(): Boolean = true

    override fun drainPlayerTextInputs(): List<tserver.game.PlayerTextCommand> = synchronized(identities) {
        val inputs = arrayListOf<tserver.game.PlayerTextCommand>()
        inputs.addAll(roomInput.drainText())
        rawInputs.drainTo(inputs)
        if (rawInputGap.getAndSet(false)) identities.values.distinctBy { it.id }.forEach { identity ->
            inputs.add(tserver.game.PlayerTextCommand(identity.id, sessionId, identity.generation, "", "",
                dispatchCommand = false, captureSequence = textCaptureSequence.incrementAndGet(), historyComplete = false))
        }
        inputs.sortedBy { it.captureSequence }
    }

    override fun completeStartRequest(request: ControllerStartRequest, result: RoomRequestResult): RoomRequestReceipt? =
        roomInput.complete(request, result)

    override fun completeLobbyRequest(request: LobbyRequest, result: RoomRequestResult): RoomRequestReceipt? =
        roomInput.complete(request, result)

    override fun completeKickRequest(request: PlayerKickRequest, result: RoomRequestResult): RoomRequestReceipt? =
        roomInput.complete(request, result)

    override fun completeTextCommand(request: tserver.game.PlayerTextCommand, result: RoomRequestResult): RoomRequestReceipt? =
        roomInput.complete(request, result)

    override fun roomRequestReceipt(id: RoomRequestId): RoomRequestReceipt? = roomInput.receipt(id)
    override fun roomRequestReceipts(): List<RoomRequestReceipt> = roomInput.receipts()
    override fun roomRequestReceiptStats(): RoomRequestReceiptStats = roomInput.stats()

    override fun drainConnectionEvents(): List<tserver.game.ConnectionEvent> {
        val pending = ArrayList<PendingConnectionEvent>(connectionEvents.size)
        connectionEvents.drainTo(pending)
        val dropped = droppedConnectionEvents.getAndSet(0L)
        if (dropped != 0L) LOG.warning("官方连接事件队列溢出，丢失 $dropped 条；后续由名册采样对账")
        return pending.mapNotNull { event ->
            // 先结算关闭，再判断代次；过期事件只不发布，不能让旧连接在采样中复活。
            val closedIdentity = if (event.kind == tserver.game.ConnectionEvent.Kind.CLOSED)
                retireConnection(event.connection) else null
            if (event.generation != generation) {
                return@mapNotNull null
            }
            when (event.kind) {
                tserver.game.ConnectionEvent.Kind.REGISTERED -> {
                    val identity = synchronized(identities) {
                        if (event.connection in callbackClosed) null
                        else identities[event.connection] ?: allocateIdentity(event.connection, -1)
                    }
                    identity?.let {
                        tserver.game.ConnectionEvent(sessionId, instanceId, it.id, event.kind,
                            it.generation, event.previousName)
                    }
                }
                tserver.game.ConnectionEvent.Kind.CLOSED -> closedIdentity?.let { identity ->
                    tserver.game.ConnectionEvent(sessionId, instanceId, identity.id, event.kind,
                        identity.generation)
                }
            }
        }
    }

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
        if (pendingStart || returning || report().phase != EnginePhase.LOBBY || assignment.generation != generation) {
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        val connection = assignment.player?.let { id -> synchronized(identities) { identities.entries.firstOrNull { it.value.id == id }?.key } }
        if (assignment.player != null && connection == null) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
        val runtime = engine ?: return OperationResult.Rejected(RejectReason.INVALID_STATE)
        // runtime.assignController 会同步广播 SERVER_INFO，其间回调必须看到候选连接。
        // runtime 仍会独立校验 assignedController + 在线状态；观察快照只在成功后提交。
        val previousConnection = controllerConnection
        controllerConnection = connection
        val assigned = try {
            runtime.assignController(connection)
        } catch (error: Exception) {
            controllerConnection = previousConnection
            if (error is InterruptedException) Thread.currentThread().interrupt()
            LOG.warning("官方控制角色分配失败：${error.javaClass.name}")
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        if (!assigned) {
            controllerConnection = previousConnection
            return OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
        controller = assignment.player
        return OperationResult.Accepted
    }

    override fun drainStartRequests(): List<ControllerStartRequest> {
        return roomInput.drainStarts()
    }

    @Synchronized
    override fun startMatchAsController(request: ControllerStartRequest): OperationResult =
        startMatchAsControllerInternal(request, null)

    @Synchronized
    override fun startMatchAsController(request: ControllerStartRequest, expected: LobbyWritePrecondition): OperationResult =
        startMatchAsControllerInternal(request, expected)

    private fun startMatchAsControllerInternal(request: ControllerStartRequest, expected: LobbyWritePrecondition?): OperationResult {
        failedStart()?.let { return it }
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (report().phase != EnginePhase.LOBBY || request.generation != generation || request.actor != controller) {
            val code = if (report().phase != EnginePhase.LOBBY) OperationFailureCode.WRONG_PHASE
                else OperationFailureCode.POLICY_DENIED
            return startRejection(code, mapOf("operation" to "start-controller"))
        }
        val controllerSlot = synchronized(identities) { identities[controllerConnection]?.slot }
            ?: return startRejection(OperationFailureCode.POLICY_DENIED,
                mapOf("reason" to "controller_slot_unavailable"))
        return beginMatch(controllerSlot, asController = true, expected = expected)
    }

    /** 两种入口共用代次推进和上局身份清理，不将请求受理当作地图加载完成。 */
    private fun beginMatch(controllerSlot: Int?, asController: Boolean = false,
                           expected: LobbyWritePrecondition? = null): OperationResult {
        failedStart()?.let { return it }
        if (!matchStartEnabled) return startRejection(OperationFailureCode.POLICY_DENIED,
            mapOf("reason" to "match_start_disabled"))
        if (pendingStart || returning) return startRejection(OperationFailureCode.ALREADY_STARTING,
            mapOf("pendingStart" to pendingStart.toString(), "returning" to returning.toString()))
        val connection = if (asController) controllerConnection else null
        val runtime = engine ?: return startRejection(OperationFailureCode.WRONG_PHASE,
            mapOf("reason" to "engine_unavailable"))
        val expectedGuard = if (expected == null) null else {
            if (!runtime.guardedLobbySupported) return startRejection(OperationFailureCode.FACTS_UNAVAILABLE,
                mapOf("reason" to "guarded_start_unsupported"))
            lobbyGuard(expected, runtime.connections()) ?: return startRejection(OperationFailureCode.STALE_FACTS,
                mapOf("reason" to "start_precondition_changed"))
        }
        // Freeze only host-copied identities before entering the game thread. No capture callback
        // takes identities while official locks are held. Acceptance still advances generation once.
        val nextGeneration = MatchGeneration(generation.value + 1)
        val (accounts, registeredConnections) = synchronized(admissionConnections) {
            IdentityHashMap(admissionAccounts) to IdentityHashMap<Any, tserver.room.ConnectionId>().also { copy ->
                admissionConnections.forEach { (connection, id) -> if (admissionAccounts.containsKey(connection)) copy[connection] = id }
            }
        }
        val startIdentities = synchronized(identities) {
            identities.entries.filter { it.key !in callbackClosed }.map {
                Official115StartIdentity(it.key, it.value.id, it.value.joinSequence, accounts[it.key], registeredConnections[it.key])
            }
        }
        runtime.prepareMatchStart(Official115StartContext(nextGeneration, startIdentities))
        startTransition = true
        try {
            var startReport: EngineReport? = null
            val capture: (Official115ReportFacts) -> Unit = { facts ->
                synchronized(epochLock) {
                    if (startTransition && nextGeneration.value == generation.value + 1 && !destroyed) {
                        startReport = reportFrom(nextGeneration, facts, gameplayContext(facts.resyncCount).epoch)
                    }
                }
            }
            val started = try {
                when {
                    asController && expectedGuard != null -> runtime.startMatchAsControllerResult(connection, expectedGuard, capture)
                    asController -> runtime.startMatchAsControllerResult(connection, capture)
                    expectedGuard != null -> runtime.startMatchResult(expectedGuard, capture)
                    else -> runtime.startMatchResult(capture)
                }
            } catch (error: Throwable) {
                runtime.prepareMatchStart(null)
                throw error
            }
            if (started is OperationResult.Rejected && runtime.startAttempt?.rebuildRequired != true) {
                runtime.prepareMatchStart(null)
                return started
            }
            matchControllerSlot = controllerSlot
            // 新对局即新代次：旧代次的玩家身份与未完成请求立即失效，不重放到新对局。
            synchronized(matchParticipants) { matchParticipants.clear() }
            engine?.invalidateDeferredRegistrations()
            discardConnectionEventsForGenerationChange()
            synchronized(identities) {
                synchronized(epochLock) { advanceGeneration(startReport, runtime.startAttempt) }
                invalidateRoomRequests(generation)
                callbackClosed.clear()
                identities.replaceAll { _, identity -> identity.copy(generation = generation) }
            }
            pendingStart = true
            return started
        } finally { startTransition = false }
    }

    override fun disconnect(player: PlayerId, generation: MatchGeneration): OperationResult = unavailable()

    /** 先采样授权，再短锁解析精确连接；绝不持 identities 锁等待游戏线程。 */
    @Synchronized
    override fun kickPlayer(request: PlayerKickRequest): OperationResult {
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (returning) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (request.sessionId != sessionId || request.generation != generation) {
            return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        }
        if (!validKickReason(request.reason)) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        return try {
            val phase = report().phase
            if (phase != EnginePhase.LOBBY && phase != EnginePhase.IN_MATCH) {
                return OperationResult.Rejected(RejectReason.INVALID_STATE)
            }
            val roster = snapshot()
            if (roster.sessionId != request.sessionId || roster.generation != request.generation ||
                generation != request.generation) {
                return OperationResult.Rejected(RejectReason.STALE_GENERATION)
            }
            val actor = request.actor
            if (actor is RoomActor.Player) {
                if (actor.id != roster.controller || roster.players.none {
                        it.id == actor.id && it.generation == request.generation && it.connected && it.remoteHuman && it.ai != true
                    }) return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
                if (actor.id == request.target) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
            }
            if (roster.players.none {
                    it.id == request.target && it.generation == request.generation && it.connected && it.remoteHuman && it.ai != true
                }) return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
            val connections = synchronized(identities) {
                fun find(id: PlayerId): Any? = identities.entries.singleOrNull {
                    it.value.id == id && it.value.generation == request.generation &&
                        it.value.connected && it.value.remoteHuman && !it.value.ai && it.key !in callbackClosed
                }?.key
                find(request.target) to if (actor is RoomActor.Player) find(actor.id) else null
            }
            val targetConnection = connections.first
                ?: return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
            if (actor is RoomActor.Player && connections.second == null) {
                return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
            }
            val runtime = engine ?: return OperationResult.Rejected(RejectReason.INVALID_STATE)
            // 游戏线程再检查实际 membership、在线状态及当前权限；身份只由真实关闭回调退役。
            runtime.kickPlayer(targetConnection, connections.second, request.reason)
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            LOG.warning("官方踢人采样或调用失败：${error.javaClass.name}")
            OperationResult.Rejected(RejectReason.INVALID_STATE)
        }
    }

    override fun drainKickRequests(): List<PlayerKickRequest> {
        return roomInput.drainKicks()
    }

    override fun lobbyOperationSupport(): Set<tserver.game.LobbyOperationKind> =
        if (ready && !destroyed && engine?.guardedLobbySupported == true)
            setOf(tserver.game.LobbyOperationKind.SET_TEAM, tserver.game.LobbyOperationKind.MOVE_PLAYER,
                tserver.game.LobbyOperationKind.UPDATE_SETTINGS, tserver.game.LobbyOperationKind.SET_TEAMS_LOCKED,
                tserver.game.LobbyOperationKind.SET_FIXED_TEAMS, tserver.game.LobbyOperationKind.SET_ALLOW_SPECTATORS,
                tserver.game.LobbyOperationKind.ADD_AI, tserver.game.LobbyOperationKind.REMOVE_AI,
                tserver.game.LobbyOperationKind.KICK_PLAYER, tserver.game.LobbyOperationKind.SWAP_PLAYERS)
        else emptySet()

    /** Covers adapter quick-command routes: move/team/self_move/self_team/addai/kick/map and the
     * supported typed settings subset. Unknown rule commands are consumed/rejected, not supported.
     * Does not assert control over arbitrary reflective/native entry points outside this adapter. */
    override fun supportsNativeLobbyGate(): Boolean = ready && !destroyed && engine?.guardedLobbySupported == true

    private fun guardedRejection(code: OperationFailureCode = OperationFailureCode.STALE_FACTS) =
        OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(code, "lobby-guard",
            mapOf(EXECUTION_NOT_STARTED to "true")))

    /** Build a detached expected-facts bridge without holding identities while the game thread runs. */
    private fun lobbyGuard(expected: tserver.game.LobbyWritePrecondition,
        records: List<Official115Connection>): Official115LobbyGuard? {
        if (destroyed || !ready || returning || pendingStart || expected.sessionId != sessionId ||
            expected.instanceId != instanceId || expected.generation != generation) return null
        val settings = expected.settings ?: return null
        val teamsLocked = expected.teamsLocked ?: return null
        val rules = expected.rules ?: return null
        if (rules.fixedTeams == null || rules.allowSpectators == null || rules.capacity == null) return null
        return synchronized(identities) {
            val bindings = ArrayList<Official115GuardMember>()
            for (member in expected.members) {
                if (member.generation != generation || member.ai == null || member.spectator == null || member.slot < 0) return null
                val source = identities.entries.singleOrNull { it.value.id == member.player &&
                    it.value.joinSequence == member.joinSequence && it.value.generation == member.generation &&
                    it.value.slot == member.slot && it.key !in callbackClosed } ?: return null
                val record = records.singleOrNull { it.connection === source.key } ?: return null
                val player = record.player ?: return null
                bindings += Official115GuardMember(record.connection, player, member)
            }
            val currentController = controller?.let { id -> identities.entries.singleOrNull { it.value.id == id }?.key }
            if (expected.controller != controller || currentController !== controllerConnection) return null
            Official115LobbyGuard(java.util.Collections.unmodifiableList(bindings), currentController, settings, teamsLocked, rules)
        }
    }

    @Synchronized
    override fun applyGuardedLobbyAction(request: LobbyRequest, expected: tserver.game.LobbyWritePrecondition): OperationResult {
        failedStart()?.let { return it }
        val runtime = engine ?: return guardedRejection()
        if (!runtime.guardedLobbySupported) return OperationResult.Rejected(RejectReason.UNSUPPORTED)
        if (request.generation != generation) return guardedRejection()
        val records = runtime.connections()
        val guard = lobbyGuard(expected, records) ?: return guardedRejection()
        val actor = request.actor
        fun member(id: PlayerId) = guard.members.singleOrNull { it.expected.player == id }
        val source = if (actor is RoomActor.Player) member(actor.id) else null
        if (actor is RoomActor.Player && (source == null || !source.expected.connected || !source.expected.remoteHuman ||
                source.expected.ai != false)) return guardedRejection(OperationFailureCode.POLICY_DENIED)
        val action = request.action
        val targetId = when (action) {
            is LobbyAction.MovePlayer -> action.player
            is LobbyAction.SetTeam -> action.player
            else -> null
        }
        if (actor is RoomActor.Player && actor.id != expected.controller && actor.id != targetId)
            return guardedRejection(OperationFailureCode.POLICY_DENIED)
        fun record(binding: Official115GuardMember): Official115Connection? = records.singleOrNull {
            it.connection === binding.connection && it.player === binding.player && it.slot == binding.expected.slot
        }
        fun exact(ref: tserver.game.LobbyMemberReference): Official115GuardMember? = member(ref.player)?.takeIf {
            it.expected.joinSequence == ref.joinSequence && it.expected.slot == ref.slot
        }
        val op: () -> OperationResult = when (action) {
            is LobbyAction.MovePlayer, is LobbyAction.SetTeam -> {
                val binding = member(requireNotNull(targetId)) ?: return guardedRejection()
                val target = record(binding) ?: return guardedRejection()
                val slot = if (action is LobbyAction.MovePlayer) action.expectedSlot else (action as LobbyAction.SetTeam).expectedSlot
                val join = if (action is LobbyAction.MovePlayer) action.expectedJoinSequence else (action as LobbyAction.SetTeam).expectedJoinSequence
                val self = if (action is LobbyAction.MovePlayer) action.selfService else (action as LobbyAction.SetTeam).selfService
                if ((slot != null && slot != binding.expected.slot) || (join != null && join != binding.expected.joinSequence))
                    return guardedRejection()
                if (self && (source == null || source !== binding)) return guardedRejection(OperationFailureCode.POLICY_DENIED)
                val position = (action as? LobbyAction.MovePlayer)?.position
                val team = if (action is LobbyAction.MovePlayer) action.team else (action as LobbyAction.SetTeam).team
                val swap = (action as? LobbyAction.MovePlayer)?.allowSwap ?: false
                if (self) ({ runtime.updateSelfMember(target, requireNotNull(source).connection, position, team, swap) })
                else ({ runtime.updateMember(target, source?.connection, position, team, swap) })
            }
            is LobbyAction.RemoveAi, is LobbyAction.RemovePlayer -> {
                val binding = if (action is LobbyAction.RemoveAi) exact(action.target) else member((action as LobbyAction.RemovePlayer).player)
                if (binding == null || binding.expected.ai != true || binding.expected.remoteHuman) return guardedRejection()
                val target = record(binding) ?: return guardedRejection()
                ({ runtime.removeAi(target, source?.connection) })
            }
            is LobbyAction.SwapPlayers -> {
                val first = exact(action.first) ?: return guardedRejection()
                val second = exact(action.second) ?: return guardedRejection()
                val a = record(first) ?: return guardedRejection()
                val b = record(second) ?: return guardedRejection()
                if (guard.rules.fixedTeams == true) return OperationResult.Rejected(RejectReason.UNSUPPORTED)
                ({ runtime.swapMembers(a, b, source?.connection) })
            }
            LobbyAction.AddAi -> ({ runtime.addAiResult() })
            is LobbyAction.UpdateSettings -> {
                val patch = action.patch
                val selection = patch.map
                if (selection != null) {
                    if (selection.type == tserver.game.LobbyMapType.SAVED_GAME ||
                        patch.copy(map = null) != tserver.game.LobbySettingsPatch()) return OperationResult.Rejected(RejectReason.UNSUPPORTED)
                    val entry = mapEntries.singleOrNull { it.selection() == selection } ?: return guardedRejection(OperationFailureCode.MAP_NOT_SELECTED)
                    ({ runtime.selectMapResult(entry, source?.connection) })
                } else {
                    val rules = Official115LobbySettings.validatedRules(patch)
                        ?: return guardedRejection(OperationFailureCode.POLICY_DENIED)
                    ({ if (runtime.applyRoomRules(rules)) OperationResult.Accepted else
                        OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
                            OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "lobby-settings")) })
                }
            }
        }
        return executeGuarded(runtime, guard, op)
    }

    private fun executeGuarded(runtime: Official115Engine, guard: Official115LobbyGuard,
        op: () -> OperationResult): OperationResult = try { runtime.guardedLobbyOperation(guard, op) }
    catch (error: Exception) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        // Includes a post-write broadcast failure: no definite-not-started marker.
        OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
            OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "lobby-guard",
            mapOf("failure" to error.javaClass.simpleName)))
    }

    @Synchronized
    override fun kickGuardedPlayer(request: PlayerKickRequest, expected: tserver.game.LobbyWritePrecondition): OperationResult {
        val runtime = engine ?: return guardedRejection()
        if (!runtime.guardedLobbySupported) return OperationResult.Rejected(RejectReason.UNSUPPORTED)
        if (request.sessionId != sessionId || request.generation != generation || !validKickReason(request.reason)) return guardedRejection()
        val records = runtime.connections()
        val guard = lobbyGuard(expected, records) ?: return guardedRejection()
        val target = guard.members.singleOrNull { it.expected.player == request.target && it.expected.connected &&
            it.expected.remoteHuman && it.expected.ai == false } ?: return guardedRejection()
        val actor = request.actor
        val source = if (actor is RoomActor.Player) guard.members.singleOrNull { it.expected.player == actor.id &&
            it.expected.player == expected.controller && it.expected.connected && it.expected.remoteHuman && it.expected.ai == false }
            ?: return guardedRejection(OperationFailureCode.POLICY_DENIED) else null
        if (source === target) return guardedRejection(OperationFailureCode.POLICY_DENIED)
        return executeGuarded(runtime, guard) { runtime.kickPlayer(target.connection, source?.connection, request.reason) }
    }

    override fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult = unavailable()

    /** 房主房间操作：先查阶段、代次与身份，再交给引擎；引擎失败不得伪装成功。 */
    @Synchronized
    override fun applyLobbyAction(request: LobbyRequest): OperationResult {
        failedStart()?.let { return it }
        if (destroyed) return OperationResult.Rejected(RejectReason.DESTROYED)
        if (report().phase != EnginePhase.LOBBY) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (request.generation != generation) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
        if (pendingStart || returning) return OperationResult.Rejected(RejectReason.INVALID_STATE)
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
            is LobbyAction.RemoveAi, is LobbyAction.SwapPlayers -> {
                val expected = tserver.game.LobbyWritePrecondition(sessionId, instanceId, generation, roster.controller,
                    roster.players.map { tserver.game.LobbyMemberPrecondition(it.id, it.generation, it.joinSequence,
                        it.slot, it.connected, it.remoteHuman, it.ai, it.spectator, it.team) },
                    roster.lobbySettings, roster.teamsLocked, roster.lobbyRules)
                applyGuardedLobbyAction(request, expected)
            }
            is LobbyAction.RemovePlayer -> {
                // 真人有独立的 kickPlayer 连接关闭流程；这里仅移除大厅 AI。
                val target = roster.players.singleOrNull {
                    it.id == action.player && it.generation == request.generation &&
                        it.connected && it.ai == true && !it.remoteHuman
                } ?: return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
                val references = synchronized(identities) {
                    val identity = identities.entries.singleOrNull {
                        it.value.id == target.id && it.value.generation == request.generation &&
                            it.value.connected && it.value.ai && !it.value.remoteHuman
                    }?.key
                    val source = if (actor is RoomActor.Player) identities.entries.singleOrNull {
                        it.value.id == actor.id && it.value.connected && it.value.remoteHuman &&
                            !it.value.ai && it.value.generation == request.generation && it.key !in callbackClosed
                    }?.key else null
                    identity to source
                }
                if (actor is RoomActor.Player && references.second == null) {
                    return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
                }
                try {
                    val runtime = engine ?: return OperationResult.Rejected(RejectReason.INVALID_STATE)
                    val record = runtime.connections().singleOrNull {
                        it.connection === references.first && it.connected && it.ai && !it.remoteHuman &&
                            it.slot == target.slot
                    } ?: return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
                    runtime.removeAi(record, references.second)
                } catch (error: Exception) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    LOG.warning("官方 AI 移除失败：${error.javaClass.name}")
                    OperationResult.Rejected(RejectReason.INVALID_STATE)
                }
            }
            is LobbyAction.MovePlayer, is LobbyAction.SetTeam -> {
                val expectedSlot = when (action) {
                    is LobbyAction.MovePlayer -> action.expectedSlot
                    is LobbyAction.SetTeam -> action.expectedSlot
                }
                val targetView = roster.players.singleOrNull { it.id == targetId && it.connected }
                    ?: return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
                val expectedJoin = if (action is LobbyAction.MovePlayer) action.expectedJoinSequence else (action as LobbyAction.SetTeam).expectedJoinSequence
                if ((expectedSlot != null && expectedSlot != targetView.slot) ||
                    (expectedJoin != null && expectedJoin != targetView.joinSequence)) {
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
                val selfService = if (action is LobbyAction.MovePlayer) action.selfService else (action as LobbyAction.SetTeam).selfService
                if (selfService) {
                    val source = connections.second ?: return OperationResult.Rejected(RejectReason.NOT_AUTHORIZED)
                    return engine!!.updateSelfMember(record, source, (action as? LobbyAction.MovePlayer)?.position,
                        if (action is LobbyAction.MovePlayer) action.team else (action as LobbyAction.SetTeam).team,
                        (action as? LobbyAction.MovePlayer)?.allowSwap ?: false)
                }
                return if (action is LobbyAction.MovePlayer) {
                    engine!!.updateMember(record, connections.second, action.position, action.team, action.allowSwap)
                } else {
                    engine!!.updateMember(record, connections.second, null, (action as LobbyAction.SetTeam).team)
                }
            }
            LobbyAction.AddAi ->
                engine?.addAiResult() ?: OperationResult.Rejected(RejectReason.INVALID_STATE)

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
                    return engine?.selectMapResult(entry, connection)
                        ?: OperationResult.Rejected(RejectReason.INVALID_STATE)
                }
                val rules = Official115LobbySettings.validatedRules(action.patch)
                    ?: return OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
                if (engine?.applyRoomRules(rules) == true) OperationResult.Accepted
                else OperationResult.Rejected(RejectReason.INVALID_STATE)
            }

        }
    }

    /** 回调只入队：身份、代次与权限校验留给房间编排线程与游戏线程。 */
    private inline fun offerLobby(connection: Any?, enqueue: (PlayerIdentity) -> Unit) {
        synchronized(identities) {
            val identity = identities[connection] ?: return
            // Atomic with generation invalidation: an old captured identity cannot enter afterwards.
            enqueue(identity)
        }
    }

    private fun offerRoomRequest(identity: PlayerIdentity, request: ControllerStartRequest): RoomRequestOfferResult =
        roomInput.offer(request, MessageConnectionRef(sessionId, instanceId, identity.id))
    private fun offerRoomRequest(identity: PlayerIdentity, request: LobbyRequest): RoomRequestOfferResult =
        roomInput.offer(request, MessageConnectionRef(sessionId, instanceId, identity.id))
    private fun offerRoomRequest(identity: PlayerIdentity, request: PlayerKickRequest): RoomRequestOfferResult =
        roomInput.offer(request, MessageConnectionRef(sessionId, instanceId, identity.id))
    private fun offerRoomRequest(identity: PlayerIdentity, request: tserver.game.PlayerTextCommand): RoomRequestOfferResult =
        roomInput.offer(request, MessageConnectionRef(sessionId, instanceId, identity.id))

    override fun dispatchRequestNotifications() = roomInput.dispatchNotifications(::sendMessage)

    private fun invalidateRoomRequests(currentGeneration: MatchGeneration? = null) {
        rawInputs.clear();rawInputGap.set(false);roomInput.invalidateScope(currentGeneration)
    }
    private fun closeRoomRequests() { rawInputs.clear();rawInputGap.set(false);roomInput.close() }
    private fun invalidateRoomConnection(player: PlayerId) = roomInput.invalidateConnection(MessageConnectionRef(sessionId, instanceId, player))

    /** 官方锁内只做非阻塞入队；身份表、插件、名册采样和跨线程等待一律不进入回调。 */
    private fun offerConnectionEvent(
        connection: Any?,
        kind: tserver.game.ConnectionEvent.Kind,
        previousName: String? = null,
    ) {
        if (connection == null || destroyed) return
        if (!connectionEvents.offer(PendingConnectionEvent(kind, connection, previousName, generation))) {
            droppedConnectionEvents.incrementAndGet()
        }
    }

    /** 采样可补充基线或遗漏注册，但不能把 p/player 的瞬态变化当作连接关闭。 */
    private fun reconcileIdentities(records: List<Official115Connection>) {
        synchronized(identities) {
            // 缺席连接保留身份直至真实关闭，但不能用旧在线/AI 缓存匹配当前槽位。
            identities.replaceAll { _, identity -> identity.copy(connected = false) }
            records.forEach { record ->
                if (record.connected && (record.remoteHuman || record.ai) && record.connection !in callbackClosed) {
                    if (identities[record.connection] == null) allocateIdentity(record.connection, record.slot)
                }
                identities[record.connection]?.let { identity ->
                    identities[record.connection] = identity.copy(slot = record.slot, connected = record.connected,
                        remoteHuman = record.remoteHuman, ai = record.ai)
                }
            }
            // 只限制异常长期积压；常规断开以官方事实退役，不凭单次不就绪销毁身份。
            if (identities.size > MAX_TRACKED_IDENTITIES) {
                val present = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
                records.forEach { present += it.connection }
                identities.keys.removeAll { it !in present }
            }
        }
    }

    /** 代次边界不发布旧事件，但必须结算已收到的关闭，不能遗留强引用身份。 */
    private fun discardConnectionEventsForGenerationChange() {
        val stale = ArrayList<PendingConnectionEvent>(connectionEvents.size)
        connectionEvents.drainTo(stale)
        stale.filter { it.kind == tserver.game.ConnectionEvent.Kind.CLOSED }
            .forEach { retireConnection(it.connection) }
    }

    private fun retireConnection(connection: Any): PlayerIdentity? = synchronized(identities) {
        callbackClosed += connection
        // 大厅可长期不换代次；退役标记有界，避免长期持有旧连接的 socket／Player。
        while (callbackClosed.size > MAX_TRACKED_IDENTITIES) callbackClosed.remove(callbackClosed.first())
        if (controllerConnection === connection) {
            controller = null
            controllerConnection = null
        }
        identities.remove(connection)?.also { invalidateRoomConnection(it.id) }
    }

    /** 必须在 identities 锁内调用；Java synchronized 可重入，序号只有这一处分配。 */
    private fun allocateIdentity(connection: Any, slot: Int): PlayerIdentity {
        nextJoinSequence += 1
        return PlayerIdentity(PlayerId("official-115-$nextJoinSequence"), nextJoinSequence, generation, slot)
            .also { identities[connection] = it }
    }

    override fun drainLobbyRequests(): List<LobbyRequest> {
        return roomInput.drainLobby()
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
        private const val MAX_TRACKED_IDENTITIES = 4096
        val LOG: Logger = Logger.getLogger(Official115Adapter::class.java.name)
    }
}
