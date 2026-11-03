package tserver.launcher

import tserver.runtime.plugin.requiresCompositionHost

import tserver.runtime.application.ApplicationCycle
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.application.HostState
import tserver.runtime.application.PendingRoomTransition
import tserver.runtime.application.RoomHost
import tserver.runtime.application.RoomHostApplicationBackend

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

fun main() {
    installLogMirror()
    configureNativeTemp()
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
    val configuration = try { ServerConfiguration.load(serverDir).let { loaded ->
        System.getenv("TSERVER_ROOM_PORT")?.let { port -> loaded.copy(listenPort = port.toInt(), autoOpen = true,
            modSync = loaded.modSync.copy(httpEnabled = false), hostPolicy = if (System.getenv("TSERVER_ROOM_WORKER")?.contains("ENTRY") == true)
                tserver.runtime.RoomHostPolicyMode.NONE else loaded.hostPolicy) } ?: loaded
    } } catch (error: Exception) {
        System.err.println("服务器配置无效：${error.message}"); return 1
    }
    val workerControl = WorkerControl.fromEnvironment()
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
            modSyncRoot.resolve("cache/mod-sync").resolve(java.util.UUID.randomUUID().toString()),
        )
    } else null
    var activeAdapter: Official115Adapter? = null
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
    val hostId = java.util.UUID.randomUUID().toString()
    val localServer = workerControl?.ref?.server ?: tserver.room.ServerRef(tserver.room.ClusterId("local"), tserver.room.ServerId(hostId))
    val admissionLedger = java.util.concurrent.atomic.AtomicReference(workerControl?.ledger)
    var localAdmissionSession: String? = null
    var admissionCapacitySession: String? = null
    val localAdmissionPublication = LocalAdmissionPublication()
    val compositionRequired = catalog?.forLifecycle(tserver.runtime.plugin.PluginLifecycle.ROOM).orEmpty()
        .filter { it.requiresCompositionHost() && it.id in configuration.requiredPlugins }.mapTo(linkedSetOf()) { it.id }
    val host = RoomHost {
        lateinit var composed: tserver.runtime.room.ComposedGameRoom
        composed = tserver.runtime.room.ComposedGameRoom(localServer,
            { workerControl?.ref ?: tserver.room.RoomRef(localServer, tserver.room.RoomInstanceId(java.util.UUID.randomUUID().toString())) },
            if (workerControl?.entry == true) tserver.runtime.room.OfficialRoomMode.LOBBY else tserver.runtime.room.OfficialRoomMode.GAME,
            tserver.runtime.room.OfficialRoomFactory { _, _ ->
                val adapter = Official115Adapter(EngineDirectory.resolve(), publicInfoQueryEnabled,
                    sharedDir?.resolve("maps"), configuration.officialMapsEnabled,
                    commandPrefixes, listenPort = configuration.listenPort,
                    modsDir = sharedDir?.resolve("mods"), enabledMods = configuration.enabledMods,
                    allowedUnitActions = configuration.allowedUnitActions, serverOnlyActions = configuration.serverOnlyUnitActions,
                    spawnUnitTypes = configuration.allowedSpawnTypes)
                activeAdapter = adapter
                modSync?.let { sync -> adapter.setDirectModSync(object : tserver.headless.official115.Official115DirectModSyncHandler {
                    override fun handle(socket: java.net.Socket) = sync.serveDirect(socket)
                    override fun handleV2(socket: java.net.Socket) = sync.serveDirectV2(socket)
                }) }
                if (workerControl?.entry == true) { adapter.disableMatchStart(); adapter.setEntryChat(workerControl::entryInput) }
                adapter.setRegistrationAdmission(object : tserver.game.RegistrationAdmission {
                    private fun policy() = admissionLedger.get()?.let { tserver.runtime.room.LedgerRegistrationAdmission(it) }
                    override fun beforeRegister(connection: tserver.room.ConnectionId, query: String?): String? {
                        if (!composed.acceptsRegistration) return "Room is not ready"
                        val policy = policy()
                        return policy?.beforeRegister(connection, query) ?: if (policy == null && modSync != null) "Admission is preparing" else null
                    }
                    override fun registered(connection: tserver.room.ConnectionId): Boolean = composed.acceptsRegistration &&
                        (policy()?.registered(connection) ?: (modSync == null))
                    override fun closed(connection: tserver.room.ConnectionId) { policy()?.closed(connection) }
                    override fun addExistingSlot(action: () -> Boolean) = policy()?.addExistingSlot(action) ?: if (modSync == null) action() else false
                })
                adapter.setChecksumAdmission(object : tserver.headless.official115.Official115ChecksumAdmissionPolicy {
                    override fun allows(connection: Any, name: String?, ip: String?): Boolean =
                        modSync?.allowsChecksumMismatch(connection, name, ip) == true

                    override fun connectionClosed(connection: Any) {
                        modSync?.connectionClosed(connection)
                    }
                })
                HostedGameRoom(
                    session = GameSession(adapter.ports(), hostPolicy = configuration.hostPolicy.createPolicy(),
                        outcomePolicy = tserver.runtime.MatchOutcomePolicy.STANDARD_ELIMINATION,
                        allowControllerReturn = configuration.allowControllerReturn,
                        startGuard = { start ->
                            val guarded = { modSync?.guardStart(start) ?: start() }
                            workerControl?.guardStart(guarded) ?: guarded()
                        }, syncPendingProvider = { admissionLedger.get()?.syncPendingCount() ?: 0 }),
                    serverDir = serverDir,
                    applicationCatalog = catalog,
                    debugPolicy = tserver.runtime.command.DebugCommandPolicy(configuration.debugAllowRoomController),
                    disabledPlugins = configuration.disabledPlugins,
                    setReturnAnnouncementsManaged = adapter::setReturnAnnouncementsManaged,
                    onOpened = { printConnectionMethods(configuration.listenPort) },
                    configureCommands = { controls.install(it.registry) },
                    requiredPlugins = configuration.requiredPlugins.filter { id ->
                        catalog?.forLifecycle(tserver.runtime.plugin.PluginLifecycle.ROOM)?.any { it.id == id && !it.requiresCompositionHost() } == true
                    }.toSet(),
                    nativeServices = nativeServices,
                    autoReturnPolicy = configuration.autoReturnPolicy,
                    compositionManagedPlugins = true,
                )
            },
            if (catalog != null) tserver.runtime.room.ComposedRoomPlugins(sharedDir.resolve("plugins"), catalog, compositionRequired) else null,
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
        if (active && admissionCapacitySession != report.sessionId.value) {
            admissionLedger.get()?.limitToPhysical(adapter.admissionCapacity() ?: return)
            admissionCapacitySession = report.sessionId.value
        }
        if (modSync != null) {
            if (workerControl == null) {
                if (active && localAdmissionSession != report.sessionId.value) {
                    val capacity = adapter.admissionCapacity() ?: return
                    require(capacity in 1..1024)
                    admissionLedger.getAndSet(tserver.runtime.room.RoomAdmissionLedger(
                        tserver.room.RoomRef(localServer, tserver.room.RoomInstanceId(report.sessionId.value)),
                        tserver.room.CompatibilityKey("176", report.sessionId.value),
                        tserver.room.RedirectEndpoint("127.0.0.1", configuration.listenPort), capacity,
                        mode = tserver.room.AdmissionMode.OPEN,
                    ))?.close()
                    localAdmissionSession = report.sessionId.value
                }
                val ledger = admissionLedger.get()
                val revision = ledger?.existingOccupancyRevision()
                val ai = if (active) host.room?.hosted?.session?.snapshot()?.players?.count { it.ai == true } ?: 0 else 0
                if (ledger != null && revision != null) localAdmissionPublication.publish(ledger,
                    report?.phase.takeIf { active }, active && adapter.acceptsPreJoinModSync(), ai, revision)
                if (!active) ledger?.publishSyncScope(null)
            }
            modSync.attachAdmission(admissionLedger.get())
        }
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
        val report = host.room?.hosted?.session?.report()
        // 控制台使用宿主作用域；即便关房后暂时没有会话，也能淘汰旧输入。
        currentScope.set(tserver.runtime.command.CommandScope(
            tserver.game.SessionId("$hostId:${host.revision}:${report?.sessionId?.value.orEmpty()}"),
            report?.generation ?: MatchGeneration(0)))
    }
    var restartRequested = false
    val restartServer: (() -> OperationResult)? = if (EngineProcess.isSupervisedWorker()) {
        { host.shutdown().also { if (it == Accepted || host.state == HostState.CLOSING) restartRequested = true } }
    } else null
    controls = HostConsoleCommands(host, restartServer, pluginHealth = { catalog?.diagnostics?.snapshot().orEmpty() }) { currentScope.get() }
    val console = ConsoleCommandInput(System.`in`.reader(Charsets.UTF_8), { currentScope.get() })
    // 退出/Hook：先关 HTTP 并撤销插件与队列，再回收房间；Hook 只记录，不改变退出码。
    val stopRequested = java.util.concurrent.atomic.AtomicBoolean(false)
    val shutdownComplete = CountDownLatch(1)
    val shutdown = Thread({
        stopRequested.set(true)
        shutdownComplete.await(12, TimeUnit.SECONDS)
    }, "tserver-shutdown")
    Runtime.getRuntime().addShutdownHook(shutdown)
    var exitCode = 0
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
            if (modSync != null) println("[ModSync] Direct v1/v2 已启用：游戏 TCP ${configuration.listenPort}，TXJSMD1/TXJSMD2 独立短连接（v2 支持真实槽位预约）")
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
        if (System.getenv("TSERVER_ONCE") != "1") {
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
                            val room = requireNotNull(host.room?.hosted)
                            val report = room.session.report()
                            room.commands.dispatcher.submit(text, tserver.runtime.command.CommandInvocation(
                                tserver.runtime.command.CommandSource.Console,
                                tserver.runtime.command.CommandScope(report.sessionId, report.generation), reply))
                        }
                    }
                },
                drainControls = { controls.dispatcher.drain(1) },
                advanceRuntimeLifecycle = { host.pollClose() },
                drainIoCallbacks = { nativeServices.drain() },
                stepRoom = {
                    if (host.state == HostState.OPEN) {
                        val room = requireNotNull(host.room)
                        try {
                            room.step()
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
                            println("房间故障清理：${host.close().toChinese()}；控制台仍可使用 host status、room close、room open、shutdown。")
                            updateScope()
                        }
                    }
                },
                publish = {
                    try {
                        web.publish()
                        publishModSync()
                    } catch (error: Exception) {
                        java.util.logging.Logger.getLogger("tserver.launcher")
                            .log(java.util.logging.Level.WARNING, "应用状态发布失败", error)
                    }
                },
            )
            val idle = CountDownLatch(1)
            while (host.state != HostState.STOPPED) {
                if (stopRequested.get()) break
                synchronized(lock) { cycle.step() }
                try { workerControl?.step(host.room?.hosted?.session, host.room?.admissionOpen() == true) { stopRequested.set(true) } }
                catch (error: Exception) { workerControl?.sampleFailure(error) }
                idle.await(100, TimeUnit.MILLISECONDS)
            }
        }
    } finally {
        workerControl?.close()
        console.close()
        controls.close()
        backend.markStopping()
        var webClosed = closeWeb(web)
        try { modSync?.close() } catch (error: Exception) {
            System.err.println("ModSync 清理失败：${error.message}")
            exitCode = 1
        }
        var cleanup = synchronized(lock) { host.shutdown() }
        nativeServices.close()
        // 物理等待只发生在应用锁外；不能因 ticket 超时就提前关连接或卸载类。
        val nativeClosed = nativeServices.finishClose()
        if (nativeClosed) {
            webClosed = closeWeb(web)
            cleanup = synchronized(lock) { host.shutdown() }
        }
        println("服务器清理：${cleanup.toChinese()}")
        println(if (nativeClosed) "原生后台与存储清理：已确认"
            else "原生后台与存储清理：未确认，未提前释放仍在使用的资源")
        // 组件清理失败必须反映到退出码，不能被后续成功覆盖。
        if (!webClosed) exitCode = 1
        if (cleanup is Rejected) exitCode = 1
        if (!nativeClosed) exitCode = 1
        shutdownComplete.countDown()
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

private fun OperationResult.toChinese(): String = when (this) {
    Accepted -> "成功"
    is Rejected -> "拒绝（${reason.toChinese()}）"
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
