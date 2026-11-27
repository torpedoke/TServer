package tserver.headless.official115

import java.io.IOException
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.ExecutionException
import java.net.ServerSocket
import tserver.game.PlayerMatchState
import tserver.game.MatchTimeOrigin
import tserver.game.OperationFailureCode
import tserver.game.OperationRejectionDetail
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.EXECUTION_NOT_STARTED
import tserver.game.operationRejectionDetail
import tserver.game.rebuildRejection
import java.lang.reflect.Proxy

/** 一个适配器私有的一颗引擎。不是全局服务，也不向上层返回官方对象。 */
internal interface Official115Engine : AutoCloseable {
    fun start()
    fun openLobby(): Boolean = false
    /** Boolean-compatible detailed form used by the adapter; fakes may keep overriding openLobby(). */
    fun openLobbyResult(): tserver.game.OperationResult =
        if (openLobby()) tserver.game.OperationResult.Accepted
        else tserver.game.OperationResult.Rejected(tserver.game.RejectReason.OPEN_FAILED, operationRejectionDetail(
            OperationFailureCode.ENGINE_START_REJECTED, "hosting",
            mapOf(EXECUTION_NOT_STARTED to "true", "operation" to "open-lobby")))
    /** Apply and verify configured ordinary capacity before official hosting opens listeners. */
    fun ensureRegistrationCapacity(): tserver.game.OperationResult = tserver.game.OperationResult.Accepted
    fun installCallbacks(sink: Official115CallbackSink) {}
    fun existingPlayerSlot(player: Any): Int = throw IllegalStateException("Existing player slot unavailable")
    /** Last game-thread sample of ordinary packet-110 allocation slots (excludes extra spectator slots).
     * Null means unavailable, not unlimited. This getter never waits for the game thread. */
    fun registrationCapacity(): Int? = null
    fun supportsDeferredRegistration(): Boolean = false
    fun installDeferredRegistration(admission: tserver.game.DeferredRegistrationAdmission,
        identity: (Any) -> tserver.room.ConnectionId?, scope: () -> Long): Boolean = false
    fun pollDeferredRegistrations(): Int = 0
    fun invalidateDeferredRegistrations() {}
    fun validateDeferredRegistration(connection: Any): Boolean = true
    fun deferredRegistrationSucceeded(connection: Any): Boolean = true
    fun deferredConnectionClosed(connection: Any) {}

    fun assignController(connection: Any?): Boolean = false
    fun startMatch(): Boolean = false
    /** Boolean-compatible detailed form; Boolean-only fakes retain their existing contract. */
    fun startMatchResult(observe: (Official115ReportFacts) -> Unit = {}): tserver.game.OperationResult =
        if (startMatch()) tserver.game.OperationResult.Accepted.also { observeReport(true) { facts -> facts?.let(observe) } }
        else tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
    fun startMatchResult(expected: Official115LobbyGuard,
        observe: (Official115ReportFacts) -> Unit = {}): tserver.game.OperationResult =
        tserver.game.OperationResult.Rejected(tserver.game.RejectReason.UNSUPPORTED, operationRejectionDetail(
            OperationFailureCode.FACTS_UNAVAILABLE, "start-guard",
            mapOf(EXECUTION_NOT_STARTED to "true", "reason" to "guarded_start_unsupported")))
    fun startMatchAsController(connection: Any?): Boolean = false
    fun startMatchAsControllerResult(connection: Any?, observe: (Official115ReportFacts) -> Unit = {}): tserver.game.OperationResult =
        if (startMatchAsController(connection)) tserver.game.OperationResult.Accepted.also { observeReport(true) { facts -> facts?.let(observe) } }
        else tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
    fun startMatchAsControllerResult(connection: Any?, expected: Official115LobbyGuard,
        observe: (Official115ReportFacts) -> Unit = {}): tserver.game.OperationResult =
        tserver.game.OperationResult.Rejected(tserver.game.RejectReason.UNSUPPORTED, operationRejectionDetail(
            OperationFailureCode.FACTS_UNAVAILABLE, "start-guard",
            mapOf(EXECUTION_NOT_STARTED to "true", "reason" to "guarded_start_unsupported")))
    fun setGamePaused(paused: Boolean, actor: Any?): tserver.game.GamePauseResult = tserver.game.GamePauseResult.UNSUPPORTED
    fun returnToLobby(delaySeconds: Int = 0): Boolean = false
    fun pollReturnToLobby(): Boolean = false
    /**
     * 是否隐藏本适配器调用官方 {@code d(float)} 时产生的那一条英文返厅通知。
     * 默认 false，完整保留原版通知；只影响这次同步调用内的广播。
     */
    fun setReturnAnnouncementsManaged(enabled: Boolean) {}

    /** 官方 {@code j(String)} 系统聊天广播；只在已开房的服务端生效。 */
    fun sendChat(text: String): Boolean = false
    fun sendPrivateChat(connection: Any, text: String): Boolean = false
    /** 官方 1.15 chat packet 141，严格针对一个现存连接，不触碰 Player 对象。 */
    fun sendTargetedChat(connection: Any, text: String, sender: String?, colorIndex: Int): Boolean = false
    fun supportsRedirect(): Boolean = false
    /** 已在官方网络回调中执行，不得等待游戏线程。 */
    fun rejectRegistration(connection: Any) {}
    fun sendRedirect(connection: Any, endpoint: tserver.room.RedirectEndpoint): Boolean = false

    /** 官方 {@code NetworkEngine.ap()}；成功与否由槽位差集判定，不看是否抛异常。 */
    fun addAi(): Boolean = false
    fun addAiResult(): tserver.game.OperationResult =
        if (addAi()) tserver.game.OperationResult.Accepted
        else tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)

    /** 大厅 AI 移除：官方 f(Player) + Q()；按当前玩家对象复查，禁止进入真人断开分支。 */
    fun removeAi(target: Official115Connection, actor: Any?): tserver.game.OperationResult =
        tserver.game.OperationResult.Rejected(tserver.game.RejectReason.UNSUPPORTED)

    /** 按稳定键名批量写房间规则，写后回读确认；成功后回播 SERVER_INFO + TEAM_LIST。 */
    fun applyRoomRules(rules: Map<String, String>): Boolean = false
    fun selectMap(entry: Official115MapEntry, connection: Any?): Boolean = false
    fun selectMapResult(entry: Official115MapEntry, connection: Any?): tserver.game.OperationResult =
        if (selectMap(entry, connection)) tserver.game.OperationResult.Accepted
        else tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
    fun updateMember(target: Official115Connection, actor: Any?, position: tserver.game.LobbyPosition?,
        team: tserver.game.LobbyTeam?, allowSwap: Boolean = true): tserver.game.OperationResult =
        tserver.game.OperationResult.Rejected(tserver.game.RejectReason.UNSUPPORTED)
    fun updateSelfMember(target: Official115Connection, actor: Any, position: tserver.game.LobbyPosition?,
        team: tserver.game.LobbyTeam?, allowSwap: Boolean): OperationResult = OperationResult.Rejected(RejectReason.UNSUPPORTED)
    fun swapMembers(first: Official115Connection, second: Official115Connection, actor: Any?): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)
    val guardedLobbySupported: Boolean get() = false
    /** op is a host-built closed operation, never a plugin callback or adapter-lock acquisition. */
    fun guardedLobbyOperation(expected: Official115LobbyGuard, op: () -> OperationResult): OperationResult =
        OperationResult.Rejected(RejectReason.UNSUPPORTED)
    /**
     * 定向踢出当前网络连接。actor=null 表示可信控制台，非 null 必须是当前房间 controller。
     * Accepted 只表示官方 150→111 调用完成，不代表客户端已收到或已切换界面。
     */
    fun kickPlayer(target: Any, actor: Any?, reason: String): tserver.game.OperationResult =
        tserver.game.OperationResult.Rejected(tserver.game.RejectReason.UNSUPPORTED)

    /** 不扫描文件、不跨游戏线程；null 表示尚未成功开房。 */
    val modExports: List<Official115ModExport>? get() = null
    fun setChecksumAdmission(policy: Official115ChecksumAdmissionPolicy?) {}
    fun setDirectModSync(handler: Official115DirectModSyncHandler?) {}
    fun setSlotAdmission(policy: tserver.game.RegistrationAdmission?) {}
    fun admissionCapacity(): Int? = registrationCapacity()
    /** 当前真实单位表校验和；未开房或尚未采样时为 null。 */
    fun unitsChecksum(): Int? = null
    fun connections(): List<Official115Connection> = emptyList()
    /** Pure host-copied context; no callback may acquire adapter locks from an official lock. */
    fun prepareMatchStart(context: Official115StartContext?) {}
    /** Unsupported/test backends return no completeness proof. Real backends override atomically. */
    fun observe(reportObserver: (Official115ReportFacts) -> Unit = {}): Official115Observation {
        val records = connections()
        lateinit var report: Official115ReportFacts
        observeReport(true) { report = requireNotNull(it); reportObserver(report) }
        return Official115Observation(records, report,
            registrationCapacity = registrationCapacity(), teamsLocked = teamsLocked,
            lobbySettings = lobbySettings, matchRules = matchRules)
    }
    val lobbyOpen: Boolean get() = false
    val inMatch: Boolean get() = false
    /** Last game-thread room.ay.m sample; null before hosting or when unsupported. */
    val teamsLocked: Boolean? get() = null
    /** Same game-thread boundary as the latest member/lock snapshot. */
    val lobbySettings: tserver.game.LobbySettings? get() = null
    /** 当前真实模拟实例的开始原点；未知时保持 null，与适配器代次无关。 */
    val matchTimeOrigin: MatchTimeOrigin? get() = null
    /** Cached terminal/start state: reading never waits for the game thread. */
    val startAttempt: tserver.game.MatchStartAttempt? get() = null
    val tick: Long? get() = null
    /** JVM thread liveness, available even when a queued observer can no longer execute. */
    val gameThreadAlive: Boolean get() = true
    /** The game thread coalesces async requests and reports null if sampling fails. Synchronous reads throw. */
    fun observeReport(await: Boolean, observer: (Official115ReportFacts?) -> Unit) {
        observer(Official115ReportFacts(inMatch, lobbyOpen, tick, 0, matchTimeOrigin, startAttempt))
    }
    fun readPlayerResources(query: tserver.game.PlayerResourceQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.PlayerResourceResult =
        tserver.game.PlayerResourceResult.Rejected(tserver.game.ResourceQueryFailure.UNSUPPORTED)
    fun readUnitResources(query: tserver.game.UnitResourceQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitResourceResult =
        tserver.game.UnitResourceResult.Rejected(tserver.game.ResourceQueryFailure.UNSUPPORTED)
    fun readActionRules(context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitActionRulesResult =
        tserver.game.UnitActionRulesResult.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
    fun readUnits(query: tserver.game.UnitQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitQueryResult =
        tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
    fun countUnits(query: tserver.game.UnitCountQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitCountResult =
        tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
    fun submitUnitAction(request: tserver.game.UnitActionRequest, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitActionSubmission =
        tserver.game.UnitActionSubmission.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
    fun spawnUnit(request: tserver.game.UnitSpawnRequest, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitSpawnSubmission =
        tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
    val matchRules: tserver.game.MatchRules? get() = null
    val trackedSpawnsSupported: Boolean get() = false
    fun spawnGuardedUnit(request: tserver.game.GuardedUnitSpawnRequest, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitSpawnSubmission =
        tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.UNSUPPORTED)
}

/**
 * 一次游戏线程内的名册采样。字段名依据旧 Server 的绑定常量与 Unify 映射交叉核对：
 * 名字 {@code Player.v}、队伍 {@code Player.r}、ping {@code Player.W} 三源一致；
 * 旁观复用官方 {@code Player.b()} 判断，不能用 {@code Player.w} 推断。
 * AI 由官方 Player 子类判定，不读 {@code Player.n}。
 */
internal data class Official115Connection(
    val connection: Any,
    val player: Any?,
    val slot: Int,
    val connected: Boolean,
    val remoteHuman: Boolean,
    /** 官方 {@code Player.v}；未采样时为 null，不能补成空串。 */
    val name: String? = null,
    /** 官方 {@code Player.O}：packet 110 的客户端指纹；AI、内部宿主或旧客户端为 null。 */
    val fingerprint: String? = null,
    /** 官方 {@code Player.r} 原始值，-3 为观战。 */
    val teamIndex: Int? = null,
    /** 官方 {@code Player.W}；AI 与内部宿主没有可实现测量的连接。 */
    val pingMillis: Int? = null,
    val ai: Boolean = false,
    val spectator: Boolean = false,
    val matchState: PlayerMatchState? = null,
)


/** Adapter-to-engine incarnation bindings: opaque official references plus copied internal contract facts. */
internal data class Official115GuardMember(val connection: Any, val player: Any, val expected: tserver.game.LobbyMemberPrecondition)
internal data class Official115LobbyGuard(
    val members: List<Official115GuardMember>,
    val controller: Any?,
    val settings: tserver.game.LobbySettings,
    val teamsLocked: Boolean,
    val rules: tserver.game.LobbyRulesObservation,
)

internal class Official115EngineRuntime(
    private val loader: Official115ClassLoader,
    private val bindings: Official115Bindings,
    private val gameDir: Path,
    private val publicInfoQueryEnabled: Boolean = false,
    private val customMapsDir: Path? = null,
    private val listenPort: Int = Official115ListenPorts.DEFAULT,
    private val mods: Official115Mods? = null,
    private val allowedUnitActions: Set<String> = emptySet(),
    private val allowedSpawnTypes: Set<String>? = null,
    private val requestedCapacity: Int? = null,
    private val serverNamespace: String? = null,
) : Official115Engine {
    init {
        Official115ListenPorts.requireValid(listenPort)
        Official115ServerNamespace.requireValid(serverNamespace)
        check(loader.serverNamespace == serverNamespace) { "Hosting namespace patch and runtime must agree" }
        Official115MapLoadFailurePatch.requireSupported(loader)
        require(requestedCapacity == null || requestedCapacity > 0) { "requestedCapacity 必须为正数" }
    }
    @Volatile override var modExports: List<Official115ModExport>? = null
        private set
    private var engine: Any? = null
    private val resourceQueries by lazy { Official115ResourceQueries(loader) }
    private val unitGameplay by lazy {
        Official115UnitGameplay(loader, allowedUnitActions.toSet(), allowedSpawnTypes?.toSet(), ruleTable = loader.actionRules)
    }
    @Volatile private var gameThread: Thread? = null
    override val gameThreadAlive: Boolean get() = gameThread?.isAlive == true
    private var factoryAttempted = false
    private var network: Any? = null
    @Volatile private var checksumAdmission: Official115ChecksumAdmissionPolicy? = null
    @Volatile private var directModSync: Official115DirectModSyncHandler? = null
    @Volatile private var slotAdmission: tserver.game.RegistrationAdmission? = null
    @Volatile private var listener: ServerSocket? = null
    private val hosting = Official115HostingAttempt()
    @Volatile private var lastOpenRejection: OperationResult.Rejected? = null
    private val networkType = Class.forName("com.corrodinggames.rts.gameFramework.j.ad", false, loader)
    private val hostMethod = networkType.getMethod("b", Boolean::class.javaPrimitiveType)
    private val disconnectMethod = networkType.getMethod("b", String::class.java)
    private val networkActive = networkType.getField("B")
    private val hostPlayer = Official115HostPlayer(loader, networkType)
    // PC 1.15：r 控制开房后的 self_info 查询；q 是另一个公开列表注册开关。
    private val publicInfoQuery = networkType.getField("r").apply {
        require(type == Boolean::class.javaPrimitiveType && Modifier.isStatic(modifiers) && !Modifier.isFinal(modifiers))
    }
    private val acceptorField = networkType.getDeclaredField("aE").apply { check(trySetAccessible()) }
    private val socketField = Class.forName("com.corrodinggames.rts.gameFramework.j.ao", false, loader)
        .getDeclaredField("d").apply { check(trySetAccessible()) }
    // 端口链路（反编译 + javap 交叉核对）：SettingsEngine.networkPort 是官方 b(boolean) 唯一的端口来源，
    // 它先覆盖 NetworkEngine.m，再由 ao.a(boolean) 用 m 绑定 TCP 与 UDP 两个 socket。
    private val settingsField = bindings.engineClass.getField("bQ").apply {
        require(type.name == "com.corrodinggames.rts.gameFramework.SettingsEngine") {
            "官方设置字段类型不匹配：${type.name}"
        }
    }
    private val settingsPortField = settingsField.type.getField("networkPort").apply {
        require(type == Int::class.javaPrimitiveType && !Modifier.isStatic(modifiers) && !Modifier.isFinal(modifiers)) {
            "官方 networkPort 字段签名不匹配：$this"
        }
    }
    private val networkPortField = networkType.getField("m").apply {
        require(type == Int::class.javaPrimitiveType && !Modifier.isStatic(modifiers) && !Modifier.isFinal(modifiers)) {
            "官方网络端口字段签名不匹配：$this"
        }
    }
    private val udpAcceptorField = networkType.getDeclaredField("aG").apply { check(trySetAccessible()) }
    private var settings: Any? = null
    private val threadField = bindings.engineClass.getDeclaredField("dk").apply {
        require(Thread::class.java.isAssignableFrom(type) && !Modifier.isStatic(modifiers))
        check(trySetAccessible()) { "无法访问官方游戏线程字段" }
    }
    private val startMethod = bindings.engineClass.getMethod("J")
    private val stopMethod = bindings.engineClass.getMethod("K")
    private val solvers = Official115PathSolvers.inspect(loader, bindings.engineClass)
    private val callbacksType = Class.forName("com.corrodinggames.rts.gameFramework.j.ac", false, loader)
    private val callbacksField = networkType.getField("d").apply {
        require(type == callbacksType && !Modifier.isStatic(modifiers))
    }
    private val connectionType = Class.forName("com.corrodinggames.rts.gameFramework.j.c", false, loader)
    private val playerType = Class.forName("com.corrodinggames.rts.game.n", false, loader)
    private val liveUnitsChecksum = Class.forName("com.corrodinggames.rts.game.units.am", false, loader)
        .getMethod("bM")
    // 官方 l.z() 返回 init 缓存；开房前加载 Mod 后必须写回实时值，否则加入方永远对不上。
    private val handshakeChecksumField = bindings.gameLogicClass.getDeclaredField("d").apply {
        require(type == Int::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
        check(trySetAccessible())
    }
    private val playerModeration = Official115PlayerModeration(networkType, connectionType)
    // 关房时按官方收尾语义关闭本引擎见过的连接（见 Official115ConnectionShutdown）。
    private var connectionRetirements: Official115ConnectionRetirements? = null
    private val connectionShutdown = Official115ConnectionShutdown(connectionType, finalizeConnection = { connection, reason ->
        val retirements = connectionRetirements
        if (retirements == null) {
            check(!loader.retirementSerializationEnabled) { "Serialized retirement has not been installed" }
            connectionType.getMethod("a", Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java)
                .invoke(connection, true, true, reason)
        } else runShutdownDisconnect(gameThread?.isAlive == true,
            { onGameThread { retirements.finish(connection, reason) } }, { retirements.finish(connection, reason) })
    })
    // 名册采样字段：旧 Server 绑定常量 PLAYER_NAME_FIELD/PLAYER_LOBBY_TEAM/PLAYER_PING 与 Unify named 一致。
    private val playerNameField = playerType.getField("v")
    private val playerTeamField = playerType.getField("r")
    private val playerPingField = playerType.getField("W")
    // 官方 Player.O：packet 110 携带的客户端指纹（客户端 preferences 里的 networkClientId）。
    // 它是**连接标识**，不是凭证；同机重装会变，改过的客户端也能伪造，只能用来认账号，不能用来授权。
    private val playerFingerprintField = playerType.getField("O")
    // 官方 b() 判断队伍 -3 为观战；w 是另一状态，不能把它当成观战标记。
    private val playerSpectatorMethod = playerType.getMethod("b")
    private val matchOutcomes = Official115MatchOutcomes(playerType)
    private val memberLock = networkType.getDeclaredField("bC").apply { check(trySetAccessible()) }
    private val startRoster by lazy {
        Official115StartRoster(playerType, Class.forName("com.corrodinggames.rts.game.e", false, loader), aiPlayerClass)
    }
    private var matchRosterResyncCount: Int? = null
    private var lastMatchRosterSampleNanos = 0L
    private var matchRosterCache: List<Official115Connection> = emptyList()
    @Volatile private var matchRulesCache: tserver.game.MatchRules? = null
    override val matchRules: tserver.game.MatchRules? get() = matchRulesCache
    private val lobbyMembers = Official115LobbyMembers(networkType, playerType, connectionType)
    // 加 AI：官方 ap() 无参；槽位表（Player.c 数量、Player.k(int) 取玩家）用于结果确认。
    private val addAiMethod = networkType.getMethod("ap")
    private val playerAtMethod = playerType.getMethod("k", Int::class.javaPrimitiveType)
    private val disconnectedLobbyGrace = System.getenv("TSERVER_LOBBY_OFFLINE_GRACE_SECONDS")?.toLong()?.also { require(it in 1..3600) }?.times(1_000_000_000L)
    private val lobbyAbsentSince = java.util.IdentityHashMap<Any, Long>()
    private val nativeHuman by lazy { loader.loadClass("com.corrodinggames.rts.game.e") }
    // Called only on the game thread, under both native registration locks. Keep the
    // object identity, not just the slot: a reconnect or replacement starts a new grace.
    private fun pendingOfflineSlots(net: Any): Boolean {
        val grace = disconnectedLobbyGrace ?: return false
        if (!writableLobby || nativeMatchStarted.getBoolean(net)) { lobbyAbsentSince.clear(); return false }
        val now = System.nanoTime()
        val attached = (connectionsField.get(net) as Iterable<*>).filterNotNull().filter(::isOnline).map { playerField.get(it) }.toSet()
        val absent = (0 until playerSlotCountField.getInt(null)).mapNotNull { playerAtMethod.invoke(null, it) }
            .filter { nativeHuman.isInstance(it) && !aiPlayerClass.isInstance(it) && it !== networkType.getField("z").get(net) && it !in attached }
        lobbyAbsentSince.keys.retainAll(absent.toSet())
        var waiting = false
        for (player in absent) {
            if (now - lobbyAbsentSince.getOrPut(player) { now } < grace) { waiting = true; continue }
            val slot = slotField.getInt(player)
            // The native kick path may ban a closing socket. Unregister only this
            // proven unattached Player object using the native identity-based removal.
            playerType.getMethod("I").invoke(player)
            if (playerAtMethod.invoke(null, slot) === player) waiting = true
            else { lobbyAbsentSince.remove(player); broadcastTeamList.invoke(net) }
        }
        return waiting
    }
    private val playerSlotCountField = playerType.getField("c")
    private val setPlayerCapacityMethod = playerType.getMethod("b", Int::class.javaPrimitiveType,
        Boolean::class.javaPrimitiveType)
    private val nextFreePlayerSlotMethod = playerType.getMethod("G")
    private val allPlayerSlotsField = playerType.getDeclaredField("as").apply { check(trySetAccessible()) }
    @Volatile private var registrationCapacitySample: Int? = null

    override fun registrationCapacity(): Int? = registrationCapacitySample

    /** Called only on the game thread; G() allocates [0,c), H() also uses [c,f). */
    private fun sampleRegistrationCapacity() {
        registrationCapacitySample = readOrdinaryRegistrationCapacity(playerType)
    }

    private fun clearPlayerSlotsForFreshHosting() {
        val table = allPlayerSlotsField.get(null) as? Array<*> ?: error("官方玩家槽位表不可用")
        java.util.Arrays.fill(table, null)
    }

    private fun rejection(
        reason: RejectReason,
        code: OperationFailureCode,
        layer: String,
        context: Map<String, String> = emptyMap(),
        executionNotStarted: Boolean = true,
    ): OperationResult.Rejected {
        val values = LinkedHashMap(context)
        if (executionNotStarted) values[EXECUTION_NOT_STARTED] = "true"
        return OperationResult.Rejected(reason, operationRejectionDetail(code, layer, values))
    }

    /** Preflight map failures happen before the official start method is submitted. */
    private fun mapRejection(code: OperationFailureCode, context: Map<String, String>): OperationResult.Rejected {
        val values = LinkedHashMap(context)
        values[EXECUTION_NOT_STARTED] = "true"
        return OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION,
            operationRejectionDetail(code, "map", values))
    }

    override fun ensureRegistrationCapacity(): OperationResult = withLoader {
        onGameThread {
            val requested = requestedCapacity ?: return@onGameThread OperationResult.Accepted
            val before = readOrdinaryRegistrationCapacity(playerType)
                ?: return@onGameThread rejection(RejectReason.INVALID_CONFIGURATION,
                    OperationFailureCode.ENGINE_START_REJECTED, "capacity",
                    mapOf("stage" to "read-before-host", "requestedCapacity" to requested.toString()))
            // Official b(int, boolean) refuses to shrink below 10. Do not force a smaller physical
            // array: the admission layer owns the lower logical ceiling.
            if (before < requested || requested < 10) {
                try {
                    setPlayerCapacityMethod.invoke(null, requested, true)
                } catch (error: java.lang.reflect.InvocationTargetException) {
                    val actual = readOrdinaryRegistrationCapacity(playerType)
                    return@onGameThread rejection(RejectReason.INVALID_CONFIGURATION,
                        OperationFailureCode.ENGINE_START_REJECTED, "capacity",
                        mapOf("stage" to "resize", "requestedCapacity" to requested.toString(),
                            "engineCapacity" to (actual?.toString() ?: "unavailable"),
                            "failure" to (error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName)))
                }
            }
            val actual = readOrdinaryRegistrationCapacity(playerType)
            registrationCapacitySample = actual
            if (actual == null || actual < requested) {
                return@onGameThread rejection(RejectReason.INVALID_CONFIGURATION,
                    OperationFailureCode.ENGINE_START_REJECTED, "capacity",
                    mapOf("stage" to "verify-before-host", "requestedCapacity" to requested.toString(),
                        "engineCapacity" to (actual?.toString() ?: "unavailable")))
            }
            OperationResult.Accepted
        }
    }
    private val systemChatMethod = networkType.getMethod("j", String::class.java)
    // 官方五参方法的最后一个连接参数指定单播目标；绝不传 null。
    private val privateChatMethod = networkType.getMethod("a", connectionType, playerType,
        String::class.java, String::class.java, connectionType)
    private val chatPacketCodec = Official115ChatPacketCodec(loader, connectionType)
    private val redirectPacketCodec = Official115RedirectPacketCodec(loader)
    private val sendPacketToConnection = networkType.getMethod("a", connectionType, chatPacketCodec.packetClass())
    private val serverFlagField = networkType.getField("C")
    // 房间规则采样：room 对象经 NetworkEngine.ay 取得；加入中开关与单位上限在 NetworkEngine 上。
    private val roomField = networkType.getField("ay")
    private val sharedControlField = roomField.type.getField("l").apply {
        require(type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
    }
    private val teamsLockedField = roomField.type.getField("m").apply {
        require(type == Boolean::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
    }
    @Volatile private var teamsLockedSample: Boolean? = null
    override val teamsLocked: Boolean? get() = teamsLockedSample
    private val lobbyObservation = Official115LobbyObservation(roomField.type)
    @Volatile private var lobbySettingsSample: tserver.game.LobbySettings? = null
    override val lobbySettings: tserver.game.LobbySettings? get() = lobbySettingsSample
    private val allowJoinInProgressField = networkType.getField("s")
    private val unitCapField = networkType.getField("ax")
    private val unitCapBindings = Official115UnitCap(networkType, settingsField.type)
    private fun readUnitCap(net: Any): Int? = runCatching { unitCapBindings.read(net, requireNotNull(settings)) }.getOrNull()
    private val sampling = System.getenv("TSERVER_SAMPLE") == "1"
    private val lastRuleSignature = java.util.concurrent.atomic.AtomicReference("")
    private val roomRules = Official115RoomRuleFields(unitCapBindings)
    private val connectionsField = networkType.getDeclaredField("aM").apply { check(trySetAccessible()) }
    private val playerField = connectionType.getField("z")
    private val connectedField = connectionType.getField("p")
    // c.a 在官方 handleRemoteDisconnect/d() 中置 true；p 单独不能证明仍可发送。
    private val disconnectingField = connectionType.getDeclaredField("a").apply {
        require(type == Boolean::class.javaPrimitiveType)
        check(trySetAccessible())
    }
    private val slotField = playerType.getField("k")
    override fun existingPlayerSlot(player: Any): Int {
        check(playerType.isInstance(player) && slotField.type == Int::class.javaPrimitiveType &&
            !Modifier.isStatic(slotField.modifiers)) { "Invalid official player slot binding" }
        return slotField.getInt(player).also { check(it >= 0) { "Invalid official player slot" } }
    }
    private var callbackObject: Any? = null
    @Volatile private var simulationLoaded = false
    @Volatile private var matchStart: Official115MatchStart? = null
    @Volatile private var preparedStart: Official115StartContext? = null
    private val startAttempts = Official115StartAttempts()
    override val startAttempt: tserver.game.MatchStartAttempt? get() = startAttempts.current
    private var spawnParticipants: Official115SpawnParticipants? = null
    override val matchTimeOrigin: MatchTimeOrigin? get() = matchStart?.origin

    override fun prepareMatchStart(context: Official115StartContext?) { preparedStart = context }

    private fun clearMatchFacts() {
        matchStart = null
        preparedStart = null
        spawnParticipants = null
        matchRosterCache = emptyList()
        matchRulesCache = null
        lastMatchRosterSampleNanos = 0L
        matchRosterResyncCount = null
    }
    @Volatile private var assignedController: Any? = null
    private var startPending = false
    private var returnRequested = false
    /** Read only inside the game-thread task that performs the lobby mutation. */
    private val writableLobby: Boolean
        get() = lobbyOpen && !startPending && !simulationLoaded && !returnRequested && startAttempts.current?.rebuildRequired != true
    private var returnDelaySeconds = 0
    private var returnCompleted = false
    @Volatile private var returnAnnouncementsManaged = false
    private val aiPlayerClass = Class.forName("com.corrodinggames.rts.game.a.a", false, loader)
    private val aiRemoval = Official115AiRemoval(networkType, playerType, connectionType, aiPlayerClass)
    private val mapField = bindings.engineClass.getField("bL")
    private val tickField = bindings.engineClass.getField("bx")
    private val currentMapPathField = bindings.engineClass.getField("dl")
    private val customMapField = bindings.engineClass.getField("dm")
    private val reloadMapField = bindings.engineClass.getField("bH")
    private val stoppedField = bindings.engineClass.getField("aq")
    private val networkReadyField = networkType.getField("bd")
    // 1.15 sets connection.w on every native rebind, including battleroom re-entry.
    private val nativeMatchStarted = networkType.getField("aW")
    private val connectionNeedsSnapshot = connectionType.getField("w")
    private val quickResyncQueued = networkType.getDeclaredField("br").apply { check(trySetAccessible()) }
    private val resyncCountField = networkType.getField("ar").apply {
        require(type == Int::class.javaPrimitiveType && !Modifier.isStatic(modifiers))
    }
    private val networkMapPathField = networkType.getField("az")
    private val startFailedMethod = networkType.getMethod("af")
    private val broadcastTeamList = networkType.getMethod("Q")
    private val broadcastServerInfo = networkType.getMethod("L")
    private val setOfficialPause = networkType.getMethod("e", Boolean::class.javaPrimitiveType)
    private val scheduleReturn = networkType.getMethod("d", Float::class.javaPrimitiveType)
    private val returnTimerPending = networkType.getDeclaredField("aZ").apply { check(trySetAccessible()) }
    private val returnLocalPending = networkType.getDeclaredField("aY").apply { check(trySetAccessible()) }
    // e() 会先 K() 停线程；常驻无头返厅须复用 resetGame(false)，即 GameLogic.b(false)。
    private val resetFinishedGame = bindings.gameLogicClass.getMethod("b", Boolean::class.javaPrimitiveType)

    override fun setReturnAnnouncementsManaged(enabled: Boolean) {
        returnAnnouncementsManaged = enabled
    }

    override fun setGamePaused(paused: Boolean, actor: Any?): tserver.game.GamePauseResult = try {
        withLoader { onGameThread {
            val net = network ?: return@onGameThread tserver.game.GamePauseResult.WRONG_PHASE
            if (!inMatch || startPending || returnRequested || !serverFlagField.getBoolean(net))
                return@onGameThread tserver.game.GamePauseResult.WRONG_PHASE
            if (actor != null && (!connectionType.isInstance(actor) || !isInNetworkConnections(net, actor) ||
                    !isOnline(actor) || !isControllerActor(actor, true)))
                return@onGameThread tserver.game.GamePauseResult.NOT_ALLOWED
            setOfficialPause.invoke(net, paused)
            tserver.game.GamePauseResult.APPLIED
        } }
    } catch (e: Exception) {
        if (e is InterruptedException) Thread.currentThread().interrupt()
        tserver.game.GamePauseResult.UNKNOWN
    }

    override fun returnToLobby(delaySeconds: Int): Boolean = withLoader {
        require(delaySeconds in 0..3600) { "返厅延迟必须为 0 到 3600 秒" }
        onGameThread {
            if (returnRequested) return@onGameThread delaySeconds == returnDelaySeconds
            val net = network ?: return@onGameThread false
            if (!inMatch || startPending || startAttempts.current?.rebuildRequired == true || !serverFlagField.getBoolean(net)) return@onGameThread false
            returnRequested = true
            returnDelaySeconds = delaySeconds
            returnCompleted = false
            // 只在这次同步调用内识别官方 d(float) 自己发出的 null/null 通知。
            val pending = Official115ReturnAnnouncements.begin(
                net,
                returnAnnouncementsManaged,
                Official115ReturnAnnouncementPolicy.officialText(delaySeconds),
            )
            try {
                scheduleReturn.invoke(net, delaySeconds.toFloat())
            } finally {
                pending.close()
            }
            true
        }
    }

    override fun pollReturnToLobby(): Boolean = withLoader {
        onGameThread {
            if (!returnRequested) return@onGameThread returnCompleted
            val net = requireNotNull(network)
            if (networkType.getMethod("n").invoke(net) == true ||
                returnTimerPending.getBoolean(net) || returnLocalPending.getBoolean(net)) return@onGameThread false
            check(lobbyOpen) { "官方房间已关闭，无法确认原地返厅" }
            // 原版 aD 已通知客户端、复位 Player、tick 和网络开局标记，再释放无头地图资源。
            resetFinishedGame.invoke(requireNotNull(engine), false)
            stoppedField.setBoolean(engine, true)
            simulationLoaded = false
            clearMatchFacts()
            startAttempts.returned()
            startPending = false
            matchRosterCache = emptyList()
            matchRulesCache = null
            lastMatchRosterSampleNanos = 0L
            returnRequested = false
            returnCompleted = true
            true
        }
    }

    override fun start() = withLoader {
        check(engine == null) { "官方引擎不能重复创建" }
        // AssetManager 使用真实 CWD 下的 assets/；禁止以玩家安装目录作为可写 home。
        val cwd = Path.of("").toAbsolutePath().normalize()
        require(!Files.isSameFile(cwd, gameDir)) { "请从独立运行目录启动，不能在官方安装目录写入配置" }
        require(Files.isDirectory(cwd.resolve("assets"))) { "运行目录缺少 assets/：$cwd" }
        // launcher 负责提供这份运行目录；不以 user.dir 属性模拟切换 CWD。
        val environment = Official115HeadlessEnvironment.inspect(loader, bindings).prepare()
        factoryAttempted = true
        val created = bindings.factory.invoke(null, environment.context, null)
            ?: error("官方引擎工厂返回 null")
        engine = created
        check(bindings.gameLogicClass.isInstance(created)) { "官方工厂返回了错误的引擎类型" }
        clearPlayerSlotsForFreshHosting()
        environment.attachTo(created)
        val createdSettings = settingsField.get(created) ?: error("官方设置对象尚未就绪")
        createdSettings.javaClass.getField("udpInMultiplayer").setBoolean(createdSettings, false)
        createdSettings.javaClass.getField("saveMultiplayerReplays").setBoolean(createdSettings, false)
        this.settings = createdSettings
        // packet 161 uses ad.ab() -> SettingsEngine.networkServerId, not ad.S (client-side cache).
        Official115ServerNamespace.apply(createdSettings, serverNamespace)
        startMethod.invoke(created)
        val thread = threadField.get(created) as? Thread ?: error("官方没有创建游戏线程")
        gameThread = thread
        check(thread.isAlive) { "官方游戏线程未启动或已退出" }
        reportQueue = gameQueue()
        network = bindings.engineClass.getField("bX").get(created)
        check(network != null) { "官方网络对象尚未就绪" }
        if (loader.retirementSerializationEnabled) {
            val retirements = Official115ConnectionRetirements.bound(connectionType, thread) { task ->
                thread.isAlive && gameQueue().offer(task)
            }
            Official115ConnectionRetirementBridge.install(requireNotNull(network), retirements)
            connectionRetirements = retirements
        }
        checksumAdmission?.let { Official115ChecksumAdmission.install(requireNotNull(network), it) }
        directModSync?.let { Official115DirectModSync.install(requireNotNull(network), it) }
        onGameThread { sampleRegistrationCapacity() }
        Unit
    }

    override fun setChecksumAdmission(policy: Official115ChecksumAdmissionPolicy?) {
        checksumAdmission = policy
        val owner = network ?: return
        if (policy == null) Official115ChecksumAdmission.clear(owner)
        else Official115ChecksumAdmission.install(owner, policy)
    }

    override fun setDirectModSync(handler: Official115DirectModSyncHandler?) {
        check(network == null) { "Direct mod sync must be installed before engine startup" }
        directModSync = handler
    }
    override fun setSlotAdmission(policy: tserver.game.RegistrationAdmission?) { slotAdmission = policy }

    override fun unitsChecksum(): Int? = withLoader {
        val created = engine ?: return@withLoader null
        runCatching { onGameThread { handshakeChecksumField.getInt(created) } }.getOrNull()
    }

    private var deferredRegistrations: Official115DeferredRegistrations? = null
    private val deferredOffers = java.util.concurrent.atomic.AtomicInteger()

    override fun supportsDeferredRegistration(): Boolean = loader.registrationSuspensionEnabled

    override fun installDeferredRegistration(admission: tserver.game.DeferredRegistrationAdmission,
        identity: (Any) -> tserver.room.ConnectionId?, scope: () -> Long): Boolean {
        if (!supportsDeferredRegistration()) return false
        val net = requireNotNull(network)
        val packetType = loader.loadClass("com.corrodinggames.rts.gameFramework.j.au")
        val original = networkType.getDeclaredMethod(Official115RegistrationPatch.ORIGINAL_SYSTEM, packetType).apply { check(trySetAccessible()) }
        val codec = Official115RegistrationCodec(packetType, connectionType)
        val controller = Official115DeferredRegistrations(net, codec, admission, identity, scope,
            offer = { task ->
                if (gameThread?.isAlive != true) false
                else if (deferredOffers.incrementAndGet() > 256) {
                    deferredOffers.decrementAndGet(); false
                } else {
                    val guarded = Runnable { try { task.run() } finally { deferredOffers.decrementAndGet() } }
                    val accepted = try { gameQueue().offer(guarded) } catch (_: Exception) { false }
                    if (!accepted) deferredOffers.decrementAndGet()
                    accepted
                }
            },
            reject = { connection -> rejectRegistration(connection) },
            abort = { connection -> (connectionType.getField("d").get(connection) as? java.net.Socket)?.close() },
            resume = { packet ->
                try { original.invoke(net, packet) }
                catch (failure: java.lang.reflect.InvocationTargetException) {
                    // Reflection must not turn a JVM fatal error into an ordinary denial.
                    throw failure.cause ?: failure
                }
            })
        check(deferredRegistrations == null)
        deferredRegistrations = controller
        Official115RegistrationBridge.install(net, controller)
        return true
    }

    override fun pollDeferredRegistrations(): Int = deferredRegistrations?.poll() ?: 0
    override fun invalidateDeferredRegistrations() { deferredRegistrations?.invalidate() }
    override fun validateDeferredRegistration(connection: Any): Boolean = deferredRegistrations?.validate(connection) ?: true
    override fun deferredRegistrationSucceeded(connection: Any): Boolean = deferredRegistrations?.registered(connection) ?: true
    override fun deferredConnectionClosed(connection: Any) { deferredRegistrations?.left(connection) }

    override fun installCallbacks(sink: Official115CallbackSink) = withLoader {
        val net = requireNotNull(network)
        val installedSink = object : Official115CallbackSink {
            override fun beforeRegistration(connection: Any?, query: String?): String? = sink.beforeRegistration(connection, query)
            override fun beforeRegistrationExisting(connection: Any?, query: String?, existingPlayer: Any?): String? =
                sink.beforeRegistrationExisting(connection, query, existingPlayer)
            override fun controller(connection: Any?): Boolean =
                connection != null && connection === assignedController && isOnline(connection) && sink.controller(connection)
            override fun chat(connection: Any?, first: String?, second: String?): Boolean = sink.chat(connection, first, second)
            override fun playerRegistered(connection: Any?, name: String?, previousName: String?) {
                // Native registration holds the network lock here. A lobby client will load
                // the new map with everyone else. Keep the native in-match snapshot request.
                if (connection != null && previousName != null && !nativeMatchStarted.getBoolean(net)) {
                    connectionNeedsSnapshot.setBoolean(connection, false)
                    playerField.get(connection)?.let { lobbyAbsentSince.remove(it) }
                }
                // 官方注册回调在本引擎装载的类里执行；先记录连接线程，再交给上层 sink。
                val controller = deferredRegistrations
                if (controller != null && connection != null) {
                    val committed = controller.commitRegistration(connection) {
                        connectionShutdown.track(connection)
                        sink.playerRegistered(connection, name, previousName)
                    }
                    if (!committed) rejectRegistration(connection)
                } else {
                    connectionShutdown.track(connection)
                    sink.playerRegistered(connection, name, previousName)
                }
            }
            override fun connectionClosed(connection: Any?, name: String?) = sink.connectionClosed(connection, name)
            override fun startSucceeded() {
                // Capture the active attempt now, not when a delayed task eventually executes.
                val attempt = startAttempts.current?.takeIf { it.state == tserver.game.MatchStartState.LOADING } ?: return
                val load = Runnable {
                    if (startAttempts.current?.let { it.attemptId == attempt.attemptId &&
                            it.state == tserver.game.MatchStartState.LOADING } != true) return@Runnable
                    try {
                        if (!loadSimulationOnGameThread()) error("官方地图未成功加载")
                        if (startAttempts.running(attempt.attemptId)) sink.startSucceeded()
                        else if (startAttempts.current?.rebuildRequired == true) {
                            simulationLoaded = false
                            clearMatchFacts()
                            stoppedField.setBoolean(engine, true)
                        }
                    } catch (error: Throwable) {
                        if (startAttempts.fail(attempt.attemptId, error, OperationFailureCode.START_LOAD_FAILED)) {
                            simulationLoaded = false
                            clearMatchFacts()
                            runCatching { stoppedField.setBoolean(engine, true) }
                            // Native cleanup may fail too. Never erase the first error or claim recovery.
                            runCatching { startFailedMethod.invoke(requireNotNull(network)) }
                                .exceptionOrNull()?.let { if (it !== error) error.addSuppressed(it) }
                            sink.startFailed(requireNotNull(startAttempts.current))
                        }
                        System.err.println("官方地图与模拟加载失败，房间必须重建：" + error.message)
                        error.printStackTrace()
                    } finally {
                        startPending = false
                    }
                }
                // A network callback must not wait for the game thread while holding network locks.
                if (Thread.currentThread() === gameThread) load.run()
                else gameQueue().add(load)
            }
        }
        callbackObject = Official115NetworkCallbacks.create(loader, callbacksType, installedSink)
        onGameThread { callbacksField.set(net, callbackObject) }
    }

    override fun assignController(connection: Any?): Boolean = withLoader {
        onGameThread {
            val net = requireNotNull(network)
            if (!writableLobby) return@onGameThread false
            if (connection != null && !isOnline(connection)) return@onGameThread false
            assignedController = connection
            broadcastTeamList.invoke(net)
            broadcastServerInfo.invoke(net)
            true
        }
    }

    override fun connections(): List<Official115Connection> = observe().connections

    override fun observe(reportObserver: (Official115ReportFacts) -> Unit): Official115Observation = withLoader {
        onGameThread {
            val net = requireNotNull(network)
            connectionRetirements?.drainReady()
            // Same order as official packet/member mutations. Never call the adapter while locked.
            val observation = synchronized(net) { synchronized(memberLock.get(net)) {
                sampleRegistrationCapacity()
                lobbySettingsSample = runCatching { roomField.get(net)?.let(lobbyObservation::read) }.getOrNull()
                teamsLockedSample = runCatching {
                    roomField.get(net)?.let(teamsLockedField::getBoolean)
                }.getOrNull()
                val report = sampleReport(net)
                pendingOfflineSlots(net)
                val records = readConnectionsOnGameThread(net)
                if (report.inMatch) sampleMatchRoster(records, report.resyncCount)
                else {
                    matchRosterCache = emptyList()
                    matchRulesCache = null
                    lastMatchRosterSampleNanos = 0L
                    matchRosterResyncCount = null
                    appendAiSlots(records)
                }
                sampleRoomRules(net)
                Official115Observation(
                    connections = java.util.Collections.unmodifiableList(records),
                    report = report, start = matchStart,
                    registrationCapacity = registrationCapacitySample,
                    teamsLocked = teamsLockedSample, lobbySettings = lobbySettingsSample,
                    lobbyRules = roomField.get(net)?.let { lobbyObservation.rules(it, registrationCapacitySample, readUnitCap(net)) },
                    matchRules = matchRulesCache,
                )
            } }
            // Epoch bookkeeping runs before completion, but outside official locks.
            reportObserver(observation.report)
            observation
        }
    }

    /** Raw connections are used only to attach identities; completeness always comes from the slot table. */
    private fun readConnectionsOnGameThread(net: Any): ArrayList<Official115Connection> {
        val result = ArrayList<Official115Connection>()
        val raw = connectionsField.get(net)
        if (raw is Iterable<*>) for (connection in raw) {
            if (connection == null || !connectionType.isInstance(connection)) continue
            val player = playerField.get(connection)
            val connected = connectedField.getBoolean(connection) && !disconnectingField.getBoolean(connection)
            val slot = if (player == null) -1 else slotField.getInt(player)
            val ai = player != null && aiPlayerClass.isInstance(player)
            val remoteHuman = connected && player != null && !ai
            connectionShutdown.track(connection)
            result += Official115Connection(
                connection = connection,
                player = player,
                slot = slot,
                connected = connected,
                remoteHuman = remoteHuman,
                name = player?.let { playerNameField.get(it) as? String },
                fingerprint = player?.let { playerFingerprintField.get(it) as? String }
                    ?.takeIf { it.isNotBlank() },
                teamIndex = player?.let { (playerTeamField.get(it) as? Number)?.toInt() },
                pingMillis = player?.let { (playerPingField.get(it) as? Number)?.toInt() },
                ai = ai,
                spectator = player?.let { playerSpectatorMethod.invoke(it) == true } ?: false,
            )
        }
        return result
    }

    /**
     * 对局中每秒通过官方全玩家列表采样一次。把无连接但仍在玩家表中的对象
     * 保留为断线参赛者；玩家对象只留在 headless 内部，不进入上层快照。
     */
    private fun sampleMatchRoster(connections: MutableList<Official115Connection>, resyncCount: Int) {
        val now = System.nanoTime()
        if (matchRosterCache.isEmpty() || matchRosterResyncCount != resyncCount ||
            now - lastMatchRosterSampleNanos >= MATCH_ROSTER_SAMPLE_NANOS) {
            // 当前实现对局内禁止换槽；官方 quick resync 会替换 Player 对象，但保留槽位。
            val previous = matchRosterCache.associateBy { it.slot }
            val currentByPlayer = java.util.IdentityHashMap<Any, Official115Connection>()
            connections.forEach { record -> record.player?.let { currentByPlayer[it] = record } }
            val sampled = ArrayList<Official115Connection>()
            val sampledTick = tick
            matchRulesCache = network?.let(roomField::get)?.let {
                tserver.game.MatchRules(sharedControlField.getBoolean(it))
            }
            matchOutcomes.players().forEach { player ->
                val raw = currentByPlayer[player]
                val isAi = aiPlayerClass.isInstance(player)
                val spectator = playerSpectatorMethod.invoke(player) == true
                val state = matchOutcomes.read(player, sampledTick)
                val record = raw?.copy(matchState = state) ?: Official115Connection(
                    connection = player,
                    player = player,
                    slot = slotField.getInt(player),
                    connected = false,
                    remoteHuman = !isAi,
                    name = playerNameField.get(player) as? String,
                    fingerprint = runCatching { playerFingerprintField.get(player) as? String }
                        .getOrNull()?.takeIf { it.isNotBlank() },
                    teamIndex = (playerTeamField.get(player) as? Number)?.toInt(),
                    pingMillis = null,
                    ai = isAi,
                    spectator = spectator,
                    matchState = state,
                )
                sampled += record
            }
            // 官方全玩家表偶尔会先移除槽位；保留上次已识别参赛者及最后采样结果。
            val currentSlots = sampled.map { it.slot }.toSet()
            previous.forEach { (slot, record) ->
                if (slot !in currentSlots) sampled += record.copy(
                    connection = record.player ?: record.connection, connected = false, remoteHuman = !record.ai,
                    pingMillis = null,
                )
            }
            matchRosterCache = sampled
            lastMatchRosterSampleNanos = now
            matchRosterResyncCount = resyncCount
        }

        // 新连接状态每次刷新；结果字段沿用最近一次完整游戏线程采样。
        val currentByPlayer = java.util.IdentityHashMap<Any, Official115Connection>()
        connections.forEach { record -> record.player?.let { currentByPlayer[it] = record } }
        val merged = matchRosterCache.map { cached ->
            val player = cached.player ?: return@map cached
            val live = currentByPlayer[player] ?: return@map cached.copy(
                connection = player, connected = false, remoteHuman = !cached.ai,
                pingMillis = null,
            )
            live.copy(matchState = cached.matchState)
        }
        connections.clear()
        connections.addAll(merged)
    }

    /**
     * 临时采样：把官方房间规则对象的原始值打出来，用来确认客户端改 Game Options 时
     * 服务端这份状态到底有没有变化。只在变化时输出，确认后删除。
     */
    private fun sampleRoomRules(net: Any) {
        if (!sampling) return
        val room = runCatching { roomField.get(net) }.getOrNull() ?: return
        val names = listOf("a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m", "n", "o", "p", "q")
        val values = names.mapNotNull { name ->
            readMember(room, name)?.let { "$name=$it" }
        } + listOf(
            "allowJoinInProgress=" + runCatching { allowJoinInProgressField.getBoolean(net) }.getOrNull(),
            "unitCap=" + runCatching { unitCapField.getInt(net) }.getOrNull(),
        )
        val signature = values.joinToString(" ")
        if (lastRuleSignature.getAndSet(signature) != signature) println("[规则采样] $signature")
    }

    private fun readMember(target: Any, name: String): Any? = runCatching {
        target.javaClass.getField(name).get(target)
}.recoverCatching {
    var type: Class<*>? = target.javaClass
    while (type != null) {
        val declared = type.declaredFields.firstOrNull { it.name == name }
        if (declared != null) {
            declared.isAccessible = true
            return@recoverCatching declared.get(target)
        }
        type = type.superclass
    }
    null
}.getOrNull()

    /** AI 没有连接对象，身份用玩家对象本身；槽位表是唯一可靠来源。 */
    private fun appendAiSlots(target: MutableList<Official115Connection>) {
        val known = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        target.forEach { record -> record.player?.let { known.add(it) } }
        val slots = playerSlotCountField.getInt(null)
        for (slot in 0 until slots) {
            val player = runCatching { playerAtMethod.invoke(null, slot) }.getOrNull() ?: continue
            if (player in known) continue
            if (!aiPlayerClass.isInstance(player)) continue
            target += Official115Connection(
                connection = player,
                player = player,
                slot = slot,
                connected = true,
                remoteHuman = false,
                name = runCatching { playerNameField.get(player) as? String }.getOrNull(),
                teamIndex = runCatching { (playerTeamField.get(player) as? Number)?.toInt() }.getOrNull(),
                pingMillis = -1,
                ai = true,
                spectator = playerSpectatorMethod.invoke(player) == true,
            )
        }
    }

    private companion object {
        const val MATCH_ROSTER_SAMPLE_NANOS = 1_000_000_000L
    }

    override fun startMatch(): Boolean = startMatchResult() == OperationResult.Accepted

    override fun startMatchAsController(connection: Any?): Boolean =
        startMatchAsControllerResult(connection) == OperationResult.Accepted

    override fun startMatchResult(observe: (Official115ReportFacts) -> Unit): OperationResult =
        invokeStart(null, false, null, observe)

    override fun startMatchResult(expected: Official115LobbyGuard,
        observe: (Official115ReportFacts) -> Unit): OperationResult = invokeStart(null, false, expected, observe)

    override fun startMatchAsControllerResult(connection: Any?, observe: (Official115ReportFacts) -> Unit): OperationResult =
        invokeStart(connection, true, null, observe)

    override fun startMatchAsControllerResult(connection: Any?, expected: Official115LobbyGuard,
        observe: (Official115ReportFacts) -> Unit): OperationResult = invokeStart(connection, true, expected, observe)

    private fun invokeStart(connection: Any?, asController: Boolean, expected: Official115LobbyGuard?,
        observe: (Official115ReportFacts) -> Unit): OperationResult = withLoader {
        val generation = preparedStart?.generation ?: return@withLoader rejection(RejectReason.INVALID_STATE,
            OperationFailureCode.FACTS_UNAVAILABLE, "start-lifecycle", mapOf("reason" to "missing-start-context"))
        try { onGameThread {
            val result = startMatchOnGameThread(connection, asController, expected)
            if (result == OperationResult.Accepted) {
                // A missing diagnostic sample cannot turn an accepted native start into a failed attempt.
                val sampled = try { sampleReport(requireNotNull(network)) } catch (_: Exception) { null }
                sampled?.let(observe)
            }
            result
        } }
        catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            val failed = startAttempts.uncertain(generation, error)
            // Best-effort stop on the official thread; FAILED already gates every read/write/admission path.
            runCatching { gameQueue().add(Runnable {
                if (startAttempts.current?.attemptId == failed.attemptId && startAttempts.current?.rebuildRequired == true) {
                    simulationLoaded = false
                    clearMatchFacts()
                    runCatching { stoppedField.setBoolean(engine, true) }
                }
            }) }
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            System.err.println("开局线程结果未确认，必须重建房间：" + failed.failureReason)
            error.printStackTrace()
            OperationResult.Rejected(RejectReason.LOAD_FAILED, operationRejectionDetail(
                OperationFailureCode.START_EXECUTION_UNCERTAIN, "start-lifecycle", mapOf(
                    "attemptId" to failed.attemptId.toString(), "rebuildRequired" to "true",
                    "reason" to (failed.failureReason ?: "start invocation failed"))))
        }
    }

    private fun startMatchOnGameThread(connection: Any?, asController: Boolean,
        expected: Official115LobbyGuard? = null): OperationResult {
        startAttempts.current?.takeIf { it.rebuildRequired }?.let { return it.rebuildRejection() }
        val net = network ?: return rejection(RejectReason.INVALID_STATE, OperationFailureCode.WRONG_PHASE,
            "engine", mapOf("reason" to "network_unavailable"))
        if (!lobbyOpen) {
            return rejection(RejectReason.INVALID_STATE, OperationFailureCode.WRONG_PHASE,
                "engine", mapOf("phase" to "not-lobby"))
        }
        if (asController && (connection == null || connection !== assignedController ||
                !isOnline(connection) || simulationLoaded)) {
            return rejection(RejectReason.NOT_AUTHORIZED, OperationFailureCode.POLICY_DENIED,
                "engine", mapOf("reason" to "controller_not_authorized"))
        }
        if (startPending || runCatching { networkType.getMethod("n").invoke(net) == true }.getOrDefault(false)) {
            return rejection(RejectReason.INVALID_STATE, OperationFailureCode.ALREADY_STARTING,
                "engine", mapOf("startPending" to startPending.toString()))
        }
        if (!serverFlagField.getBoolean(net)) {
            return rejection(RejectReason.INVALID_STATE, OperationFailureCode.POLICY_DENIED,
                "engine", mapOf("reason" to "not_server"))
        }

        val room = roomField.get(net)
            ?: return rejection(RejectReason.INVALID_STATE, OperationFailureCode.WRONG_PHASE,
                "engine", mapOf("reason" to "room_unavailable"))
        val mapType = Class.forName("com.corrodinggames.rts.gameFramework.j.ai", false, loader)
        val kind = room.javaClass.getField("a").get(room)
        val skirmish = kind == mapType.getField("a").get(null)
        val custom = kind == mapType.getField("b").get(null)
        val mapKind = when {
            skirmish -> tserver.game.LobbyMapType.SKIRMISH
            custom -> tserver.game.LobbyMapType.CUSTOM
            else -> return rejection(RejectReason.INVALID_ARGUMENT, OperationFailureCode.MAP_TYPE_UNSUPPORTED,
                "map", mapOf("mapType" to "saved-game"))
        }
        val filename = room.javaClass.getField("b").get(room) as? String
        if (filename.isNullOrBlank()) {
            return rejection(RejectReason.INVALID_STATE, OperationFailureCode.MAP_NOT_SELECTED,
                "map", mapOf("mapType" to mapKind.name.lowercase()))
        }
        val selected = if (mapKind == tserver.game.LobbyMapType.SKIRMISH) {
            val path = if (filename.startsWith("maps/skirmish/")) filename else "maps/skirmish/$filename"
            Official115MapEntry(mapKind, path, filename, 0)
        } else {
            Official115MapEntry(mapKind, filename, filename, 0)
        }
        val source = mapSource(selected)
            ?: return rejection(RejectReason.INVALID_CONFIGURATION, OperationFailureCode.MAP_SOURCE_UNAVAILABLE,
                "map", mapOf("mapType" to mapKind.name.lowercase(), "mapId" to selected.enginePath))
        val referencedSlots = Official115MapCatalog.referencedPlayerSlots(source)
            ?: return mapRejection(OperationFailureCode.MAP_SOURCE_UNAVAILABLE,
                mapOf("mapType" to mapKind.name.lowercase(), "mapId" to selected.enginePath,
                    "reason" to "invalid-map-xml"))
        val capacity = readOrdinaryRegistrationCapacity(playerType)
            ?: return mapRejection(OperationFailureCode.FACTS_UNAVAILABLE,
                mapOf("reason" to "capacity-unavailable"))
        val requiredSlot = referencedSlots.maxOrNull()
        if (requiredSlot != null && requiredSlot >= capacity) {
            return mapRejection(OperationFailureCode.MAP_CAPACITY_MISMATCH,
                mapOf("mapType" to mapKind.name.lowercase(), "mapId" to selected.enginePath,
                    "requiredPlayerSlot" to requiredSlot.toString(),
                    "engineCapacity" to capacity.toString()))
        }

        val context = preparedStart ?: return rejection(RejectReason.INVALID_STATE, OperationFailureCode.FACTS_UNAVAILABLE,
            "start-lifecycle", mapOf("reason" to "missing-start-context"))
        val start = {
            networkMapPathField.set(net, if (mapKind == tserver.game.LobbyMapType.SKIRMISH) selected.enginePath
                else Official115MapPaths.customFile(source))
            val attempt = startAttempts.begin(context.generation, selected.enginePath)
            startPending = true
            try {
                if (networkType.getMethod("ae").invoke(net) == true) OperationResult.Accepted
                else {
                    startPending = false
                    val after = startAttempts.current
                    // A callback may already have loaded/failed after sending start packets.
                    if (after?.state in setOf(tserver.game.MatchStartState.RUNNING, tserver.game.MatchStartState.FAILED)) OperationResult.Accepted
                    else {
                        startAttempts.rejectedWithoutStart(attempt.attemptId)
                        rejection(RejectReason.INVALID_STATE, OperationFailureCode.ENGINE_START_REJECTED,
                            "engine", mapOf("operation" to "start", "mapType" to mapKind.name.lowercase(),
                                "mapId" to selected.enginePath))
                    }
                }
            } catch (error: Throwable) {
                startPending = false
                // Native post-callback work may throw after RUNNING was published; the caller still has no outcome.
                startAttempts.uncertain(context.generation, error)
                simulationLoaded = false
                clearMatchFacts()
                runCatching { stoppedField.setBoolean(engine, true) }
                if (error is VirtualMachineError || error is ThreadDeath) throw error
                System.err.println("开局调用异常，执行结果不明，房间必须重建：" + error.message)
                error.printStackTrace()
                OperationResult.Rejected(RejectReason.LOAD_FAILED, operationRejectionDetail(
                    OperationFailureCode.START_EXECUTION_UNCERTAIN, "start-lifecycle", mapOf(
                        "attemptId" to attempt.attemptId.toString(), "rebuildRequired" to "true",
                        "reason" to (startAttempts.current?.failureReason ?: "start invocation failed"))))
            }
        }
        if (disconnectedLobbyGrace == null) return if (expected == null) start() else guardedStartOnGameThread(net, expected, start)
        return synchronized(net) { synchronized(memberLock.get(net)) {
            if (pendingOfflineSlots(net)) rejection(RejectReason.INVALID_STATE, OperationFailureCode.FACTS_UNAVAILABLE,
                "start-guard", mapOf("reason" to "disconnected_lobby_slot_in_grace"))
            else if (expected == null) start() else guardedStartOnGameThread(net, expected, start)
        } }
    }

    /** The detached gate facts are compared under the same final roster/rules lock as guarded lobby writes. */
    internal fun guardedStartOnGameThread(net: Any, expected: Official115LobbyGuard,
        start: () -> OperationResult): OperationResult {
        if (!guardedLobbySupported) return rejection(RejectReason.INVALID_STATE,
            OperationFailureCode.FACTS_UNAVAILABLE, "start-guard", mapOf("reason" to "guarded_start_unsupported"))
        connectionRetirements?.drainReady()
        try {
            return synchronized(net) { synchronized(memberLock.get(net)) {
                val match = try {
                    lobbyOpen && !inMatch && !simulationLoaded && !startPending && !returnRequested &&
                        serverFlagField.getBoolean(net) && networkType.getMethod("n").invoke(net) != true &&
                        matchesLobbyGuard(net, expected)
                } catch (error: Exception) {
                    if (error is InterruptedException) Thread.currentThread().interrupt()
                    return@synchronized rejection(RejectReason.INVALID_STATE, OperationFailureCode.FACTS_UNAVAILABLE,
                        "start-guard", mapOf("reason" to "precondition_unavailable", "failure" to error.javaClass.simpleName))
                }
                if (!match) staleStartFacts()
                else {
                    check(guardedLobbyDepth == 0) { "nested guarded lobby operation" }
                    guardedLobbyDepth++
                    // Once submit begins, any exception must retain the native start's UNKNOWN semantics.
                    try { start() } finally { guardedLobbyDepth-- }
                }
            } }
        } finally {
            connectionRetirements?.drainReady()
        }
    }

    private fun staleStartFacts(): OperationResult = rejection(RejectReason.INVALID_STATE,
        OperationFailureCode.STALE_FACTS, "start-guard", mapOf("reason" to "precondition_changed"))

    /** 官方系统聊天广播必须在游戏线程执行，且引擎当前必须是服务端。 */
    override fun sendChat(text: String): Boolean = withLoader {
        onGameThread {
            val net = requireNotNull(network)
            if (!serverFlagField.getBoolean(net)) return@onGameThread false
            systemChatMethod.invoke(net, text)
            true
        }
    }

    override fun sendPrivateChat(connection: Any, text: String): Boolean = withLoader {
        onGameThread {
            val net = network ?: return@onGameThread false
            if (!serverFlagField.getBoolean(net) || !isOnline(connection)) return@onGameThread false
            privateChatMethod.invoke(net, null, null, "SERVER", text, connection)
            true
        }
    }

    override fun sendTargetedChat(connection: Any, text: String, sender: String?, colorIndex: Int): Boolean = withLoader {
        onGameThread {
            val net = network ?: return@onGameThread false
            if (!serverFlagField.getBoolean(net) || !isOnline(connection) || !isInNetworkConnections(net, connection)) {
                return@onGameThread false
            }
            val packet = chatPacketCodec.encode(text, sender, colorIndex)
            sendPacketToConnection.invoke(net, connection, packet)
            true
        }
    }

    override fun supportsRedirect(): Boolean = true

    override fun rejectRegistration(connection: Any) {
        val net = network ?: return
        Official115PlayerModeration(networkType, connectionType).kick(net, connection, "Admission rejected")
    }

    override fun sendRedirect(connection: Any, endpoint: tserver.room.RedirectEndpoint): Boolean = withLoader {
        onGameThread {
            val net = network ?: return@onGameThread false
            if (!serverFlagField.getBoolean(net) || !connectionType.isInstance(connection) ||
                !isOnline(connection) || !isInNetworkConnections(net, connection)) return@onGameThread false
            sendPacketToConnection.invoke(net, connection, redirectPacketCodec.encode(endpoint.wireAddress()))
            true
        }
    }

    private fun isInNetworkConnections(net: Any, connection: Any): Boolean {
        val live = connectionsField.get(net) as? Iterable<*> ?: return false
        return live.any { it === connection }
    }

    /** 把官方连接表 aM 的全部现存连接登记到关房收尾器；游戏线程退出后直接读取并发队列表。 */
    private fun trackLiveConnections(net: Any) {
        val track = {
            val raw = connectionsField.get(net)
            if (raw is Iterable<*>) for (connection in raw) connectionShutdown.track(connection)
        }
        runShutdownDisconnect(
            alive = gameThread?.isAlive == true,
            onThread = { onGameThread(action = track) },
            direct = track,
        )
    }

    override val guardedLobbySupported: Boolean get() = loader.retirementSerializationEnabled && connectionRetirements?.healthy == true
    private var guardedLobbyDepth = 0
    private var guardedTeamBroadcast = false
    private var guardedInfoBroadcast = false

    override fun guardedLobbyOperation(expected: Official115LobbyGuard, op: () -> OperationResult): OperationResult = withLoader {
        onGameThread {
            startAttempts.current?.takeIf { it.rebuildRequired }?.let { return@onGameThread it.rebuildRejection() }
            val net = network ?: return@onGameThread staleLobbyFacts()
            connectionRetirements?.drainReady()
            if (!guardedLobbySupported) return@onGameThread staleLobbyFacts()
            try {
                synchronized(net) { synchronized(memberLock.get(net)) guarded@{
                    if (!lobbyOpen || inMatch || simulationLoaded || startPending || returnRequested ||
                        !serverFlagField.getBoolean(net) || networkType.getMethod("n").invoke(net) == true ||
                        !matchesLobbyGuard(net, expected)) return@guarded staleLobbyFacts()
                    check(guardedLobbyDepth == 0) { "nested guarded lobby operation" }
                    guardedLobbyDepth++
                    try { op() } catch (error: Exception) {
                        if (error is InterruptedException) Thread.currentThread().interrupt()
                        rejection(RejectReason.INVALID_STATE, OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED,
                            "lobby-guard", mapOf("failure" to error.javaClass.simpleName), executionNotStarted = false)
                    } finally { guardedLobbyDepth-- }
                } }
            } finally {
                // Retirement callbacks and sends are outside net/bC, after the write linearization point.
                connectionRetirements?.drainReady()
                // Do not introduce bC -> network send inversions in our own broadcast paths.
                val info = guardedInfoBroadcast
                val teams = guardedTeamBroadcast
                guardedInfoBroadcast = false
                guardedTeamBroadcast = false
                if (info) broadcastServerInfo.invoke(net)
                if (teams) broadcastTeamList.invoke(net)
            }
        }
    }

    private fun matchesLobbyGuard(net: Any, expected: Official115LobbyGuard): Boolean {
        val room = roomField.get(net) ?: return false
        val capacity = readOrdinaryRegistrationCapacity(playerType)
        if (lobbyObservation.read(room) != expected.settings || teamsLockedField.getBoolean(room) != expected.teamsLocked ||
            lobbyObservation.rules(room, capacity, readUnitCap(net)) != expected.rules || assignedController !== expected.controller) return false
        val live = readConnectionsOnGameThread(net)
        appendAiSlots(live)
        val current = live.filter { it.player != null && (it.remoteHuman || it.ai) }
        if (current.size != expected.members.size) return false
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        for (member in expected.members) {
            if (!seen.add(member.connection)) return false
            val record = current.singleOrNull { it.connection === member.connection && it.player === member.player } ?: return false
            val fact = member.expected
            val team = record.teamIndex?.let { if (it == -3) null else if (it < 0) tserver.game.LobbyTeam.Auto else tserver.game.LobbyTeam.Fixed(it) }
            if (record.slot != fact.slot || record.connected != fact.connected || record.remoteHuman != fact.remoteHuman ||
                record.ai != fact.ai || record.spectator != fact.spectator || team != fact.team ||
                playerAtMethod.invoke(null, fact.slot) !== member.player) return false
        }
        // A slot entrant omitted by connection identity mapping is still a changed full-roster fact.
        val all = matchOutcomes.players()
        if (all.size != expected.members.size || all.any { player -> expected.members.none { it.player === player } }) return false
        return true
    }

    private fun staleLobbyFacts(): OperationResult = rejection(RejectReason.INVALID_STATE,
        OperationFailureCode.STALE_FACTS, "lobby-guard", mapOf("reason" to "precondition_changed"))

    private fun publishLobbyChanges(net: Any, info: Boolean = false) {
        if (guardedLobbyDepth > 0) {
            guardedInfoBroadcast = guardedInfoBroadcast || info
            guardedTeamBroadcast = true
        } else {
            if (info) broadcastServerInfo.invoke(net)
            broadcastTeamList.invoke(net)
        }
    }

    /** 加一个 AI：只在已开房、未在开局中、且引擎是服务端时执行；结果用槽位差集确认。 */
    override fun addAi(): Boolean = addAiResult() == OperationResult.Accepted

    override fun addAiResult(): OperationResult = withLoader {
        onGameThread {
            startAttempts.current?.takeIf { it.rebuildRequired }?.let { return@onGameThread it.rebuildRejection() }
            if (!writableLobby) {
                return@onGameThread rejection(RejectReason.INVALID_STATE, OperationFailureCode.WRONG_PHASE,
                    "engine", mapOf("lobbyOpen" to lobbyOpen.toString(), "startPending" to startPending.toString()))
            }
            val net = requireNotNull(network)
            if (!serverFlagField.getBoolean(net)) {
                return@onGameThread rejection(RejectReason.INVALID_STATE, OperationFailureCode.POLICY_DENIED,
                    "engine", mapOf("reason" to "not_server"))
            }
            admitOfficial115AiSlot(slotAdmission) add@{
                val capacity = readOrdinaryRegistrationCapacity(playerType)
                    ?: return@add rejection(RejectReason.INVALID_CONFIGURATION,
                        OperationFailureCode.FACTS_UNAVAILABLE, "engine", mapOf("reason" to "capacity-unavailable"))
                val free = (0 until capacity).any { playerAtMethod.invoke(null, it) == null }
                if (!free) {
                    return@add rejection(RejectReason.INVALID_STATE, OperationFailureCode.NO_FREE_SLOTS,
                        "engine", mapOf("engineCapacity" to capacity.toString(), "occupied" to capacity.toString()))
                }
                val before = aiSlots()
                val possibleSlot = nextFreePlayerSlotMethod.invoke(null) as Int
                val added = try {
                    addAiMethod.invoke(net)
                    aiSlots().size > before.size
                } catch (error: java.lang.reflect.InvocationTargetException) {
                    return@add rejection(RejectReason.INVALID_STATE,
                        OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, "engine",
                        mapOf("operation" to "add-ai", "engineCapacity" to capacity.toString(),
                            "failure" to (error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName)),
                        executionNotStarted = false)
                }
                if (added) OperationResult.Accepted
                else rejection(RejectReason.INVALID_STATE, OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED,
                    "engine", mapOf("operation" to "add-ai", "engineCapacity" to capacity.toString(),
                        "freeSlotBefore" to possibleSlot.toString()), executionNotStarted = false)
            }
        }
    }

    override fun removeAi(target: Official115Connection, actor: Any?): tserver.game.OperationResult = withLoader {
        onGameThread {
            if (!writableLobby) {
                return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
            }
            if (guardedLobbyDepth == 0) aiRemoval.apply(requireNotNull(network), target, actor, assignedController)
            else {
                // Full guard already proved incarnation/type/slot; retain the official AI-only primitive.
                val player = target.player
                if (player == null || !target.ai || target.remoteHuman || !aiPlayerClass.isInstance(player) ||
                    playerAtMethod.invoke(null, target.slot) !== player || slotField.getInt(player) != target.slot ||
                    actor != null && (actor !== assignedController || !isOnline(actor))) {
                    return@onGameThread staleLobbyFacts()
                }
                networkType.getMethod("f", playerType).invoke(requireNotNull(network), player)
                publishLobbyChanges(requireNotNull(network))
                if (playerAtMethod.invoke(null, target.slot) == null) OperationResult.Accepted else
                    rejection(RejectReason.INVALID_STATE, OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED,
                        "lobby-members", mapOf("operation" to "remove-ai"), executionNotStarted = false)
            }
        }
    }

    /** 批量写房间规则：逐项写 + 回读确认，全部成功后按 SERVER_INFO → TEAM_LIST 回播一次。 */
    override fun applyRoomRules(rules: Map<String, String>): Boolean = withLoader {
        onGameThread {
            if (rules.isEmpty() || !writableLobby) return@onGameThread false
            val net = requireNotNull(network)
            if (!serverFlagField.getBoolean(net)) return@onGameThread false
            val room = runCatching { roomField.get(net) }.getOrNull()
            if (!rules.all { (key, value) -> roomRules.valid(room, net, settings, key, value) }) return@onGameThread false
            val applied = rules.all { (key, value) -> roomRules.write(room, net, settings, key, value) }
            if (!applied) return@onGameThread false
            // 先 SERVER_INFO 再 TEAM_LIST：客户端的地图预览与规则面板都靠这两个包刷新。
            publishLobbyChanges(net, info = true)
            true
        }
    }

    override fun updateMember(target: Official115Connection, actor: Any?, position: tserver.game.LobbyPosition?,
        team: tserver.game.LobbyTeam?, allowSwap: Boolean): tserver.game.OperationResult = withLoader {
        onGameThread {
            if (!writableLobby) {
                return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
            }
            lobbyMembers.apply(requireNotNull(network), target, actor, assignedController, position, team, allowSwap,
                broadcastChanges = guardedLobbyDepth == 0).also {
                if (guardedLobbyDepth > 0 && it == OperationResult.Accepted) publishLobbyChanges(requireNotNull(network))
            }
        }
    }

    override fun updateSelfMember(target: Official115Connection, actor: Any, position: tserver.game.LobbyPosition?,
        team: tserver.game.LobbyTeam?, allowSwap: Boolean): OperationResult = withLoader { onGameThread {
        if (!writableLobby) return@onGameThread staleLobbyFacts()
        lobbyMembers.apply(requireNotNull(network), target, actor, assignedController, position, team, allowSwap,
            selfService = true, broadcastChanges = guardedLobbyDepth == 0).also {
            if (guardedLobbyDepth > 0 && it == OperationResult.Accepted) publishLobbyChanges(requireNotNull(network))
        }
    } }

    override fun swapMembers(first: Official115Connection, second: Official115Connection, actor: Any?): OperationResult =
        withLoader { onGameThread {
            if (!writableLobby) return@onGameThread staleLobbyFacts()
            lobbyMembers.swap(requireNotNull(network), first, second, actor, assignedController,
                broadcastChanges = guardedLobbyDepth == 0).also {
                if (guardedLobbyDepth > 0 && it == OperationResult.Accepted) publishLobbyChanges(requireNotNull(network))
            }
        } }

    override fun kickPlayer(target: Any, actor: Any?, reason: String): tserver.game.OperationResult = try {
        withLoader {
            onGameThread {
                if (!tserver.game.validKickReason(reason)) {
                    return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_ARGUMENT)
                }
                val net = network ?: return@onGameThread tserver.game.OperationResult.Rejected(
                    tserver.game.RejectReason.INVALID_STATE,
                )
                if (!serverFlagField.getBoolean(net)) {
                    return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
                }
                val match = inMatch
                if (!lobbyOpen && !match) {
                    return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
                }
                if (!connectionType.isInstance(target) || !isInNetworkConnections(net, target)) {
                    return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_ARGUMENT)
                }
                if (!isOnline(target)) {
                    return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
                }
                if (actor != null) {
                    if (!connectionType.isInstance(actor) || !isInNetworkConnections(net, actor) || !isOnline(actor) ||
                        !isControllerActor(actor, match)) {
                        return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.NOT_AUTHORIZED)
                    }
                    if (actor === target || playerField.get(actor) === playerField.get(target)) {
                        return@onGameThread tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_ARGUMENT)
                    }
                }
                // 只排队官方 150 与 111；客户端收件、菜单切换及连接回收由官方流程继续完成。
                playerModeration.kick(net, target, reason)
                tserver.game.OperationResult.Accepted
            }
        }
    } catch (error: Exception) {
        // 不输出异常消息、连接对象或踢出理由；反射异常链仍可定位绑定／发送失败类型。
        val failureTypes = generateSequence<Throwable>(error) { it.cause }
            .take(8).joinToString(" -> ") { it.javaClass.name }
        System.err.println("官方踢人校验或 150→111 调用失败：$failureTypes")
        tserver.game.OperationResult.Rejected(tserver.game.RejectReason.INVALID_STATE)
    }

    /** 选图只改战役室状态；自定义地图发送及实际加载仍由官方开局流程完成。 */
    override fun selectMap(entry: Official115MapEntry, connection: Any?): Boolean =
        selectMapResult(entry, connection) == OperationResult.Accepted

    override fun selectMapResult(entry: Official115MapEntry, connection: Any?): OperationResult = withLoader {
        onGameThread {
            // null 仅供适配器验证过的 RoomActor.Server；玩家请求必须携带有效房主连接。
            if (!writableLobby) {
                return@onGameThread rejection(RejectReason.INVALID_STATE, OperationFailureCode.WRONG_PHASE,
                    "engine", mapOf("lobbyOpen" to lobbyOpen.toString(), "startPending" to startPending.toString()))
            }
            if (connection != null && (connection !== assignedController || !isOnline(connection))) {
                return@onGameThread rejection(RejectReason.NOT_AUTHORIZED, OperationFailureCode.POLICY_DENIED,
                    "engine", mapOf("operation" to "select-map"))
            }
            if (entry.type == tserver.game.LobbyMapType.SAVED_GAME) {
                return@onGameThread rejection(RejectReason.INVALID_ARGUMENT,
                    OperationFailureCode.MAP_TYPE_UNSUPPORTED, "map", mapOf("mapType" to "saved-game"))
            }
            val net = requireNotNull(network)
            if (!serverFlagField.getBoolean(net)) {
                return@onGameThread rejection(RejectReason.INVALID_STATE, OperationFailureCode.POLICY_DENIED,
                    "engine", mapOf("reason" to "not_server"))
            }
            val source = mapSource(entry)
                ?: return@onGameThread rejection(RejectReason.INVALID_CONFIGURATION,
                    OperationFailureCode.MAP_SOURCE_UNAVAILABLE, "map",
                    mapOf("mapType" to entry.type.name.lowercase(), "mapId" to entry.enginePath))
            val room = roomField.get(net)
                ?: return@onGameThread rejection(RejectReason.INVALID_STATE,
                    OperationFailureCode.WRONG_PHASE, "engine", mapOf("reason" to "room_unavailable"))
            val typeField = room.javaClass.getField("a")
            val pathField = room.javaClass.getField("b")
            val typeName = if (entry.type == tserver.game.LobbyMapType.SKIRMISH) "a" else "b"
            val mapType = Class.forName("com.corrodinggames.rts.gameFramework.j.ai", false, loader).getField(typeName).get(null)
            val roomPath = Official115MapCatalog.roomPath(entry)
            val networkPath = if (entry.type == tserver.game.LobbyMapType.CUSTOM) Official115MapPaths.customFile(source)
                else Official115MapCatalog.networkPath(entry)
            val previous = listOf(typeField.get(room), pathField.get(room), networkMapPathField.get(net))
            try {
                typeField.set(room, mapType)
                pathField.set(room, roomPath)
                networkMapPathField.set(net, networkPath)
                check(typeField.get(room) == mapType && pathField.get(room) == roomPath &&
                    networkMapPathField.get(net) == networkPath) { "地图字段回读不一致" }
            } catch (error: Exception) {
                typeField.set(room, previous[0])
                pathField.set(room, previous[1])
                networkMapPathField.set(net, previous[2])
                throw error
            }
            publishLobbyChanges(net, info = true)
            OperationResult.Accepted
        }
    }

    /** 路径必须来自指定目录；选图和开局均复查，拒绝目录外链接及已删除文件。 */
    private fun mapSource(entry: Official115MapEntry): Path? {
        val root = when (entry.type) {
            tserver.game.LobbyMapType.SKIRMISH -> gameDir.resolve("assets/maps/skirmish")
            tserver.game.LobbyMapType.CUSTOM -> customMapsDir ?: return null
            tserver.game.LobbyMapType.SAVED_GAME -> return null
        }
        val name = if (entry.type == tserver.game.LobbyMapType.SKIRMISH)
            entry.enginePath.removePrefix("maps/skirmish/") else entry.enginePath
        return runCatching {
            val relative = Path.of(name)
            if (relative.isAbsolute || relative.any { it.toString() == ".." }) return null
            val base = root.toRealPath()
            val source = base.resolve(relative).toRealPath()
            source.takeIf { it.startsWith(base) && Files.isRegularFile(it) && it.toString().endsWith(".tmx", true) }
        }.getOrNull()
    }

    private fun aiSlots(): Set<Int> {
        val slots = playerSlotCountField.getInt(null)
        val result = LinkedHashSet<Int>()
        for (slot in 0 until slots) {
            val player = runCatching { playerAtMethod.invoke(null, slot) }.getOrNull() ?: continue
            if (aiPlayerClass.isInstance(player)) result += slot
        }
        return result
    }

    override val lobbyOpen: Boolean
        get() = listener?.let { socket ->
            network?.let { networkActive.getBoolean(it) } == true &&
                socket.isBound && !socket.isClosed && gameThread?.isAlive == true
        } == true

    override val inMatch: Boolean
        get() {
            if (!simulationLoaded || startAttempts.current?.rebuildRequired == true) return false
            val net = network ?: return false
            if (networkType.getMethod("n").invoke(net) != true) return false
            val map = mapField.get(engine) ?: return false
            val cursor = map.javaClass.getField("W")
            require(cursor.type == Boolean::class.javaPrimitiveType)
            return cursor.getBoolean(map)
        }

    override val tick: Long?
        get() = if (inMatch) (tickField.get(engine) as Number).toLong() else null

    private val reportObservationPending = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var reportQueue: ConcurrentLinkedQueue<Runnable>? = null

    private fun sampleReport(net: Any): Official115ReportFacts {
        val matching = inMatch
        return Official115ReportFacts(matching, lobbyOpen, if (matching) tickField.getInt(engine).toLong() else null,
            resyncCountField.getInt(net), matchTimeOrigin, startAttempt)
    }

    override fun readActionRules(context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitActionRulesResult =
        withLoader { onGameThread {
            if ((!lobbyOpen && !inMatch) || returnRequested) {
                return@onGameThread tserver.game.UnitActionRulesResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
            }
            Official115ClientActions.snapshot(loader, context(resyncCountField.getInt(requireNotNull(network))))
        } }

    override fun readPlayerResources(query: tserver.game.PlayerResourceQuery,
        context: (Int) -> tserver.game.GameplayContext): tserver.game.PlayerResourceResult = withLoader {
        val frozen = query.copy(resourceKeys = query.resourceKeys.toSet())
        onGameThread {
            fun reject(reason: tserver.game.ResourceQueryFailure) = tserver.game.PlayerResourceResult.Rejected(reason)
            val net = network ?: return@onGameThread reject(tserver.game.ResourceQueryFailure.NOT_READY)
            // 与既有查询共享官方线程和 resync->epoch 更新，不从官方锁内调用适配器 monitor。
            val resync = resyncCountField.getInt(net)
            val current = context(resync)
            synchronized(net) { synchronized(memberLock.get(net)) {
                when {
                    !inMatch || returnRequested -> reject(tserver.game.ResourceQueryFailure.NOT_READY)
                    resyncCountField.getInt(net) != resync -> reject(tserver.game.ResourceQueryFailure.STALE_CONTEXT)
                    else -> resourceQueries.readPlayer(requireNotNull(engine), current, frozen)
                }
            } }
        }
    }

    override fun readUnitResources(query: tserver.game.UnitResourceQuery,
        context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitResourceResult = withLoader {
        val frozen = query.copy(resourceKeys = query.resourceKeys.toSet())
        onGameThread {
            fun reject(reason: tserver.game.ResourceQueryFailure) = tserver.game.UnitResourceResult.Rejected(reason)
            val net = network ?: return@onGameThread reject(tserver.game.ResourceQueryFailure.NOT_READY)
            // 与既有查询共享官方线程和 resync->epoch 更新，不从官方锁内调用适配器 monitor。
            val resync = resyncCountField.getInt(net)
            val current = context(resync)
            synchronized(net) { synchronized(memberLock.get(net)) {
                when {
                    !inMatch || returnRequested -> reject(tserver.game.ResourceQueryFailure.NOT_READY)
                    resyncCountField.getInt(net) != resync -> reject(tserver.game.ResourceQueryFailure.STALE_CONTEXT)
                    else -> resourceQueries.readUnit(requireNotNull(engine), current, frozen)
                }
            } }
        }
    }

    override fun readUnits(query: tserver.game.UnitQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitQueryResult =
        withLoader { onGameThread {
            if (!inMatch || returnRequested) return@onGameThread tserver.game.UnitQueryResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
            unitGameplay.read(requireNotNull(engine), context(resyncCountField.getInt(requireNotNull(network))), query)
        } }

    override fun countUnits(query: tserver.game.UnitCountQuery, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitCountResult =
        withLoader { onGameThread {
            if (!inMatch || returnRequested) return@onGameThread tserver.game.UnitCountResult.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
            unitGameplay.count(requireNotNull(engine), context(resyncCountField.getInt(requireNotNull(network))), query)
        } }

    override fun submitUnitAction(request: tserver.game.UnitActionRequest, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitActionSubmission =
        withLoader { onGameThread {
            if (!inMatch || returnRequested) return@onGameThread tserver.game.UnitActionSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
            // 最终epoch校验、解析单位、校验白名单、组包和入队都在本次游戏线程任务内。
            unitGameplay.submit(requireNotNull(engine), requireNotNull(network),
                context(resyncCountField.getInt(requireNotNull(network))), request)
        } }

    override fun spawnUnit(request: tserver.game.UnitSpawnRequest, context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitSpawnSubmission =
        withLoader { onGameThread {
            if (!inMatch || returnRequested) return@onGameThread tserver.game.UnitSpawnSubmission.Rejected(tserver.game.UnitGameplayFailure.NOT_READY)
            // 玩家存活判定、类型白名单、组包和入队都在本次游戏线程任务内完成。
            unitGameplay.spawn(requireNotNull(engine), requireNotNull(network),
                context(resyncCountField.getInt(requireNotNull(network))), request)
        } }

    override val trackedSpawnsSupported: Boolean get() = guardedLobbySupported

    override fun spawnGuardedUnit(request: tserver.game.GuardedUnitSpawnRequest,
        context: (Int) -> tserver.game.GameplayContext): tserver.game.UnitSpawnSubmission = withLoader { onGameThread {
        fun reject(reason: tserver.game.UnitGameplayFailure) = tserver.game.UnitSpawnSubmission.Rejected(reason)
        if (!request.valid()) return@onGameThread reject(tserver.game.UnitGameplayFailure.INVALID_ARGUMENT)
        val net = network ?: return@onGameThread reject(tserver.game.UnitGameplayFailure.NOT_READY)
        connectionRetirements?.drainReady()
        if (!trackedSpawnsSupported) return@onGameThread reject(tserver.game.UnitGameplayFailure.NOT_READY)
        // Bookkeeping only, outside official locks; no plugin callback or adapter monitor acquisition.
        val resync = resyncCountField.getInt(net)
        val current = context(resync)
        synchronized(net) { synchronized(memberLock.get(net)) guarded@{
            if (!inMatch || returnRequested) return@guarded reject(tserver.game.UnitGameplayFailure.NOT_READY)
            if (resyncCountField.getInt(net) != resync) return@guarded reject(tserver.game.UnitGameplayFailure.STALE_CONTEXT)
            val proof = spawnParticipants ?: return@guarded reject(tserver.game.UnitGameplayFailure.NOT_READY)
            val owner = playerAtMethod.invoke(null, request.ownerSlot)
            proof.rejection(request, current, matchStart, owner)?.let { return@guarded reject(it) }
            unitGameplay.spawnGuarded(requireNotNull(engine), net, current, request, requireNotNull(owner))
        } }
    } }

    override fun observeReport(await: Boolean, observer: (Official115ReportFacts?) -> Unit) {
        val sample = { sampleReport(requireNotNull(network)) }
        if (await) withLoader { onGameThread { observer(sample()) } }
        else {
            val queue = reportQueue ?: return
            if (gameThread?.isAlive == true && reportObservationPending.compareAndSet(false, true)) {
                queue.add(Runnable {
                    try {
                        val facts = try { sample() } catch (_: Exception) { null }
                        observer(facts)
                    } finally { reportObservationPending.set(false) }
                })
            }
        }
    }

    override fun openLobby(): Boolean = withLoader {
        lastOpenRejection = null
        onGameThread(timeoutMillis = Official115OperationTimeouts.OPEN_LOBBY_MILLIS) {
            if (lobbyOpen) return@onGameThread true
            val net = requireNotNull(network)
            val settingsObject = requireNotNull(settings) { "官方设置对象尚未就绪" }
            // TODO(HTTP兼容): 接入官方列表/HTTPS 时补齐 Android HTTP 空桩，再验证开启路径。
            publicInfoQuery.setBoolean(null, publicInfoQueryEnabled)
            val loadedMods = mods?.apply(requireNotNull(engine), net).orEmpty()
            Official115ActionRuleBindings.validate(loader, loader.actionRules)
            refreshHandshakeChecksum(requireNotNull(engine))
            // 官方 b(boolean) 会无条件用 SettingsEngine.networkPort 覆盖 NetworkEngine.m，
            // 所以必须在调用前写入配置端口；无头环境写 Preferences 无效（getIntPref 走默认值）。
            // Reapply at the last pre-listen boundary; namespace persistence belongs to deployment.
            Official115ServerNamespace.apply(settingsObject, serverNamespace)
            if (serverNamespace != null) check(networkType.getMethod("ab").invoke(net) == serverNamespace) {
                "官方 packet 161 server namespace 写入未生效"
            }
            settingsPortField.setInt(settingsObject, listenPort)
            check(settingsPortField.getInt(settingsObject) == listenPort) {
                "官方 networkPort 写入未生效：期望 $listenPort"
            }
            // close may have begun while Mod parsing was running after a timeout. Never start
            // listening late, or let cleanup miss a host attempt that is already in progress.
            hosting.open {
                if (hostMethod.invoke(net, false) != true) {
                    disconnectMethod.invoke(net, "TServer hosting failed")
                    hosting.disconnected()
                    return@open false
                }
                hostPlayer.detachDefaultHost(net)
                println("内部房主已移出普通玩家槽位。")
                val acceptor = acceptorField.get(net) ?: error("官方 TCP 接收器未创建")
                val tcp = socketField.get(acceptor) as? ServerSocket ?: error("官方 TCP socket 未创建")
                val udpAcceptor = udpAcceptorField.get(net) ?: error("官方 UDP 接收器未创建")
                val udp = socketField.get(udpAcceptor) as? ServerSocket ?: error("官方 UDP socket 未创建")
                listener = tcp
                check(lobbyOpen) { "官方开房返回成功但 TCP 监听未就绪" }
                val appliedPort = networkPortField.getInt(net)
                check(appliedPort == listenPort) {
                    "官方网络端口字段与配置不一致：期望 $listenPort，实际 $appliedPort"
                }
                // 回读真实 socket：TCP 与 UDP 都必须落在配置端口，日志一致不算数。
                check(Official115ListenPorts.allMatch(listenPort, tcp.localPort, udp.localPort)) {
                    "官方监听端口与配置不一致：期望 $listenPort，TCP=${tcp.localPort}，UDP=${udp.localPort}"
                }
                sampleRegistrationCapacity()
                val expectedCapacity = requestedCapacity
                if (expectedCapacity != null) {
                    val actual = registrationCapacitySample
                    if (actual == null || actual < expectedCapacity) {
                        lastOpenRejection = rejection(RejectReason.INVALID_CONFIGURATION,
                            OperationFailureCode.ENGINE_START_REJECTED, "capacity",
                            mapOf("stage" to "verify-after-host", "requestedCapacity" to expectedCapacity.toString(),
                                "engineCapacity" to (actual?.toString() ?: "unavailable")))
                        trackLiveConnections(net)
                        runCatching { disconnectMethod.invoke(net, "TServer capacity verification failed") }
                        runCatching { tcp.close() }
                        runCatching { udp.close() }
                        // Keep the cleanup obligation for tracked connections/retirements,
                        // including a failed disconnect, until close() finishes it.
                        if (tcp.isClosed) listener = null
                        return@open false
                    }
                }
                val home = Path.of("").toAbsolutePath().normalize()
                modExports = loadedMods.map { mod ->
                    Official115ModExport(mod.id, mods?.displayName(mod.id) ?: mod.id, home.resolve("assets/builtin_mods_enabled").resolve(mod.id), mod.contentDigest, home)
                }
                println("官方监听端口：TCP=${tcp.localPort} UDP=${udp.localPort}（配置 $listenPort）")
                true
            }
        }
    }

    override fun openLobbyResult(): OperationResult {
        val opened = openLobby()
        return if (opened) OperationResult.Accepted
        else lastOpenRejection ?: rejection(RejectReason.OPEN_FAILED,
            OperationFailureCode.ENGINE_START_REJECTED, "hosting",
            mapOf("operation" to "open-lobby"), executionNotStarted = false)
    }

    /** 只在游戏线程调用；实时重算并写回官方包 110 使用的 checksum 字段。 */
    private fun refreshHandshakeChecksum(instance: Any): Int =
        onGameThread {
            val value = liveUnitsChecksum.invoke(null) as Int
            handshakeChecksumField.setInt(instance, value)
            value
        }

    @Suppress("UNCHECKED_CAST")
    private fun gameQueue(): ConcurrentLinkedQueue<Runnable> {
        val queue = bindings.gameLogicClass.getField("k").get(requireNotNull(engine))
        check(queue is ConcurrentLinkedQueue<*>) { "官方游戏线程队列不可用" }
        return queue as ConcurrentLinkedQueue<Runnable>
    }

    private fun <T> onGameThread(timeoutMillis: Long = Official115OperationTimeouts.GAME_THREAD_MILLIS, action: () -> T): T {
        require(timeoutMillis > 0)
        val thread = requireNotNull(gameThread)
        check(thread.isAlive) { "官方游戏线程已退出" }
        if (Thread.currentThread() === thread) return action()
        val queue = gameQueue()
        val task = FutureTask<T> { withLoader(action) }
        queue.add(task)
        return try {
            task.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: Exception) {
            // 取消尚未执行的任务；运行中的任务可能已生效，上层必须销毁而非重发。
            task.cancel(false)
            queue.remove(task)
            if (error is java.util.concurrent.TimeoutException) throw java.util.concurrent.TimeoutException(
                "Official game-thread operation timed out after ${timeoutMillis}ms"
            ).apply { initCause(error) }
            throw error
        }
    }

    private fun isOnline(connection: Any): Boolean =
        connectionType.isInstance(connection) && connectedField.getBoolean(connection) &&
            !disconnectingField.getBoolean(connection) &&
            playerField.get(connection)?.let { !aiPlayerClass.isInstance(it) } == true

    /**
     * 大厅只认 controller 当前连接；局内允许同一槽位的新连接接替旧 controller。
     * 槽位取自两侧官方 Player 对象，认证不依赖昵称或客户端提交值。
     */
    private fun isControllerActor(actor: Any, match: Boolean): Boolean {
        val controller = assignedController ?: return false
        if (actor === controller) return true
        if (!match) return false
        val actorPlayer = playerField.get(actor) ?: return false
        val controllerPlayer = playerField.get(controller) ?: return false
        val controllerSlot = slotField.getInt(controllerPlayer)
        return controllerSlot >= 0 && slotField.getInt(actorPlayer) == controllerSlot
    }

    /** Official ac.b() success callback: perform the dedicated map/simulation load on the
     * official game thread, then publish the same readiness fields as the stock path. */
    private fun loadSimulationOnGameThread(): Boolean = onGameThread {
        // 同一模拟的重复成功回调既不重载地图，也不刷新开始原点。
        if (simulationLoaded) return@onGameThread true
        val instance = requireNotNull(engine)
        val net = requireNotNull(network)
        customMapField.set(instance, null)
        currentMapPathField.set(instance, networkMapPathField.get(net))
        val modeType = Class.forName("com.corrodinggames.rts.gameFramework.s", false, loader)
        val multiplayer = modeType.getField("b").get(null)
        Official115MapLoadErrors.capture {
            bindings.engineClass.getMethod("a", Boolean::class.javaPrimitiveType, modeType)
                .invoke(instance, true, multiplayer)
        }
        val map = mapField.get(instance) ?: return@onGameThread false
        val cursor = map.javaClass.getField("W")
        require(cursor.type == Boolean::class.javaPrimitiveType)
        if (!cursor.getBoolean(map)) return@onGameThread false
        // Freeze only here, never at request acceptance or at the first later observation.
        // The game thread excludes start/resync interleaving; official network/member locks exclude
        // concurrent registration/member writes. Copy-only preparation avoids adapter lock inversion.
        synchronized(net) { synchronized(memberLock.get(net)) {
            check(startAttempts.current?.state == tserver.game.MatchStartState.LOADING) { "Start attempt no longer active" }
            val origin = MatchTimeOrigin(UUID.randomUUID().toString(), Instant.now(), System.nanoTime())
            val context = preparedStart
            val facts = context?.let { tserver.game.MatchStartFacts(origin,
                it.generation, (tickField.get(instance) as Number).toLong()) }
            val participants = if (context == null) null else try {
                startRoster.freeze(context, origin, readConnectionsOnGameThread(net))
            } catch (error: Exception) {
                System.err.println("开局完整名册无法证明：${error.javaClass.simpleName}")
                null
            }
            val started = Official115MatchStart(origin, facts, participants)
            matchStart = started
            spawnParticipants = participants?.let { roster ->
                val objects = roster.associate { it.slot to requireNotNull(playerAtMethod.invoke(null, it.slot)) }
                Official115SpawnParticipants(started, objects)
            }
            preparedStart = null
            matchRosterCache = emptyList()
            matchRulesCache = null
            matchRosterResyncCount = null
            lastMatchRosterSampleNanos = 0L
            reloadMapField.setBoolean(instance, false)
            stoppedField.setBoolean(instance, false)
            // A successful initial map load discarded the previous command queue. Release
            // its deduplication latch before ticking this world. Never reset it on live resync.
            quickResyncQueued.setBoolean(net, false)
            networkReadyField.setBoolean(net, true)
            simulationLoaded = true
        } }
        true
    }

    override fun close() = withLoader {
        val hostingAttempted = hosting.beginClose()
        registrationCapacitySample = null
        teamsLockedSample = null
        lobbySettingsSample = null
        lastOpenRejection = null
        modExports = null
        deferredRegistrations?.close()
        // 工厂中途抛错时，官方可能已经发布部分单例，仍尝试通过正式停止入口回收。
        val instance = engine ?: if (factoryAttempted) bindings.singletonGetter.invoke(null) else null
        if (instance != null) {
            (network ?: instance).let(Official115ChecksumAdmission::clear)
            // 先解析线程引用：断开监听要依据它是否存活决定在哪执行。
            gameThread = gameThread ?: threadField.get(instance) as? Thread
            if (hostingAttempted) {
                val net = requireNotNull(network)
                // 官方 disconnect 之前先登记连接表里全部现存连接，保证没有经过名册采样/注册回调的连接也被覆盖。
                trackLiveConnections(net)
                // Drain before stock disconnect can register another connection in a full lane.
                // If retained failures fill it, still force all tracked sockets before retrying close.
                connectionRetirements?.let { retirements ->
                    var ready = false
                    runShutdownDisconnect(gameThread?.isAlive == true,
                        { onGameThread { ready = retirements.prepareShutdown() } }, { ready = retirements.prepareShutdown() })
                    if (!ready) connectionShutdown.closeAll("TServer shutdown")
                }
                // 游戏线程已退出时排队调用会立刻抛错，监听就永远无法回收；官方 ad.b(String)
                // 是 public synchronized 且只 join TCP/UDP accept 线程，可直接在调用线程执行。
                runShutdownDisconnect(
                    alive = gameThread?.isAlive == true,
                    onThread = { onGameThread { disconnectMethod.invoke(net, "TServer shutdown") } },
                    direct = { disconnectMethod.invoke(net, "TServer shutdown") },
                )
                // 官方 disconnect 只发 111 并清表，不关闭 socket、不等接收线程；这里按官方收尾语义
                // 有界关闭本引擎见过的连接。失败会抛错并保留追踪记录，下次 close 可重试。
                connectionShutdown.closeAll("TServer shutdown")
                check(listener?.isClosed != false) { "官方监听尚未关闭" }
                listener = null
                hosting.disconnected()
            }
            connectionRetirements?.let { retirements ->
                runShutdownDisconnect(gameThread?.isAlive == true,
                    { onGameThread { retirements.drainForShutdown() } }, { retirements.drainForShutdown() })
            }
            // Keep the official acceptor blocked until its own disconnect marks it stopped and
            // closes the listener. Earlier ingress shutdown would look like an unexpected accept
            // failure and trigger the official automatic listener-recreation branch.
            (network ?: instance).let(Official115DirectModSync::clear)
            stopMethod.invoke(instance)
            if (gameThread?.isAlive == true) throw IOException("官方游戏线程仍在运行")
            solvers.stop(instance)
        }
        // 官方资产索引、音频等辅助线程继承引擎 CCL。先等待正常退出，再短暂请求中断；
        // 仍存活时保留初始化线程和加载器，交给父进程强制替换整个 worker。
        val remainingLoaderThreads = stopLoaderThreads(loader)
        if (remainingLoaderThreads.isNotEmpty()) {
            throw IOException("官方辅助线程尚未退出：" + remainingLoaderThreads.joinToString { it.name })
        }
        connectionRetirements?.drainForShutdown()
        network?.let(Official115ConnectionRetirementBridge::clear)
        connectionRetirements = null
        network?.let(Official115RegistrationBridge::clear)
        deferredRegistrations = null
        engine = null
        simulationLoaded = false
        clearMatchFacts()
        reportQueue = null
        gameThread = null
        network = null
    }

    private inline fun <T> withLoader(action: () -> T): T {
        val current = Thread.currentThread()
        val previous = current.contextClassLoader
        current.contextClassLoader = loader
        return try { action() } finally { current.contextClassLoader = previous }
    }
}

/**
 * 关闭监听时的执行线程选择。
 *
 * 游戏线程存活时必须排队到游戏线程执行；线程已经退出（崩溃）时排队会立刻抛错，
 * 使监听无法回收，此时只能直接调用官方的同步断开入口。
 */
internal fun runShutdownDisconnect(alive: Boolean, onThread: () -> Unit, direct: () -> Unit) {
    if (alive) onThread() else direct()
}

/** Bounded cooperative shutdown for threads that retain the official loader. */
internal fun stopLoaderThreads(
    loader: ClassLoader,
    current: Thread = Thread.currentThread(),
    gracefulMillis: Long = 5_000,
    interruptGraceMillis: Long = 1_000,
): List<Thread> {
    require(gracefulMillis >= 0 && interruptGraceMillis >= 0)
    fun ownedLiveThreads() = Thread.getAllStackTraces().keys
        .filter { it !== current && it.isAlive && it.contextClassLoader === loader }
    val gracefulDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(gracefulMillis)
    for (thread in ownedLiveThreads()) {
        val remaining = gracefulDeadline - System.nanoTime()
        if (remaining > 0) thread.join(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
    }
    val survivors = ownedLiveThreads()
    survivors.forEach(Thread::interrupt)
    val interruptDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(interruptGraceMillis)
    for (thread in survivors) {
        val remaining = interruptDeadline - System.nanoTime()
        if (remaining > 0) thread.join(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
    }
    return ownedLiveThreads()
}

/** c is G()'s ordinary registration bound; f additionally includes H()'s spectator-only range. */
internal fun readOrdinaryRegistrationCapacity(playerType: Class<*>): Int? = runCatching {
    val ordinary = playerType.getField("c")
    val total = playerType.getField("f")
    if (ordinary.type != Int::class.javaPrimitiveType || total.type != Int::class.javaPrimitiveType ||
        !Modifier.isStatic(ordinary.modifiers) || !Modifier.isStatic(total.modifiers)) return@runCatching null
    val capacity = ordinary.getInt(null)
    val allSlots = total.getInt(null)
    capacity.takeIf { it > 0 && allSlots >= it }
}.getOrNull()

/** Bridge the Boolean slot ledger without discarding API11's detailed native-operation result.
 * The policy invokes [add] synchronously on the game thread, inside its reservation lock. */
internal fun admitOfficial115AiSlot(
    admission: tserver.game.RegistrationAdmission?,
    add: () -> OperationResult,
): OperationResult {
    if (admission == null) return add()
    var result: OperationResult? = null
    admission.addExistingSlot {
        add().also { result = it } == OperationResult.Accepted
    }
    return result ?: OperationResult.Rejected(RejectReason.INVALID_STATE, operationRejectionDetail(
        OperationFailureCode.POLICY_DENIED, "admission",
        mapOf("operation" to "add-ai", "reason" to "slot-admission-unavailable", EXECUTION_NOT_STARTED to "true"),
    ))
}
