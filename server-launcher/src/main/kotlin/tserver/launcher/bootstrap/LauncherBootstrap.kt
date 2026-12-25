package tserver.launcher.bootstrap

import tserver.launcher.cluster.ClusterCoordinator
import tserver.launcher.cluster.RemoteConsoleRouter
import tserver.launcher.deployment.DeploymentCleanup
import tserver.launcher.deployment.DeploymentRuntime
import tserver.launcher.deployment.WorkerControl
import tserver.launcher.deployment.effectiveConfiguration
import tserver.launcher.deployment.workerConfiguration
import tserver.launcher.modsync.PreparedContent
import tserver.runtime.application.ApplicationCycle
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.application.HostState
import tserver.runtime.application.PendingRoomTransition
import tserver.runtime.application.RoomHost
import tserver.runtime.application.RoomHostApplicationBackend
import tserver.runtime.application.WorkerReplacementSubmission

import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.OperationResult.Accepted
import tserver.game.OperationResult.Rejected

import tserver.headless.official115.Official115Adapter
import tserver.api.application.OperationState
import tserver.api.application.ServerAction
import tserver.runtime.GameSession
import tserver.runtime.application.BackendExecution
import tserver.runtime.plugin.PluginCatalog
import kotlin.system.exitProcess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.net.NetworkInterface

internal fun runLauncher() {
    installLogMirror()
    configureNativeTemp()
    if (!System.getenv("TSERVER_PREPARED_CONTENT").isNullOrBlank() &&
        !PreparedContent.supports(System.getenv())) {
        System.err.println("Prepared content requires an independent direct server"); exitProcess(1)
    }
    System.getenv("TSERVER_COORDINATOR")?.let { exitProcess(ClusterCoordinator.run(java.nio.file.Path.of(it))) }
    if (System.getenv("TSERVER_ROOM_WORKER") == null) {
        try { ServerDirectory.resolve()?.let { BuiltinPlugins.provision(it, BuiltinPlugins.distributionDirectory()) } }
        catch (error: Exception) {
            System.err.println("[ERROR] 默认插件安装失败：${error.javaClass.simpleName}：${error.message}")
            exitProcess(1)
        }
    }
    System.getenv("TSERVER_DEPLOYMENT")?.takeIf { System.getenv("TSERVER_ROOM_WORKER") == null }?.let {
        exitProcess(DeploymentRuntime.run(java.nio.file.Path.of(it)))
    }
    // 先让引擎进程使用独立的真实工作目录，避免官方相对路径落入项目或玩家安装目录。
    EngineProcess.startIfConfigured()?.let { exitProcess(it) }
    exitProcess(runServer())
}

/** SQLite's loader cleans its temp directory; independent JVMs must not race on the same DLL files. */
private fun configureNativeTemp() {
    if (System.getProperty("org.sqlite.tmpdir") != null) return
    val root = ServerDirectory.resolve() ?: return
    val directory = root.resolve("cache/native").resolve("${ProcessHandle.current().pid()}-${java.util.UUID.randomUUID()}")
    java.nio.file.Files.createDirectories(directory)
    System.setProperty("org.sqlite.tmpdir",directory.toAbsolutePath().toString())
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
    val configuration = try { workerConfiguration(ServerConfiguration.load(serverDir), System.getenv())
    } catch (error: Exception) {
        System.err.println("服务器配置无效：${error.message}"); return 1
    }
    try { configuration.validateConnectionAdmissionBackend("OFFICIAL", deferredBackendSupported = true) }
    catch (error: IllegalArgumentException) { System.err.println("准入配置无效：" + error.message); return 1 }
    val workerControl = WorkerControl.fromEnvironment()
    val replacementChannel = EngineProcess.replacementChannel().takeIf { workerControl == null }
    val runOnce = System.getenv("TSERVER_ONCE") == "1"
    val stopRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    val recycle = if (configuration.autoOpen && replacementChannel != null &&
        System.getProperty("os.name") == "Linux") {
        try { IdleRecyclePolicy.load(System.getenv())?.let(::IdleWorkerRecycle) }
        catch (error: RuntimeException) { System.err.println(error.message); return 1 }
    } else null
    var localRegistration: tserver.runtime.room.LedgerRegistrationAdmission? = null
    println(effectiveConfiguration(configuration, serverDir, workerControl?.configuredCapacity ?: configuration.capacity))
    val sharedDir = System.getenv("TSERVER_SHARED_HOME")?.let(java.nio.file.Path::of) ?: serverDir
    // Web 配置独立于官方引擎配置；非法值在启动前明确失败，且不回显 token。
    val webConfiguration = try { WebConfiguration.load(if (System.getenv("TSERVER_ROOM_WORKER") != null) null else serverDir) } catch (error: Exception) {
        System.err.println("Web 配置无效：${error.message}"); return 1
    }
    // room.auto_open=false 只延后监听；游戏仍可由管理面或控制台开房，因此始终参与预检。
    // 该检查必须早于 ModSync 线程池、Web 宿主和原生存储等运行时组件创建。
    val modSyncRoot = if (serverDir != null && configuration.modSync.enabled) serverDir else null
    val portConflicts = findLauncherPortConflicts(
        game = LauncherPortUse(LauncherService.GAME, configuration.listenPort),
        web = if (webConfiguration.enabled) {
            LauncherPortUse(LauncherService.WEB, webConfiguration.port, webConfiguration.bindAddress)
        } else null,
        modSync = if (modSyncRoot != null && configuration.modSync.httpEnabled) {
            LauncherPortUse(
                LauncherService.MOD_SYNC,
                configuration.modSync.port,
                configuration.modSync.bindAddress,
            )
        } else null,
    )
    if (portConflicts.isNotEmpty()) {
        System.err.println(launcherPortConflictMessage(portConflicts))
        return 1
    }
    val commandPrefixes = System.getenv("TSERVER_COMMAND_PREFIXES")?.split(',')?.map { it.trim() }
        ?: listOf(".", "/")
    // TXJS relaymod 兼容服务：默认开启，只读暴露已加载 Mod；不暴露管理面 token。
    val modSync = if (modSyncRoot != null) {
        tserver.launcher.modsync.ModSyncService(
            configuration.modSync,
            configuration.listenPort,
            replacementChannel?.scratchDirectory?.resolve("mod-sync")
                ?: modSyncRoot.resolve("cache/mod-sync").resolve(java.util.UUID.randomUUID().toString()),
            preparedContent = configuration.preparedContent,
        )
    } else null
    var activeAdapter: Official115Adapter? = null
    var localAdmission: tserver.runtime.room.StandaloneAdmissionController? = null
    val lock = Any()
    lateinit var controls: HostConsoleCommands<tserver.runtime.room.ComposedGameRoom>
    // 插件目录只扫描一次：应用插件常驻，房间宿主只取 room 生命周期项，避免两套结论。
    val catalog = sharedDir?.let { root ->
        try {
            PluginCatalog.scan(
                root.resolve("plugins"),
                disabled = configuration.disabledPlugins,
                enabledMods = configuration.enabledMods,
            )
        } catch (error: Exception) {
            System.err.println("插件目录扫描失败：${error.javaClass.simpleName}：${error.message}")
            null
        }
    }
    val resolvedRoomSpec = try {
        val lobbyOnly = workerControl?.entry == true
        configuration.resolveRoomSpec(catalog ?: PluginCatalog.empty(),
            specId = workerControl?.specId ?: "default",
            type = if (lobbyOnly) tserver.room.StandardRoomTypes.ROOM else tserver.room.StandardRoomTypes.GAME,
            components = if (lobbyOnly) setOf(tserver.room.StandardRoomComponents.OFFICIAL_LOBBY) else emptySet(),
            builtinComponents = setOf(if (lobbyOnly) tserver.room.StandardRoomComponents.OFFICIAL_LOBBY
                else tserver.room.StandardRoomComponents.OFFICIAL_GAME),
            supportedTypes = if (lobbyOnly) setOf(tserver.room.StandardRoomTypes.ROOM)
                else setOf(tserver.room.StandardRoomTypes.GAME, tserver.room.StandardRoomTypes.ROOM),
        )
    } catch (error: Exception) {
        System.err.println("房间配置无效：${error.message}"); modSync?.close(); return 1
    }
    val nativeServices = try {
        tserver.runtime.io.PluginNativeServices(serverDir?.let {
            tserver.storage.jdbc.SqliteStorageBackend(it.resolve("data/storage"))
        })
    } catch (error: Exception) {
        System.err.println("原生存储初始化失败：${error.javaClass.simpleName}"); return 1
    }
    try { if (catalog != null) nativeServices.prepare(catalog) }
    catch (error: Exception) {
        nativeServices.finishClose()
        System.err.println("存储启动准备未完成，未启用插件：${error.javaClass.simpleName}"); return 1
    }
    // The SDK asks for a process recycle. The launcher owns admission pause and parent handoff,
    // so room policy code never manipulates sockets, threads, ports or process state directly.
    val retirement = replacementChannel?.let { WorkerRetirement(it::submit, nativeServices, stopRequested::get) }
    val hostId = java.util.UUID.randomUUID().toString()
    val localServer = workerControl?.ref?.server ?: tserver.room.ServerRef(tserver.room.ClusterId("local"), tserver.room.ServerId(hostId))
    val host = RoomHost {
        workerControl?.prepareNewRoomSession()
        lateinit var composed: tserver.runtime.room.ComposedGameRoom
        composed = tserver.runtime.room.ComposedGameRoom(localServer,
            { workerControl?.ref ?: tserver.room.RoomRef(localServer, tserver.room.RoomInstanceId(java.util.UUID.randomUUID().toString())) },
            if (workerControl?.entry == true) tserver.runtime.room.OfficialRoomMode.LOBBY else tserver.runtime.room.OfficialRoomMode.GAME,
            tserver.runtime.room.OfficialRoomFactory { roomRef, _ ->
                val adapter = Official115Adapter(EngineDirectory.resolve(), publicInfoQueryEnabled,
                    sharedDir?.resolve("maps"), configuration.officialMapsEnabled,
                    commandPrefixes, listenPort = configuration.listenPort,
                    modsDir = configuration.preparedContent?.modsRoot ?: sharedDir?.resolve("mods"), enabledMods = configuration.enabledMods,
                    allowedUnitActions = configuration.allowedUnitActions, serverOnlyActions = configuration.serverOnlyUnitActions,
                    spawnUnitTypes = configuration.allowedSpawnTypes, requestedCapacity = workerControl?.configuredCapacity ?: configuration.capacity,
                    serverNamespace = System.getenv("TSERVER_SERVER_NAMESPACE"))
                activeAdapter = adapter
                workerControl?.attachRegistrationCapacity(adapter::registrationCapacity)
                modSync?.let { sync -> adapter.setDirectModSync(object : tserver.headless.official115.Official115DirectModSyncHandler {
                    override fun handle(socket: java.net.Socket) = sync.serveDirect(socket)
                    override fun handleV2(socket: java.net.Socket) = sync.serveDirectV2(socket)
                    override fun handleV3(socket: java.net.Socket) = sync.serveDirectV3(socket)
                    override fun handleV4(socket: java.net.Socket) = sync.serveDirectV4(socket)
                }) }
                if (workerControl?.entry == true) { adapter.disableMatchStart(); adapter.setEntryChat(workerControl::entryInput) }
                val admissionRuntime = requireNotNull(composed.connectionAdmissionRuntime)
                workerControl?.attachConnectionAdmission(admissionRuntime, advanceRuntime = false)
                val ledger = workerControl?.ledger ?: tserver.runtime.room.RoomAdmissionLedger(
                    roomRef, tserver.room.CompatibilityKey("official-115", "local"),
                    tserver.room.RedirectEndpoint("127.0.0.1", configuration.listenPort), capacity = 0,
                    mode = tserver.room.AdmissionMode.OPEN, requiredContentRevision = configuration.preparedContent?.revision)
                modSync?.attachAdmission(ledger)
                val resumeAuthority = if (workerControl == null) tserver.runtime.room.SessionResumeAuthority(ledger) else null
                modSync?.attachResume(resumeAuthority?.let { authority -> object : tserver.launcher.modsync.ModSyncService.ResumeProvider {
                    override fun status(): tserver.launcher.modsync.ModSyncService.ResumeStatus {
                        val status = authority.status()
                        val current = composed.acceptsRegistration && activeAdapter === adapter
                        return tserver.launcher.modsync.ModSyncService.ResumeStatus(status.scope, authority.incarnation,
                            if (current) status.phase else "unavailable", current && status.available)
                    }
                    override fun issue(scope: String, admittedSyncToken: String): tserver.room.RoomResult<tserver.launcher.modsync.DirectModSyncProtocol.ResumeGrant> {
                        if (!composed.acceptsRegistration || activeAdapter !== adapter)
                            return tserver.room.RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
                        val result = when (val grant = authority.issue(scope, admittedSyncToken)) {
                            is tserver.room.RoomResult.Value -> tserver.room.RoomResult.Value(tserver.launcher.modsync.DirectModSyncProtocol.ResumeGrant(grant.value.incarnation, grant.value.secret))
                            is tserver.room.RoomResult.Rejected -> grant
                            tserver.room.RoomResult.Unknown -> tserver.room.RoomResult.Unknown
                        }
                        return if (composed.acceptsRegistration && activeAdapter === adapter) result
                            else tserver.room.RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
                    }
                    override fun check(scope: String, secret: String, attemptNonce: String): tserver.room.RoomResult<tserver.runtime.room.RoomAdmissionLedger.SyncLeaseSnapshot> {
                        if (!composed.acceptsRegistration || activeAdapter !== adapter)
                            return tserver.room.RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
                        return authority.checkResume(scope, secret, attemptNonce)
                    }
                } })
                val registration = tserver.runtime.room.LedgerRegistrationAdmission(ledger, admissionRuntime,
                    authentication = workerControl?.authentication, resumeAuthority = resumeAuthority)
                if (recycle != null) localRegistration = registration
                adapter.setRegistrationAdmission(object : tserver.game.DeferredRegistrationAdmission {
                    override fun enqueue(attempt: tserver.game.RegistrationAttempt): tserver.game.DeferredRegistrationTicket {
                        val ticket = registration.enqueue(attempt)
                        return object : tserver.game.DeferredRegistrationTicket {
                            override fun poll(): tserver.game.DeferredRegistrationDecision =
                                if (composed.acceptsRegistration) ticket.poll()
                                else tserver.game.DeferredRegistrationDecision.Deny("Room is not ready")
                            override fun validateAllow(): Boolean = composed.acceptsRegistration && ticket.validateAllow()
                            override fun cancel() = ticket.cancel()
                        }
                    }
                    override fun beforeRegister(connection: tserver.room.ConnectionId, query: String?): String? =
                        if (!composed.acceptsRegistration) "Room is not ready" else registration.beforeRegister(connection, query)
                    override fun beforeRegisterExisting(connection: tserver.room.ConnectionId, query: String?, existingSlot: Int?): String? =
                        if (!composed.acceptsRegistration) "Room is not ready" else registration.beforeRegisterExisting(connection, query, existingSlot)
                    override fun registered(connection: tserver.room.ConnectionId): Boolean =
                        composed.acceptsRegistration && registration.registered(connection)
                    override fun registeredSlot(connection: tserver.room.ConnectionId, slot: Int?): Boolean =
                        composed.acceptsRegistration && registration.registeredSlot(connection, slot)
                    override fun authenticatedAccount(connection: tserver.room.ConnectionId) = registration.authenticatedAccount(connection)
                    override fun closed(connection: tserver.room.ConnectionId) { registration.closed(connection) }
                    override fun addExistingSlot(action: () -> Boolean): Boolean = registration.addExistingSlot(action)
                })
                adapter.setChecksumAdmission(object : tserver.headless.official115.Official115ChecksumAdmissionPolicy {
                    override fun allows(connection: Any, name: String?, ip: String?): Boolean =
                        modSync?.allowsChecksumMismatch(connection, name, ip) == true

                    override fun connectionClosed(connection: Any) {
                        modSync?.connectionClosed(connection)
                    }
                })
                val session = GameSession(adapter.ports(), hostPolicy = configuration.hostPolicy.createPolicy(),
                        policyRuntime = composed.roomPolicyRuntime,
                        outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION,
                        allowControllerReturn = configuration.allowControllerReturn,
                        startGuard = { start ->
                            val guarded = { modSync?.guardStart(start) ?: start() }
                            workerControl?.guardStart(guarded) ?: localAdmission?.guardStart(guarded) ?: guarded()
                        }, syncPendingProvider = { ledger.syncPendingCount() })
                if (workerControl == null) localAdmission = tserver.runtime.room.StandaloneAdmissionController(
                    ledger, session, adapter::registrationCapacity, { composed.acceptsRegistration },
                    resumeAuthority = resumeAuthority, configuredCapacity = configuration.capacity)
                HostedGameRoom(
                    session = session,
                    connectionAdmission = admissionRuntime,
                    serverDir = serverDir,
                    applicationCatalog = catalog,
                    debugPolicy = tserver.runtime.command.DebugCommandPolicy(configuration.debugAllowRoomController),
                    disabledPlugins = configuration.disabledPlugins,
                    setReturnAnnouncementsManaged = adapter::setReturnAnnouncementsManaged,
                    onOpened = { printConnectionMethods(configuration.listenPort) },
                    configureCommands = { controls.install(it.registry) },
                    nativeServices = nativeServices,
                    autoReturnPolicy = configuration.autoReturnPolicy,
                    roomRef = composed.roomInstanceRef,
                    policyRuntime = composed.roomPolicyRuntime,
                    workerReplacement = retirement?.takeIf { !runOnce }?.afterMatch(session, registration),
                )
            },
            tserver.runtime.room.ComposedRoomPlugins(
                serverDir?.resolve("plugins") ?: java.nio.file.Path.of("."), catalog ?: PluginCatalog.empty(), resolvedRoomSpec.requiredPlugins,
                nativeServices = nativeServices,
                policySelection = configuration.policySelection,
                connectionAdmissionSelection = configuration.connectionAdmissionSelection,
                resolvedSpec = resolvedRoomSpec,
            ),
            deferredRegistrationSupported = true,
        )
        composed
    }
    var publishedSyncScope: String? = null
    var publishedUnitsChecksum: Long? = null
    fun publishModSync() {
        val adapter = activeAdapter
        val report = host.room?.hosted?.session?.report()
        val exports = adapter?.modExports()
        val active = host.state == HostState.OPEN && report != null && exports != null
        val scope = if (active) "${report.sessionId.value}:${report.generation.value}" else null
        if (scope != publishedSyncScope) {
            publishedSyncScope = scope
            publishedUnitsChecksum = null
        }
        if (active && publishedUnitsChecksum == null) {
            publishedUnitsChecksum = adapter.unitsChecksum()?.toLong()
        }
        // Capacity and publication belong to the shared worker/standalone admission controller.
        modSync?.observe(
            scope = scope,
            lobby = active && adapter.acceptsPreJoinModSync(),
            sources = exports?.map { tserver.launcher.modsync.SyncSource(it.name, it.directory, it::verify) },
            hostUnitsChecksum = publishedUnitsChecksum,
        )
    }
    // 应用后端与操作队列都只在当前编排线程使用；HTTP 只投递，不等待房间锁。
    val backend = RoomHostApplicationBackend(hostId, host)
    val web = WebApplicationRuntime(webConfiguration, backend,
        sharedDir?.resolve("plugins")?.takeIf { workerControl == null }, catalog?.takeIf { workerControl == null }, nativeServices = nativeServices)
    val currentScope = java.util.concurrent.atomic.AtomicReference<tserver.runtime.command.CommandScope?>()
    fun updateScope() {
        if (retirement?.committed == true) {
            currentScope.set(null)
            return
        }
        val report = host.room?.hosted?.session?.report()
        // 控制台使用宿主作用域；即便关房后暂时没有会话，也能淘汰旧输入。
        currentScope.set(tserver.runtime.command.CommandScope(
            tserver.game.SessionId("$hostId:${host.revision}:${report?.sessionId?.value.orEmpty()}"),
            report?.generation ?: MatchGeneration(0)))
    }
    val restartServer: (() -> OperationResult)? = retirement?.let { worker ->
        {
            when (worker.manually("console-${java.util.UUID.randomUUID()}")) {
                WorkerReplacementSubmission.ACCEPTED -> Accepted
                WorkerReplacementSubmission.BUSY -> Rejected(tserver.game.RejectReason.INVALID_STATE)
                WorkerReplacementSubmission.UNAVAILABLE, WorkerReplacementSubmission.UNKNOWN ->
                    Rejected(tserver.game.RejectReason.INVALID_CONFIGURATION)
            }
        }
    }
    controls = HostConsoleCommands(host, restartServer,
        pluginHealth = { catalog?.diagnostics?.snapshot().orEmpty() },
        roomRecommendations = { roomRecommendationReport(catalog ?: PluginCatalog.empty()) },
        roomDiagnostics = { web.publishedView.roomDiagnostics() },
        roomConfiguration = { host.room?.configurationReport() ?:
            "RoomSpec ${resolvedRoomSpec.specId} desired=${resolvedRoomSpec.desiredRevision} applied=none state=ROOM_CLOSED digest=${resolvedRoomSpec.effectiveDigest}" },
    ) { currentScope.get() }
    val consoleRouter = RemoteConsoleRouter(controls, { currentScope.get() }) {
        if (host.state != HostState.OPEN) null else {
            val room = requireNotNull(host.room?.hosted)
            val report = room.session.report()
            room.commands.dispatcher to tserver.runtime.command.CommandScope(report.sessionId, report.generation)
        }
    }
    val console = ConsoleCommandInput(System.`in`.reader(Charsets.UTF_8), { currentScope.get() })
    // 退出/Hook：先关 HTTP 并撤销插件与队列，再回收房间；Hook 只记录，不改变退出码。
    val shutdownComplete = CountDownLatch(1)
    val shutdown = Thread({
        stopRequested.set(true)
        shutdownComplete.await(12, TimeUnit.SECONDS)
    }, "tserver-shutdown")
    Runtime.getRuntime().addShutdownHook(shutdown)
    var exitCode = 0
    var runtimeFailure: Throwable? = null
    try {
        workerControl?.start()
        // Web 必须先于引擎初始化：房间失败或未自动开房时管理面仍然可用。
        val address = try {
            val available = catalog?.descriptors.orEmpty().map { it.id }.toSet()
            check((configuration.requiredPlugins - available).isEmpty()) {
                "必要插件缺失、被禁用或描述无效：" + (configuration.requiredPlugins - available).sorted().joinToString(",")
            }
            web.start().also {
                val requiredApplications = configuration.requiredPlugins.filter { id -> workerControl == null &&
                    catalog?.forLifecycle(tserver.runtime.plugin.PluginLifecycle.APPLICATION)?.any { it.id == id } == true
                }.toSet()
                catalog?.diagnostics?.requireEnabled(requiredApplications, web.enabledApplicationPluginIds())
            }
        } catch (error: Exception) {
            backend.recordStartupFailure("管理面启动失败")
            System.err.println("Web 启动失败：${error.message}")
            return 1
        }
        if (address != null) {
            println("管理面：http://${address.hostString}:${address.port}（需要管理员 token，不回显）")
        }
        try {
            modSync?.start()?.let {
                println("[ModSync] 默认开启：${modSync.endpoint()}，room=${modSync.roomKey()}，列表=${modSync.endpoint()}/servers")
            }
            if (modSync != null) println("[ModSync] Direct v1/v2/v3/v4 已启用：游戏 TCP ${configuration.listenPort}，独立短连接；内容预约及独立会话恢复按清单能力协商")
        } catch (error: Exception) {
            System.err.println("ModSync 启动失败：${error.message}")
            return 1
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
            synchronized(lock) { updateScope(); web.publish(); publishModSync() }
        } else {
            println("未自动开房（room.auto_open=false）；可通过管理面或控制台显式开房。")
        }
        if (!runOnce) {
            console.start()
            println("控制台：help 查看当前命令；room help 查看房间命令（无需前缀，兼容 . 和 /）。")
            val cycle = ApplicationCycle(
                updateScope = { updateScope(); publishModSync() },
                drainOperations = {
                    try {
                        web.drainOperations(8)
                    } catch (error: Exception) {
                        java.util.logging.Logger.getLogger("tserver.launcher")
                            .log(java.util.logging.Level.WARNING, "应用操作执行失败，保留管理面", error)
                    }
                },
                acceptInput = {
                    repeat(8) {
                        val line = console.poll() ?: return@repeat
                        consoleRouter.submit(line.text, line.scope, tserver.runtime.command.CommandReply { println("[命令] ${it.text}") })
                    }
                    // Authenticated remote commands use the exact same owner-boundary route as stdin.
                    // Submitting does not execute a plugin; the existing dispatchers retain their guards.
                    workerControl?.drainCommands { command, receipt ->
                        if (command.target != workerControl.ref || command.scope != currentScope.get())
                            receipt.reject(tserver.room.RoomFailure.STALE_ROOM)
                        else receipt.dispatchStatus(consoleRouter.submit(command.text, command.scope, receipt.reply))
                    }
                },
                drainControls = { controls.dispatcher.drain(1) },
                advanceRuntimeLifecycle = { if (retirement?.committed != true) host.pollClose() },
                drainIoCallbacks = { if (retirement?.committed != true) nativeServices.drain() },
                stepRoom = roomStep@{
                    if (retirement?.committed == true || stopRequested.get()) return@roomStep
                    if (host.state == HostState.OPEN) {
                        val room = requireNotNull(host.room)
                        try {
                            room.step()
                            if (retirement?.committed == true) return@roomStep
                            when (room.consumeRoomTransition()) {
                                PendingRoomTransition.CLOSE -> {
                                    val result = host.close()
                                    when (host.state) {
                                        HostState.CLOSING -> println("结束策略：旧房关闭中。")
                                        HostState.CLOSED -> if (result == OperationResult.Accepted) {
                                            println("结束策略：旧房已关闭，服务器保持无房间状态。")
                                        } else {
                                            println("结束策略：关闭房间失败（${result.toChinese()}）。")
                                        }
                                        else -> println("结束策略：关闭房间失败（${result.toChinese()}）。")
                                    }
                                }
                                PendingRoomTransition.RESTART -> {
                                    val result = host.restart()
                                    when (host.state) {
                                        HostState.CLOSING -> println("结束策略：旧房关闭中，确认释放后自动重开。")
                                        HostState.OPEN -> if (result == OperationResult.Accepted) {
                                            println("结束策略：旧房已关闭，新房已自动开放。")
                                        } else {
                                            println("结束策略：房间重开失败（${result.toChinese()}）。")
                                        }
                                        else -> println("结束策略：房间重开失败（${result.toChinese()}）。")
                                    }
                                }
                                null -> Unit
                            }
                            updateScope()
                        } catch (error: Exception) {
                            if (error is InterruptedException) Thread.currentThread().interrupt()
                            java.util.logging.Logger.getLogger("tserver.launcher")
                                .log(java.util.logging.Level.SEVERE, "房间循环失败，停止当前房间并保留控制台", error)
                            if (retirement?.committed == true) return@roomStep
                            println("房间故障清理：${host.close().toChinese()}；控制台仍可使用 host status、room close、room open、shutdown。")
                            updateScope()
                        }
                    }
                },
                publish = publish@{
                    if (retirement?.committed == true) return@publish
                    try {
                        web.publish()
                        publishModSync()
                    } catch (error: Exception) {
                        java.util.logging.Logger.getLogger("tserver.launcher")
                            .log(java.util.logging.Level.WARNING, "应用状态发布失败", error)
                    } finally {
                        updateScope()
                        // Publish once per completed owner cycle, not on every scope refresh boundary.
                        workerControl?.publishManagement(currentScope.get(), host.state.name,
                            roomDiagnosticsJson(web.publishedView.roomDiagnostics()))
                    }
                },
            )
            val idle = CountDownLatch(1)
            while (host.state != HostState.STOPPED) {
                if (stopRequested.get()) break
                synchronized(lock) { cycle.step() }
                if (retirement?.committed == true || stopRequested.get()) break
                try { workerControl?.step(host.room?.hosted?.session, host.room?.admissionOpen() == true) { stopRequested.set(true) } }
                catch (error: Exception) { workerControl?.sampleFailure(error) }
                if (workerControl == null) localAdmission?.step()
                host.room?.stepConnectionAdmission()
                activeAdapter?.pollDeferredRegistrations()
                if (recycle != null) {
                    val registration = localRegistration
                    val generation = localAdmission?.emptyLobbyGeneration
                    val epoch = if (host.state == HostState.OPEN && generation != null) registration?.quietEpoch() else null
                    val scope = if (epoch != null) Triple(registration, generation, epoch) else null
                    recycle.step(scope, ready = { epoch != null && registration?.quietEpoch() == epoch && nativeServices.runtime.stats().outstanding == 0 },
                        pause = { epoch != null && registration?.pauseIfQuiet(epoch) == true },
                        resume = { registration?.resumeAdmission() }, restart = {
                            retirement?.afterIdleReview("idle-${java.util.UUID.randomUUID()}")
                            retirement?.committed == true
                        })
                }
                if (retirement?.committed == true) break
                idle.await(100, TimeUnit.MILLISECONDS)
            }
        }
    } catch (error: Throwable) {
        runtimeFailure = error
        throw error
    } finally {
        try {
            val cleanup = DeploymentCleanup()
            cleanup.release { localAdmission?.close() }
            cleanup.release { workerControl?.close() }
            cleanup.release { console.close() }
            cleanup.release { controls.close() }
            cleanup.release { backend.markStopping() }
            var webClosed = false
            cleanup.release { webClosed = closeWeb(web) }
            cleanup.release { modSync?.close() }
            var roomResult: OperationResult? = null
            cleanup.release { roomResult = synchronized(lock) { host.shutdown() } }
            cleanup.release { nativeServices.close() }
            // Physical waiting stays outside the application lock and gates the second close.
            var nativeClosed = false
            cleanup.release { nativeClosed = nativeServices.finishClose() }
            if (nativeClosed) {
                cleanup.release { webClosed = closeWeb(web) }
                cleanup.release { roomResult = synchronized(lock) { host.shutdown() } }
            }
            roomResult?.let { println("服务器清理：${it.toChinese()}") }
            println(if (nativeClosed) "原生后台与存储清理：已确认"
                else "原生后台与存储清理：未确认，未提前释放仍在使用的资源")
            if (!webClosed || roomResult != Accepted || !nativeClosed) exitCode = 1
            try {
                cleanup.finish(runtimeFailure)
            } catch (error: Exception) {
                if (runtimeFailure != null) throw error
                java.util.logging.Logger.getLogger("tserver.launcher")
                    .log(java.util.logging.Level.SEVERE, "服务器清理失败", error)
                exitCode = 1
            }
        } finally {
            shutdownComplete.countDown()
            try { Runtime.getRuntime().removeShutdownHook(shutdown) } catch (_: IllegalStateException) { }
        }
    }
    return if (retirement?.uncertain == true) 1 else exitCode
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

private fun OperationResult.toChinese(): String = when (this) {
    Accepted -> "成功"
    is Rejected -> "拒绝（${tserver.runtime.operationRejectionText(this)}）"
}

private fun tserver.game.RejectReason.toChinese(): String = when (this) {
    tserver.game.RejectReason.UNSUPPORTED -> "暂不支持"
    tserver.game.RejectReason.INVALID_STATE -> "操作条件不满足，服务端未提供细化原因"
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
