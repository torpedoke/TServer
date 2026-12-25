package tserver.launcher.deployment

import tserver.launcher.bootstrap.EngineDirectory
import tserver.launcher.bootstrap.ServerConfiguration
import tserver.launcher.bootstrap.ServerDirectory
import tserver.launcher.bootstrap.WebApplicationRuntime
import tserver.launcher.bootstrap.WebConfiguration
import tserver.launcher.bootstrap.roomDiagnosticsJson
import tserver.launcher.bootstrap.roomRecommendationReport
import tserver.launcher.cluster.AdmissionArchive
import tserver.launcher.cluster.ControlFingerprint
import tserver.launcher.cluster.CoordinatorAgent
import tserver.launcher.cluster.DurableControlStore
import tserver.launcher.cluster.DurableRemoteCommandJournal
import tserver.launcher.cluster.RemoteCommandForwarder
import tserver.launcher.cluster.RemoteRoomCommands
import tserver.launcher.cluster.RemoteRoomManagement
import tserver.launcher.cluster.RoomControlClient
import tserver.launcher.cluster.RoomControlServer
import tserver.launcher.cluster.RoomWire
import tserver.launcher.cluster.SqliteTransferJournal
import tserver.launcher.cluster.TimedRoomReport
import tserver.launcher.cluster.WorkerSnapshotConsumption
import tserver.launcher.cluster.aggregateRoomDiagnostics
import tserver.launcher.cluster.str
import tserver.launcher.entry.AuthenticatedEntryTransfer
import tserver.launcher.entry.AuthenticatedRouteTarget
import tserver.launcher.entry.DeploymentEntryRouting
import tserver.launcher.entry.ENTRY_FLOW_COMPONENT
import tserver.launcher.entry.PoolAvailability
import tserver.launcher.entry.ProtocolEntryBackend
import tserver.launcher.entry.entryRoomConfigurationState
import tserver.launcher.entry.resolveProtocolRoomSpec
import tserver.launcher.entry.writeEntryFlowDeploymentDefaults
import com.google.gson.*
import tserver.room.*
import tserver.runtime.room.*
import tserver.runtime.room.entry.*
import tserver.headless.official115.Official115RuntimeHome
import java.io.File
import java.net.*
import java.nio.file.*
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import tserver.api.application.*
import tserver.api.room.*
import tserver.runtime.room.entry.EntryAuthenticationSessions
import tserver.runtime.application.*
import tserver.runtime.plugin.PluginCatalog

/** Persistent application process; each official engine has its own JVM, CWD, token and control port. */
internal class DeploymentRuntime(private val config: DeploymentConfiguration, private val root: Path) : AutoCloseable {
    private val serverNamespace = deploymentServerNamespace(root)
    private val modSyncPorts = deploymentModSyncPorts(config.rooms, config.port)
    private inner class Worker(val template: DeployedRoom, val slot: Int) : AutoCloseable {
        val ref = RoomRef(config.server, RoomInstanceId(UUID.randomUUID().toString()))
        val specId = "${template.id}-$slot"
        val authenticationTarget: AuthenticatedRouteTarget = object : AuthenticatedRouteTarget {
            override val room: RoomRef get() = ref
            override val endpoint: RedirectEndpoint get() = RedirectEndpoint(config.publicHost, port)
            override fun available(): Boolean = workers.values.any { it === this@Worker } && descriptor(System.nanoTime()) != null
            override fun request(operation: String, body: JsonObject): CompletableFuture<JsonObject> =
                rpc.call(operation, target().apply { body.entrySet().forEach { add(it.key, it.value) } })
        }
        val management = RemoteRoomManagement(ref, specId)
        val port = template.port + slot
        val token = UUID.randomUUID().toString() + UUID.randomUUID().toString()
        val controlPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val data = root.resolve("rooms").resolve(specId)
        val home = data.resolve("runs").resolve(ref.instance.value)
        val rpc = RoomControlClient(URI("http://127.0.0.1:$controlPort"), token)
        var process: Process? = null
        var poll: CompletableFuture<JsonObject>? = null
        var observed: JsonObject? = null
        var sampled = 0L
        var pollAt = 0L
        val state = RoomStateStore(ref, RoomSpecId(specId), template.role)
        var lastQuality: RoomSampleQuality? = null
        var idleSince = System.nanoTime()
        var stop: CompletableFuture<JsonObject>? = null
        var stopAt = 0L
        var protocol: ProtocolEntryBackend? = null
        var entryHost: tserver.runtime.plugin.RoomCompositionPluginHost? = null
        var entrySpec: ResolvedRoomSpec? = null
        var entryAppliedRevision: Long? = null
        var entryDiagnostics: RoomDiagnosticsSnapshot? = null
        var entryPoolDemand: EntryPoolDemand? = null
        private fun publishEntryDiagnostics(source: tserver.runtime.plugin.RoomCompositionPluginHost? = entryHost,
            configurationState: String? = null) {
            if (source == null) return // Keep the last immutable terminal publication after resources are released.
            entryDiagnostics = source.diagnostics(entrySpec?.let { resolved ->
                RoomConfigurationDiagnostic(resolved.specId, resolved.desiredRevision, entryAppliedRevision,
                    resolved.effectiveDigest, configurationState ?: entryRoomConfigurationState(stopAt != 0L, hasEntryResources,
                        source.isClosePending, source.lastFailure, source.room?.state))
            })
        }
        var entryBuilder: RoomCompositionBuilder? = null
        val hasEntryResources: Boolean get() = entryHost != null || entryBuilder != null
        private fun closeEntry() {
            val host = entryHost
            var cleanupPending = false
            try {
                host?.close()
                if (host == null || host.isCloseConfirmed) {
                    publishEntryDiagnostics(host, "CLOSED")
                    entryBuilder?.close()
                    entryBuilder = null
                    entryHost = null
                    protocol = null
                    entryPoolDemand = null
                }
            } catch (error: Exception) {
                cleanupPending = true
                if (error is InterruptedException) Thread.currentThread().interrupt()
                if (host?.isClosePending != true) System.err.println("入口房插件/组件清理待重试：$specId ${error.message}")
            } finally {
                publishEntryDiagnostics(configurationState = if (cleanupPending) "CLEANUP_PENDING" else null)
            }
        }
        fun start() {
            controlStore.put("room-history",ref.instance.value,RoomWire.obj("spec" to specId).apply { add("ref",RoomWire.ref(ref)) })
            if (template.backend == "PROTOCOL") {
                val configurationRoot = data.takeIf { Files.exists(it.resolve("config/server.properties")) } ?: root
                val entryConfiguration = ServerConfiguration.load(configurationRoot, allowPreparedContent = false)
                val resolved = entryConfiguration.resolveProtocolRoomSpec(catalog, specId, config.authenticationRequired)
                val pluginRoot = data.resolve("plugins")
                if (ENTRY_FLOW_COMPONENT in resolved.components) {
                    writeEntryFlowDeploymentDefaults(pluginRoot, template.routePool, template.entryStrategy)
                }
                entrySpec = resolved
                val builder = RoomCompositionBuilder(resolved.limits.maxComponents, resolved.limits.maxComponentsPerPlugin)
                    .also { entryBuilder = it }
                builder.registerHostComponent(ProtocolEntryBackend.DEFINITION) {
                    ProtocolEntryBackend(port, template.capacity, serverNamespace = serverNamespace).also { protocol = it }
                }
                if (config.authenticationRequired) {
                    val sessions = EntryAuthenticationSessions(ref,
                        connections = { protocol?.transport?.snapshot()?.map { it.ref } },
                        identities = { protocol?.identity(it) })
                    val transfer = AuthenticatedEntryTransfer(ref,
                        targets = { pool -> workers.values.filter {
                            it.template.role == RoomRole.GAME && pool in it.template.pools && it.template.compatibility == template.compatibility
                        }.map { it.authenticationTarget } },
                        accounts = sessions::account, identities = { protocol?.identity(it) }, transport = { protocol?.transport })
                    val routing = EntryPoolDemand(transfer).also { entryPoolDemand = it }
                    builder.registerHostComponent(ENTRY_SERVICES_DEFINITION) {
                        object : RoomComponent {
                            override fun start(context: RoomComponentContext) {
                                context.publish(StandardRoomCapabilityContracts.AUTHENTICATION, sessions)
                                context.publish(StandardRoomCapabilityContracts.ENTRY_ROUTING, routing)
                            }
                            private var known = emptySet<ConnectionRef>()
                            override fun step() {
                                protocol?.transport?.snapshot()?.mapTo(linkedSetOf()) { it.ref }?.let { live ->
                                    (known - live).forEach { transfer.forget(it) }
                                    known = live
                                }
                                sessions.prune()
                            }
                            override fun close(context: RoomCleanupContext) { transfer.close(); sessions.close() }
                        }
                    }
                } else {
                    val targetCluster = template.routeCluster ?: config.server.cluster
                    fun rooms() = clusterAgent?.rooms ?: directory.rooms()
                    val routing = DeploymentEntryRouting(transfers, ref, targetCluster, template.compatibility, availability = { pool ->
                        entryPoolAvailability(rooms(), targetCluster, pool, template.compatibility)
                    }, transport = { protocol?.transport })
                    val trackedRouting = EntryPoolDemand(routing).also { entryPoolDemand = it }
                    builder.registerHostComponent(ORDINARY_ENTRY_SERVICES) {
                        object : RoomComponent {
                            override fun start(context: RoomComponentContext) {
                                context.publish(StandardRoomCapabilityContracts.ENTRY_ROUTING, trackedRouting)
                            }
                            override fun step() {
                                protocol?.transport?.snapshot()?.mapTo(linkedSetOf()) { it.ref }?.let(routing::prune)
                            }
                            override fun close(context: RoomCleanupContext) { routing.prune(emptySet()) }
                        }
                    }
                }
                val host = resolved.createPluginHost(pluginRoot, catalog, builder, config.server, ref,
                    nativeServices = nativeServices)
                entryHost = host
                check(host.open() is RoomResult.Value) { "Entry assembly failed; admission remains closed" }
                publishEntryDiagnostics()
                return
            }
            Files.createDirectories(home)
            Official115RuntimeHome.prepare(requireNotNull(EngineDirectory.resolve()), home)
            ServerDirectory.prepare(data)
            // Seed room configuration once; room-specific edits persist through worker recreation.
            val file = prepareRoomConfiguration(root, data)
            println("[RoomConfiguration] spec=$specId source=$file rootChangesDoNotOverwrite=true modSyncPort=${modSyncPorts[specId] ?: 0}")
            val executable = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
            val cp = System.getProperty("java.class.path").split(File.pathSeparator).joinToString(File.pathSeparator) { Path.of(it).toAbsolutePath().toString() }
            val envelope = RoomWire.ref(ref).apply {
                addProperty("spec", specId); addProperty("role", template.role.name); addProperty("mode", template.mode.name)
                addProperty("protocol", template.compatibility.protocol); addProperty("content", template.compatibility.content)
                addProperty("capacity", template.capacity); addProperty("controlPort", controlPort)
                if (config.authenticationRequired) addProperty("authenticationRequired", true)
                if (template.reconnectInMatch) addProperty("reconnectInMatch", true)
                if (template.joinInMatch) addProperty("joinInMatch", true)
                add("pools", RoomWire.gson.toJsonTree(template.pools.map { it.value }))
                add("endpoint", RoomWire.endpoint(RedirectEndpoint(config.publicHost, port)))
            }
            val builder = ProcessBuilder(listOf(executable.toString()) + config.workerJvmArgs +
                listOf("-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", cp, "tserver.launcher.MainKt"))
                .directory(home.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(data.resolve("worker.log").toFile()))
            builder.environment().apply {
                remove("TSERVER_DEPLOYMENT"); remove("TSERVER_COORDINATOR"); remove("TSERVER_ONCE"); remove("TSERVER_LOG_FILE")
                remove("TSERVER_AUTH_NAMESPACE")
                put("TSERVER_SERVER_NAMESPACE", serverNamespace)
                put("TSERVER_ENGINE_WORKER", "1"); put("TSERVER_HOME", data.toString())
                put(EngineDirectory.ENV_OVERRIDE, requireNotNull(EngineDirectory.resolve()).toAbsolutePath().toString())
                put("TSERVER_ROOM_WORKER", RoomWire.gson.toJson(envelope)); put("TSERVER_WORKER_TOKEN", token)
                put("TSERVER_ROOM_PORT", port.toString()); put("TSERVER_SHARED_HOME", root.toString())
                put("TSERVER_ROOM_MOD_SYNC_PORT", (modSyncPorts[specId] ?: 0).toString())
                put("TSERVER_ROOM_PUBLIC_HOST", config.publicHost)
                put("TSERVER_ROOM_SYNC_ID", UUID.nameUUIDFromBytes("${config.server.cluster.value}:${config.server.server.value}:$specId".toByteArray(Charsets.UTF_8)).toString())
                put("TSERVER_PARENT_PID", ProcessHandle.current().pid().toString())
                put("TSERVER_PARENT_STARTED", ProcessHandle.current().info().startInstant().orElseThrow().toString())
            }
            process = builder.start()
            println("[房间] $specId instance=${ref.instance.value} pid=${process!!.pid()} port=$port")
        }
        fun step(now: Long) {
            if (entryHost == null && entryBuilder != null && stopAt != 0L) {
                closeEntry()
                state.process(if (hasEntryResources) RoomProcessState.STOPPING else RoomProcessState.EXITED)
                return
            }
            entryHost?.let { host ->
                if (stopAt != 0L) {
                    closeEntry()
                    state.process(if (hasEntryResources) RoomProcessState.STOPPING else RoomProcessState.EXITED)
                    return
                }
                val result = host.step()
                val backend = protocol
                val ready = result is RoomResult.Value && backend?.isOpen == true && host.room?.admissionDecision() == AdmissionDecision.OPEN
                state.process(if (ready) RoomProcessState.ALIVE else RoomProcessState.STOPPING)
                if (ready) {
                    entryAppliedRevision = entrySpec?.desiredRevision
                    val d = RoomDescriptor(ref, EntryRoomSpec(RoomSpecId(specId), template.compatibility, EntryMode.REDIRECT),
                        RoomLifecycle.READY, null, AdmissionMode.OPEN, RoomCapacity(template.capacity, backend.transport.snapshot().orEmpty().size, 0),
                        RedirectEndpoint(config.publicHost, port), backend.transport.capabilities)
                    state.sample((state.snapshot().sampleSequence ?: 0) + 1, d, Duration.ofSeconds(5))
                } else requestStop()
                publishEntryDiagnostics()
                return
            }
            if (process?.isAlive != true) { state.process(RoomProcessState.EXITED); observed = null; management.invalidate(); return }
            state.process(if (stopAt == 0L) RoomProcessState.ALIVE else RoomProcessState.STOPPING)
            if (stopAt != 0L && now - stopAt > Duration.ofSeconds(12).toNanos()) process?.destroy()
            if (stopAt != 0L && now - stopAt > Duration.ofSeconds(15).toNanos()) process?.destroyForcibly()
            val pending = poll
            if (pending != null && pending.isDone) {
                try {
                    val reply = pending.join()
                    if (reply.str("status") == "VALUE") {
                        val value = reply.getAsJsonObject("value")
                        val descriptor = if (value.get("ready")?.asBoolean == true && value.has("sampleSequence") && value.has("sampleRemainingNanos"))
                            RoomWire.descriptor(value) else null
                        // Other owner work may have blocked since step(now) began, even with an already completed RPC.
                        // Both publications consume the same real elapsed budget; management keeps that exact time anchor.
                        val consumption = WorkerSnapshotConsumption.capture(pollAt)
                        if (descriptor != null) {
                            val remaining = consumption.remainingNanos(value.get("sampleRemainingNanos").asLong)
                            val initialAge = Duration.ofNanos(WorkerSnapshotConsumption.FRESHNESS_NANOS - remaining)
                            if (state.sample(value.get("sampleSequence").asLong, descriptor, Duration.ofNanos(remaining), initialAge)) observed = value
                        } else if (state.snapshot().sampleSequence != null) state.failed("SNAPSHOT_NOT_READY")
                        value.getAsJsonObject("management")?.let { management.receive(it, consumption.elapsedNanos, consumption.atNanos) }
                            ?: management.invalidate()
                    } else { state.failed("CONTROL_${reply.str("status")}"); management.invalidate() }
                } catch (e: Exception) { state.failed("SNAPSHOT_FAILED_${e.javaClass.simpleName}"); management.invalidate() }
                poll = null
            }
            if (poll == null && now - sampled > Duration.ofMillis(500).toNanos()) {
                pollAt = now; sampled = now; poll = rpc.call("snapshot", target())
            }
            val current = state.snapshot()
            if (current.quality != RoomSampleQuality.FRESH || current.descriptor?.capacity?.let { it.occupied != 0 || it.pending != 0 } != false) idleSince = now
            if (current.quality != lastQuality) {
                if (current.quality == RoomSampleQuality.STALE || current.quality == RoomSampleQuality.FAILED)
                    System.err.println("[UNKNOWN] room=$specId instance=${ref.instance.value} code=${current.reason}")
                else if (current.quality == RoomSampleQuality.FRESH && lastQuality in setOf(RoomSampleQuality.STALE, RoomSampleQuality.FAILED))
                    println("[RECOVERED] room=$specId instance=${ref.instance.value} code=SNAPSHOT_RESUMED")
                lastQuality = current.quality
            }
        }
        fun timedReport(): TimedRoomReport? {
            val current = state.snapshot()
            val remaining = state.remainingNanos()
            if (current.quality != RoomSampleQuality.FRESH || current.process != RoomProcessState.ALIVE || remaining <= 0) return null
            return TimedRoomReport(current.descriptor ?: return null, current.sampleSequence ?: return null, remaining)
        }
        fun target() = RoomWire.obj().apply { add("target", RoomWire.ref(ref)) }
        fun descriptor(now: Long): RoomDescriptor? = state.snapshot().let {
            if (it.quality == RoomSampleQuality.FRESH && it.process == RoomProcessState.ALIVE) it.descriptor else null
        }
        fun transport(): ConnectionTransport = protocol?.transport ?: object : ConnectionTransport {
            override val capabilities = setOf(RoomCapability.REDIRECT, RoomCapability.DIRECT_MESSAGE)
            override fun snapshot(): List<ConnectionState>? = if (state.snapshot().let { it.quality != RoomSampleQuality.FRESH || it.process != RoomProcessState.ALIVE }) null else observed?.getAsJsonArray("connections")?.map {
                ConnectionState(RoomWire.connection(it.asJsonObject), template.role,
                    if (template.role == RoomRole.ENTRY) null else descriptor(System.nanoTime())?.gamePhase)
            }.orEmpty()
            override fun connection(ref: ConnectionRef) = snapshot()?.firstOrNull { it.ref == ref }
            override fun redirect(ref: ConnectionRef, endpoint: RedirectEndpoint): RedirectSubmission {
                if (connection(ref) == null) return RedirectSubmission.Rejected(RoomFailure.STALE_CONNECTION)
                rpc.call("redirect", target().apply { add("source", RoomWire.connection(ref)); add("endpoint", RoomWire.endpoint(endpoint)) })
                return RedirectSubmission.Unknown // asynchronous submission; only target ADMITTED proves completion
            }
            override fun message(ref: ConnectionRef, text: String): RoomResult<Unit> {
                rpc.call("message", target().apply { add("source", RoomWire.connection(ref)); addProperty("text", text) })
                return RoomResult.Unknown
            }
        }
        fun requestStop() {
            if (stopAt != 0L) return
            stopAt = System.nanoTime()
            closeEntry()
            if (process?.isAlive == true) stop = rpc.call("stop", target())
        }
        override fun close() {
            closeEntry()
            check(!hasEntryResources) { "Entry cleanup is not confirmed" }
            process?.let { p ->
                if (p.isAlive) {
                    try { rpc.call("stop", target()).get(1, TimeUnit.SECONDS) } catch (_: Exception) { }
                    if (!p.waitFor(12, TimeUnit.SECONDS)) { p.destroy(); if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly().waitFor(2, TimeUnit.SECONDS) }
                }
            }
            rpc.close()
        }
    }
    private val controlStore = DurableControlStore(root.resolve("data/control.sqlite"))
    private val commands = RemoteRoomCommands(DurableRemoteCommandJournal(controlStore, "deployment-command-intents"))
    private val commandForwarder = RemoteCommandForwarder()
    private data class ManagementTarget(val ref: RoomRef, val spec: String, val backend: String, val cache: RemoteRoomManagement)
    private val managementTargets = AtomicReference<List<ManagementTarget>>(emptyList())
    private val clusterAgent = config.coordinator?.let { CoordinatorAgent(config.server,it,controlStore) }
    private val roomHistory = controlStore.rows("room-history").toMutableMap()
    private val workers = linkedMapOf<String, Worker>()
    private val peers = config.peers.associate { it.server to RoomControlClient(it.uri, it.token) }
    private val directory = LocalRoomDirectory()
    private val leases = mutableMapOf<RoomRef, Pair<LocalRoomDirectory.Lease, Long>>()
    private val remotePolls = mutableMapOf<ServerRef, CompletableFuture<JsonObject>>()
    private val remoteSampled = mutableMapOf<ServerRef, Long>()
    private val remoteSentAt = mutableMapOf<ServerRef, Long>()
    private val remoteStates = mutableMapOf<RoomRef, RoomStateStore>()
    private val remoteCurrent = mutableMapOf<ServerRef, Set<RoomRef>>()
    private data class PublishedDirectory(val rooms: JsonArray, val at: Long)
    private val visible = AtomicReference(PublishedDirectory(JsonArray(), System.nanoTime()))
    private val applicationRooms = AtomicReference<JsonArray>(JsonArray())
    private val roomStates = AtomicReference<List<RoomRuntimeState>>(emptyList())
    private val transferView = AtomicReference<JsonArray>(JsonArray())
    private val controls = ArrayBlockingQueue<JsonObject>(64)
    private val operations = ConcurrentHashMap<String, Pair<String, JsonObject>>()
    private val operationTimes = ConcurrentHashMap<String, Long>()
    private val operationOwners = ConcurrentHashMap<String, String>()
    private val stopping = AtomicBoolean(false)
    private val stopped = CountDownLatch(1)
    private val disabled = mutableSetOf<String>()
    private val rebuilding = mutableSetOf<String>()
    private val transferRequests = mutableMapOf<String, TransferId>()
    private val applicationId = UUID.randomUUID().toString()
    private val nativeServices = tserver.runtime.io.PluginNativeServices(tserver.storage.jdbc.SqliteStorageBackend(root.resolve("data/storage")))
    private val serverConfiguration = ServerConfiguration.load(root, allowPreparedContent = false)
    private val catalog = PluginCatalog.scan(
        root.resolve("plugins"),
        disabled = serverConfiguration.disabledPlugins,
        enabledMods = serverConfiguration.enabledMods,
    )
    private val applicationBackend = object : ApplicationBackend {
        override fun snapshot() = ApplicationSnapshot(HostContext(applicationId, 0),
            if (stopping.get()) ApplicationState.STOPPING else ApplicationState.READY, null,
            rooms = applicationRooms.get().map { RoomWire.descriptor(it.asJsonObject) },
            roomSpecs = config.rooms.flatMap { t -> (0 until t.max).map { "${t.id}-$it" } },
            localServer = config.server, roomStates = roomStates.get())
        override fun roomDiagnostics() = localProtocolDiagnostics(
            config.rooms.any { it.backend == "PROTOCOL" }, workers.values.mapNotNull { it.entryDiagnostics })
        override fun execute(action: ServerAction): BackendExecution {
            fun failed(f: OperationFailure) = BackendExecution.Finished(BackendResult(OperationState.FAILED, f))
            if (action.expectedHost != HostContext(applicationId, 0)) return failed(OperationFailure.STALE_CONTEXT)
            val request = RoomWire.obj("requestId" to UUID.randomUUID().toString())
            when (action) {
                is ServerAction.OpenRoom -> { request.addProperty("op", "open"); request.addProperty("spec", action.specId ?: return failed(OperationFailure.INVALID_ARGUMENT)) }
                is ServerAction.CloseRoom -> { request.addProperty("op", if (action.drain) "drain" else "close"); request.add("target", RoomWire.ref(action.target ?: return failed(OperationFailure.INVALID_ARGUMENT))) }
                is ServerAction.RestartRoom -> { request.addProperty("op", "rebuild"); request.add("target", RoomWire.ref(action.target ?: return failed(OperationFailure.INVALID_ARGUMENT))) }
                is ServerAction.ReturnToLobby -> return failed(OperationFailure.INVALID_ARGUMENT)
            }
            val id = request.str("requestId")
            operations[id] = RoomWire.gson.toJson(request) to RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
            operationTimes[id] = System.nanoTime(); operationOwners[id] = "application"
            val priorSpec = request.getAsJsonObject("target")?.let(RoomWire::ref)?.let { ref -> workers.values.firstOrNull { it.ref == ref }?.specId }
            val reply = this@DeploymentRuntime.execute(request)
            if (reply.str("status") !in setOf("VALUE", "OUTCOME_UNKNOWN")) return failed(OperationFailure.EXECUTION_FAILED)
            val target = request.getAsJsonObject("target")?.let(RoomWire::ref)
            val specId = action.let { (it as? ServerAction.OpenRoom)?.specId }
            return BackendExecution.Pending {
                val confirmed = when (action) {
                    is ServerAction.OpenRoom -> workers[specId]?.descriptor(System.nanoTime()) != null
                    is ServerAction.CloseRoom -> if (action.drain) workers.values.firstOrNull { it.ref == target }?.descriptor(System.nanoTime())?.lifecycle == RoomLifecycle.DRAINING
                        else workers.values.none { it.ref == target && (it.process?.isAlive == true || it.hasEntryResources) }
                    is ServerAction.RestartRoom -> workers.values.any { it.specId == priorSpec && it.ref != target && it.descriptor(System.nanoTime()) != null }
                    is ServerAction.ReturnToLobby -> false
                }
                if (confirmed) BackendResult(OperationState.COMPLETED) else null
            }
        }
    }
    private val web = WebApplicationRuntime(WebConfiguration.load(root), applicationBackend, root.resolve("plugins"), catalog, nativeServices = nativeServices)
    private val admission = object : AdmissionClient {
        override fun reserve(request: ReservationRequest): RoomCall<ReservationGrant> = remote(request.target, "reserve", request.transfer.value,
            RoomWire.obj("transfer" to request.transfer.value, "protocol" to request.compatibility.protocol, "content" to request.compatibility.content,
                "budgetMs" to request.budget.duration.toMillis().coerceAtLeast(1)).apply { add("source", RoomWire.connection(request.source)) }) { o ->
            ReservationGrant(ReservationId(o.str("id")), TransferId(o.str("transfer")), RoomWire.ref(o.getAsJsonObject("target")),
                RoomWire.endpoint(o.getAsJsonObject("endpoint")), HandoffToken(o.str("token")))
        }
        override fun lookup(target: RoomRef, transfer: TransferId): RoomCall<ReservationSnapshot> = remote(target, "lookup", UUID.randomUUID().toString(),
            RoomWire.obj("transfer" to transfer.value)) { o -> ReservationSnapshot(ReservationId(o.str("id")), TransferId(o.str("transfer")),
            RoomWire.ref(o.getAsJsonObject("target")), ReservationState.valueOf(o.str("state")), o.getAsJsonObject("connection")?.let(RoomWire::connection)) }
        override fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit> = remote(target, "cancel", "cancel-${transfer.value}",
            RoomWire.obj("transfer" to transfer.value)) { _ -> }
    }
    private fun <T> remote(target: RoomRef, op: String, id: String, body: JsonObject, decode: (JsonObject) -> T): RoomCall<T> {
        val client = workers.values.firstOrNull { it.ref == target }?.rpc ?: peers[target.server]
            ?: return RoomCall.completed(RoomResult.Rejected(RoomFailure.NOT_FOUND))
        body.add("target", RoomWire.ref(target))
        val future = client.awaitCall(op, body, id)
        return RoomCall {
            if (!future.isDone) null else try {
                val reply = future.join(); val status = reply.str("status")
                if (status == "VALUE") RoomResult.Value(decode(reply.get("value").takeUnless { it.isJsonNull }?.asJsonObject ?: JsonObject()))
                else if (status == "OUTCOME_UNKNOWN") RoomResult.Unknown else RoomResult.Rejected(RoomFailure.valueOf(status))
            } catch (_: Exception) { RoomResult.Unknown }
        }
    }
    private val transferLimit = 4096
    private val transfers = TransferCoordinator(clusterAgent ?: DirectoryTargetSelector(directory), clusterAgent ?: admission,
        { ref -> workers.values.firstOrNull { it.ref == ref }?.transport() }, LobbyTransferPolicy { true },
        maxRecords = transferLimit, journal = SqliteTransferJournal(controlStore, transferLimit))
    private val entries = mutableMapOf<ConnectionRef, TransferId>()
    private val retryAt = mutableMapOf<ConnectionRef, Long>()
    private val backoff = mutableMapOf<String, Long>()
    private val server = RoomControlServer(InetSocketAddress(config.bind, config.port), config.token,
        clusterAgent?.let { mapOf("coordinator" to it.callbackToken) }.orEmpty(),
        preserveResponseNulls = { it.str("op") in setOf("room-diagnostics", "command", "command-result", "command-context", "operation") }) { o ->
        if (o.str("op") in setOf("command", "command-result", "command-context") && o.str("_principal") != "admin")
            return@RoomControlServer RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        if (o.str("op") !in setOf("command", "command-result", "operation") && o.str("requestId").startsWith("cmd."))
            return@RoomControlServer RoomWire.reject(RoomFailure.KEY_CONFLICT)
        if (o.str("_principal") == "coordinator" && (clusterAgent?.acceptsCallback(o) != true || o.str("op") !in setOf("reserve","lookup","cancel","operation")))
            return@RoomControlServer RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
        when (o.str("op")) {
            "directory" -> {
                val published = visible.get()
                val elapsed = (System.nanoTime() - published.at).coerceAtLeast(0)
                RoomWire.ok(JsonArray().apply { published.rooms.forEach { element ->
                    val room = element.asJsonObject.deepCopy()
                    val remaining = (room.get("sampleRemainingNanos").asLong - elapsed).coerceAtLeast(0)
                    if (remaining > 0) { room.addProperty("sampleRemainingNanos", remaining); add(room) }
                } })
            }
            "command" -> commands.submit(o) { command ->
                val target = managementTargets.get().firstOrNull { it.ref == command.target }
                when {
                    target == null -> RoomFailure.STALE_ROOM
                    target.backend == "PROTOCOL" -> RoomFailure.UNSUPPORTED
                    else -> target.cache.validate(command)
                }
            }
            "command-result" -> commands.result(o.str("operationId"), RoomWire.ref(o.getAsJsonObject("target")))
            "command-context" -> publishedCommandContext(o)
            "room-diagnostics" -> publishedDiagnostics(o)
            "cluster" -> RoomWire.ok(RoomWire.obj("mode" to if (clusterAgent == null) "PEERS" else "COORDINATOR",
                "problem" to clusterAgent?.problem,"instance" to clusterAgent?.instance?.value,"generation" to clusterAgent?.generation))
            "transfers" -> {
                val offset = o.get("offset")?.asInt ?: 0; val limit = o.get("limit")?.asInt ?: 100
                require(offset >= 0 && limit in 1..1000)
                RoomWire.ok(JsonArray().apply { transferView.get().drop(offset).take(limit).forEach(::add) })
            }
            "transfer-status" -> transferView.get().firstOrNull { it.asJsonObject.str("transfer") == o.str("transfer") }?.let(RoomWire::ok) ?:
                controlStore.get("transfer",o.str("transfer"))?.let { RoomWire.ok(transferJson(SqliteTransferJournal.decode(it).snapshot)) } ?: RoomWire.reject(RoomFailure.NOT_FOUND)
            "operation" -> {
                val id = o.str("operationId"); val caller = o.str("_principal")
                if (id.startsWith("cmd.")) {
                    if (caller != "admin") return@RoomControlServer RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
                    return@RoomControlServer commands.result(id, RoomWire.ref(o.getAsJsonObject("target")))
                }
                if (caller != "admin" && operationOwners[id]?.let { it != caller } == true) RoomWire.reject(RoomFailure.NOT_AUTHORIZED)
                else operations[id]?.second ?: controlStore.get("control-intent",id)?.let {
                    RoomWire.reject(if (caller == "admin" || it.str("owner") == caller) RoomFailure.OUTCOME_UNKNOWN else RoomFailure.NOT_AUTHORIZED)
                } ?: RoomWire.reject(RoomFailure.NOT_FOUND)
            }
            else -> synchronized(operations) {
                val id = o.str("requestId"); val fingerprint = ControlFingerprint.of(o)
                operations[id]?.let { if (it.first == fingerprint && operationOwners[id] == o.str("_principal")) it.second else RoomWire.reject(RoomFailure.KEY_CONFLICT) } ?: run {
                    if (operations.size >= 4096) RoomWire.reject(RoomFailure.LIMIT_REACHED)
                    else RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN).also {
                        if (o.str("op") != "lookup") {
                            val prior = controlStore.get("control-intent",id)
                            if (prior != null) return@RoomControlServer if (prior.str("hash") == fingerprint && prior.str("owner") == o.str("_principal"))
                                RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN) else RoomWire.reject(RoomFailure.KEY_CONFLICT)
                        }
                        // All producers hold this lock; the owner thread only removes entries.
                        if (controls.remainingCapacity() == 0) return@RoomControlServer RoomWire.reject(RoomFailure.LIMIT_REACHED)
                        if (o.str("op") != "lookup")
                            controlStore.put("control-intent",id,RoomWire.obj("hash" to fingerprint,"owner" to o.str("_principal")))
                        operations[id] = fingerprint to it
                        operationOwners[id] = o.str("_principal")
                        operationTimes[id] = System.nanoTime()
                        controls.add(o)
                    }
                }
            }
        }
    }
    /** Resolve a spec once; clients must retain the resulting ref and scope for all later calls. */
    private fun publishedCommandContext(request: JsonObject): JsonObject {
        val target = request.getAsJsonObject("target")?.let(RoomWire::ref)
        val spec = request.get("spec")?.asString
        require((target == null) != (spec == null))
        val found = managementTargets.get().firstOrNull { if (target != null) it.ref == target else it.spec == spec }
            ?: return RoomWire.reject(if (target != null) RoomFailure.STALE_ROOM else RoomFailure.NOT_FOUND)
        if (found.backend == "PROTOCOL") return RoomWire.reject(RoomFailure.UNSUPPORTED)
        return found.cache.context()
    }
    /** HTTP reads immutable worker publications, never waiting for a worker or its owner. */
    private fun publishedDiagnostics(request: JsonObject): JsonObject {
        val target = request.getAsJsonObject("target")?.let(RoomWire::ref)
        val spec = request.get("spec")?.asString
        require(target == null || spec == null)
        val targets = managementTargets.get()
        val report = web.publishedView.roomDiagnostics()
        if (target != null || spec != null) {
            val found = targets.firstOrNull { if (target != null) it.ref == target else it.spec == spec }
                ?: return RoomWire.reject(if (target != null) RoomFailure.STALE_ROOM else RoomFailure.NOT_FOUND)
            if (found.backend != "PROTOCOL") return RoomWire.ok(found.cache.diagnostics())
            val local = report.rooms.filter { it.room == found.ref }
            return RoomWire.ok(roomDiagnosticsJson(RoomDiagnosticsReport(report.availability, local)).apply {
                if (local.isEmpty()) addProperty("availability", "UNAVAILABLE")
                add("target", RoomWire.ref(found.ref)); addProperty("spec", found.spec)
            })
        }
        return RoomWire.ok(aggregateRoomDiagnostics(roomDiagnosticsJson(report),
            targets.filter { it.backend != "PROTOCOL" }.map { it.cache }))
    }

    private fun publish(d: RoomDescriptor) {
        val old = leases[d.ref]
        if (old == null) {
            val result = directory.register(d, Duration.ofSeconds(5))
            if (result is RoomResult.Value) leases[d.ref] = result.value to 0
        } else {
            val seq = old.second + 1
            if (old.first.refresh(d, seq) is RoomResult.Value) leases[d.ref] = old.first to seq
            else { leases.remove(d.ref); publish(d) }
        }
    }
    fun step() {
        val now = System.nanoTime()
        operationTimes.entries.removeIf { (id, created) ->
            if (now - created <= Duration.ofMinutes(2).toNanos()) return@removeIf false
            operations.remove(id)
            operationOwners.remove(id)
            transferRequests.remove(id)?.let(transfers::releaseWhenSettled)
            true
        }
        web.drainOperations(8); nativeServices.drain()
        commandForwarder.step()
        commands.drain { command, receipt ->
            val worker = workers.values.firstOrNull { it.ref == command.target }
            when {
                worker == null -> receipt.reject(RoomFailure.STALE_ROOM)
                worker.template.backend == "PROTOCOL" -> receipt.reject(RoomFailure.UNSUPPORTED)
                worker.stopAt != 0L || worker.process?.isAlive != true -> receipt.reject(RoomFailure.STALE_ROOM)
                else -> {
                    val failure = worker.management.validate(command)
                    if (failure != null) receipt.reject(failure)
                    else commandForwarder.start(command, receipt,
                        { workers[worker.specId] === worker && worker.process?.isAlive == true && worker.stopAt == 0L }, worker.rpc::call)
                }
            }
        }
        rebuilding.toList().forEach { id ->
            val old = workers[id]
            if (old?.process?.isAlive != true && old?.hasEntryResources != true) {
                old?.close(); workers.remove(id); disabled.remove(id); rebuilding.remove(id); backoff.remove(id)
            }
        }
        workers.values.forEach { w ->
            w.step(now)
            val descriptor = w.descriptor(now)
            if (descriptor != null) publish(descriptor) else leases.remove(w.ref)?.first?.close()
        }
        clusterAgent?.let { agent ->
            agent.step(workers.values.mapNotNull { it.timedReport() })
            // Drop withdrawn/expired cluster facts immediately rather than extending them with cached reports.
            val current = agent.rooms.map { it.ref }.toSet()
            leases.keys.filter { it.server != config.server && it !in current }.forEach { leases.remove(it)?.first?.close() }
            agent.rooms.filter { it.ref.server != config.server }.forEach(::publish)
        }
        peers.forEach { (ref, client) ->
            val future = remotePolls[ref]
            if (future?.isDone == true) {
                try {
                    val response = future.join()
                    check(response.str("status") == "VALUE")
                    val reports = response.getAsJsonArray("value").map { RoomWire.timed(it.asJsonObject) }
                    require(reports.size <= 64 && reports.all { it.descriptor.ref.server == ref } &&
                        reports.map { it.descriptor.ref }.distinct().size == reports.size)
                    val elapsed = (now - (remoteSentAt[ref] ?: now)).coerceAtLeast(0)
                    reports.forEach { report ->
                        val d = report.descriptor
                        val state = remoteStates.getOrPut(d.ref) { RoomStateStore(d.ref, d.spec.id, d.spec.role) }
                        state.process(RoomProcessState.ALIVE)
                        state.sample(report.sequence, d, Duration.ofNanos((report.remainingNanos - elapsed).coerceAtLeast(0)))
                    }
                    remoteCurrent[ref] = reports.map { it.descriptor.ref }.toSet()
                    remoteStates.filterKeys { it.server == ref && it !in remoteCurrent.getValue(ref) }.values
                        .forEach { it.process(RoomProcessState.UNKNOWN) }
                    if (remoteStates.size > 2048) remoteStates.keys.filter { it.server == ref && it !in remoteCurrent.getValue(ref) }
                        .take(remoteStates.size - 2048).forEach(remoteStates::remove)
                } catch (e: Exception) {
                    remoteCurrent[ref] = emptySet()
                    remoteStates.filterKeys { it.server == ref }.values.forEach { it.process(RoomProcessState.UNKNOWN) }
                    System.err.println("[UNKNOWN] server=${ref.server.value} code=DIRECTORY_UNAVAILABLE type=${e.javaClass.simpleName}")
                }
                remotePolls.remove(ref); remoteSampled[ref] = now
            }
            if (ref !in remotePolls && now - (remoteSampled[ref] ?: 0) > Duration.ofSeconds(1).toNanos()) {
                remoteSentAt[ref] = now
                remotePolls[ref] = client.call("directory")
            }
            val current = remoteCurrent[ref].orEmpty().mapNotNull { key ->
                remoteStates[key]?.snapshot()?.takeIf { it.quality == RoomSampleQuality.FRESH }?.descriptor
            }
            val currentRefs = current.map { it.ref }.toSet()
            leases.keys.filter { it.server == ref && it !in currentRefs }.forEach { leases.remove(it)?.first?.close() }
            current.forEach(::publish)
        }
        repeat(8) {
            val o = controls.poll() ?: return@repeat
            val result = try { execute(o) } catch (_: Exception) { RoomWire.reject(RoomFailure.FAILED) }
            operations.computeIfPresent(o.str("requestId")) { _, old ->
                if (result.str("status") == "OUTCOME_UNKNOWN" && old.second.str("status") != "OUTCOME_UNKNOWN") old else old.first to result
            }
        }
        val legacyEntries = workers.values.filter { it.template.role == RoomRole.ENTRY &&
            it.template.backend != "PROTOCOL" && it.stopAt == 0L }.associateWith { it.transport().snapshot() }
        val legacySelections = legacyEntries.mapValues { (worker, connections) ->
            val selectedById = worker.observed?.getAsJsonArray("connections")?.associate {
                val connection = it.asJsonObject
                connection.str("connection") to connection.get("selection")?.takeUnless { it.isJsonNull }?.asString
            }.orEmpty()
            connections.orEmpty().mapNotNull { state ->
                val selected = selectedById[state.ref.id.value] ?:
                    worker.template.routePool?.takeIf { worker.template.mode == EntryMode.REDIRECT }
                selected?.let { state.ref to PoolId(it) }
            }
        }
        val waiting = buildSet {
            for ((worker, selections) in legacySelections) {
                val targetCluster = worker.template.routeCluster ?: config.server.cluster
                for ((source, pool) in selections) {
                    val current = entries[source]?.let(transfers::find)
                    if (current == null || current.state == TransferState.REJECTED)
                        add(worker.template.compatibility to PoolRef(targetCluster, pool))
                }
            }
            for (worker in workers.values) {
                val routing = worker.entryPoolDemand ?: continue
                if (worker.stopAt != 0L) continue
                val live = worker.protocol?.transport?.snapshot() ?: continue
                val targetCluster = if (config.authenticationRequired) config.server.cluster
                    else worker.template.routeCluster ?: config.server.cluster
                routing.waitingPools(live.mapTo(hashSetOf()) { it.ref }).forEach { pool ->
                    add(worker.template.compatibility to PoolRef(targetCluster, pool))
                }
            }
        }
        config.rooms.forEach { template ->
            val existing = workers.values.filter { it.template == template && it.stopAt == 0L && (it.hasEntryResources || it.process?.isAlive == true) }
            val demand = template.pools.any { (template.compatibility to PoolRef(config.server.cluster, it)) in waiting }
            val full = existing.none { it.descriptor(now)?.acceptsNewPlayers == true }
            val desired = if (template.role == RoomRole.GAME && demand && full)
                (existing.size + 1).coerceIn(template.min, template.max) else template.min
            if (existing.size < desired) {
                val slot = (0 until template.max).firstOrNull { i -> "${template.id}-$i" !in disabled && workers["${template.id}-$i"]?.let { it.process?.isAlive == true || it.hasEntryResources } != true }
                if (slot != null) {
                    val id = "${template.id}-$slot"
                    if (now >= (backoff[id] ?: 0)) {
                        workers.remove(id)?.close()
                        try { Worker(template, slot).also { workers[id] = it; it.start() } }
                        catch (e: Exception) {
                            System.err.println("[房间] $id 启动失败：${e.javaClass.simpleName}")
                            workers[id]?.requestStop()
                        }
                        backoff[id] = now + Duration.ofSeconds(10).toNanos()
                    }
                }
            }
            if (existing.size > template.min) existing.lastOrNull { now - it.idleSince > Duration.ofMinutes(5).toNanos() }?.requestStop()
        }
        val liveByRoom = legacyEntries.mapKeys { it.key.ref }.mapValues { (_, states) ->
            states?.mapTo(hashSetOf()) { it.ref }
        }
        entries.keys.filter { source ->
            source.room !in liveByRoom || liveByRoom[source.room]?.let { source !in it } == true
        }.forEach { source ->
            entries.remove(source)?.let(transfers::releaseWhenSettled)
            retryAt.remove(source)
        }
        legacySelections.forEach { (w, selections) ->
            selections.forEach { (source, pool) ->
                val previous = entries[source]?.let(transfers::find)
                if (previous == null || previous.state == TransferState.REJECTED) {
                    if (now < (retryAt[source] ?: 0)) return@forEach
                    if (previous != null && transfers.forget(previous.id) !is RoomResult.Value) return@forEach
                    val id = TransferId(UUID.randomUUID().toString())
                    entries[source] = id; retryAt[source] = now + Duration.ofSeconds(3).toNanos()
                    transfers.submit(TransferRequest(id, source, RouteRequest(JoinTarget.Pool(PoolRef(w.template.routeCluster ?: config.server.cluster, pool)),
                        w.template.compatibility), RequestBudget(Duration.ofSeconds(30))))
                }
            }
        }
        transfers.step()
        transferView.set(JsonArray().apply { transfers.snapshots().forEach { s ->
            add(transferJson(s))
        } })
        transferRequests.forEach { (requestId, transferId) ->
            transfers.find(transferId)?.let { status ->
                operations.computeIfPresent(requestId) { _, old -> old.first to RoomWire.ok(RoomWire.obj(
                    "transfer" to status.id.value, "state" to status.state.name, "failure" to status.failure?.name)) }
            }
        }
        val visibleAt = System.nanoTime()
        val localVisible = JsonArray().apply { workers.values.forEach { worker ->
            worker.timedReport()?.let { report ->
                add(RoomWire.timed(report).apply {
                    addProperty("pid", worker.process?.pid())
                    add("connections", JsonArray().apply {
                        worker.transport().snapshot().orEmpty().forEach { add(RoomWire.connection(it.ref)) }
                    })
                })
            }
        } }
        visible.set(PublishedDirectory(localVisible, visibleAt))
        val clusterDescriptors = directory.rooms().associateBy { it.ref }.toMutableMap()
        workers.values.forEach { worker -> worker.descriptor(now)?.let { clusterDescriptors[it.ref] = it } }
        applicationRooms.set(JsonArray().apply {
            clusterDescriptors.values.forEach { descriptor ->
                add(RoomWire.descriptor(descriptor))
            }
        })
        val remoteDiagnostics = (clusterAgent?.states ?: remoteStates.values.map { it.snapshot() })
            .filter { it.ref.server != config.server }
        roomStates.set(java.util.Collections.unmodifiableList(workers.values.map { it.state.snapshot() } + remoteDiagnostics))
        managementTargets.set(workers.values.map { ManagementTarget(it.ref, it.specId, it.template.backend, it.management) })
        web.publish()
    }
    private fun execute(o: JsonObject): JsonObject {
        val op = o.str("op")
        if (op == "shutdown") { stopping.set(true); return RoomWire.ok() }
        if (op == "room-recommendations") return RoomWire.ok(RoomWire.obj("report" to roomRecommendationReport(catalog)))
        if (op == "room-config") {
            val worker = workers[o.str("spec")] ?: return RoomWire.reject(RoomFailure.NOT_FOUND)
            val resolved = worker.entrySpec ?: return RoomWire.reject(RoomFailure.UNSUPPORTED)
            return RoomWire.ok(RoomWire.obj("spec" to resolved.specId, "schema" to resolved.schema,
                "desiredRevision" to resolved.desiredRevision, "appliedRevision" to worker.entryAppliedRevision,
                "digest" to resolved.effectiveDigest, "applyMode" to resolved.applyMode,
                "state" to entryRoomConfigurationState(worker.stopAt != 0L, worker.hasEntryResources,
                    worker.entryHost?.isClosePending == true, worker.entryHost?.lastFailure, worker.entryHost?.room?.state)).apply {
                add("values", RoomWire.gson.toJsonTree(resolved.effectiveValues))
                add("sources", RoomWire.gson.toJsonTree(resolved.fieldSources))
                add("imports", RoomWire.gson.toJsonTree(resolved.recommendationImports))
            })
        }
        if (op == "transfer-abandon") return when (val result = transfers.abandon(TransferId(o.str("transfer")))) {
            is RoomResult.Value -> RoomWire.ok()
            is RoomResult.Rejected -> RoomWire.reject(result.reason)
            else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
        }
        if (op == "open") {
            val spec = o.str("spec")
            val template = config.rooms.firstOrNull { spec.startsWith("${it.id}-") } ?: return RoomWire.reject(RoomFailure.NOT_FOUND)
            val slot = spec.removePrefix("${template.id}-").toIntOrNull() ?: return RoomWire.reject(RoomFailure.INVALID_ARGUMENT)
            if (slot !in 0 until template.max) return RoomWire.reject(RoomFailure.INVALID_ARGUMENT)
            if (workers[spec]?.let { it.process?.isAlive == true || it.hasEntryResources } == true) return RoomWire.reject(RoomFailure.INVALID_STATE)
            workers.remove(spec)?.close(); disabled.remove(spec)
            val w = Worker(template, slot); workers[spec] = w
            try { w.start() } catch (e: Exception) { w.requestStop(); throw e }
            return RoomWire.ok(RoomWire.ref(w.ref))
        }
        if (op == "transfer") {
            val source = RoomWire.connection(o.getAsJsonObject("source"))
            val id = TransferId(o.str("requestId"))
            val previous = transfers.request(id)
            val key = previous?.route?.compatibility ?: config.rooms.firstOrNull { t -> workers.values.any { it.ref == source.room && it.template == t } }?.compatibility
                ?: return RoomWire.reject(RoomFailure.STALE_ROOM)
            val target = if (o.has("endpoint")) JoinTarget.External(RoomWire.endpoint(o.getAsJsonObject("endpoint")))
                else JoinTarget.Pool(PoolRef(ClusterId(o.get("cluster")?.asString ?: config.server.cluster.value), PoolId(o.str("pool"))))
            return when (val result = transfers.submit(TransferRequest(id, source, RouteRequest(target, key), RequestBudget(Duration.ofSeconds(30))))) {
                is RoomResult.Value -> {
                    if (operations.containsKey(o.str("requestId"))) transferRequests[o.str("requestId")] = id
                    else transfers.releaseWhenSettled(id)
                    RoomWire.ok(RoomWire.obj("transfer" to id.value, "state" to result.value.state.name))
                }
                is RoomResult.Rejected -> RoomWire.reject(result.reason)
                else -> RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
            }
        }
        val target = o.getAsJsonObject("target")?.let(RoomWire::ref)
        val worker = workers.values.firstOrNull { it.ref == target }
        if (worker == null && op == "lookup" && target?.server == config.server) {
            val history = roomHistory[target.instance.value] ?: controlStore.rows("room-history")[target.instance.value]?.also { roomHistory[target.instance.value] = it }
            if (history != null && RoomWire.ref(history.getAsJsonObject("ref")) == target) {
                val proof = AdmissionArchive.read(root.resolve("rooms").resolve(history.str("spec")).resolve("data/admission.sqlite"),target,TransferId(o.str("transfer")))
                return proof?.let(RoomWire::ok) ?: RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
            }
        }
        if (worker == null) return RoomWire.reject(RoomFailure.STALE_ROOM)
        if (op in setOf("reserve", "lookup", "cancel", "drain", "redirect", "message")) {
            // Forward once; caller queries operation ID after uncertain transport results.
            val id = o.str("requestId")
            worker.rpc.awaitCall(op, o, id).whenComplete { reply, error ->
                operations.computeIfPresent(id) { _, old -> old.first to (reply ?: RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)) }
            }
            return RoomWire.reject(RoomFailure.OUTCOME_UNKNOWN)
        }
        if (op in setOf("close", "rebuild")) {
            disabled += worker.specId
            if (op == "rebuild") rebuilding += worker.specId
            worker.requestStop()
            return RoomWire.ok()
        }
        return RoomWire.reject(RoomFailure.UNSUPPORTED)
    }
    private fun transferJson(s: TransferSnapshot) = RoomWire.obj("transfer" to s.id.value,"state" to s.state.name,"failure" to s.failure?.name).apply {
        add("source",RoomWire.connection(s.source)); s.target?.let { add("target",RoomWire.ref(it)) }
    }
    internal fun startControl(): InetSocketAddress {
        server.start()
        return server.address
    }

    fun run(): Int {
        val cleanup = DeploymentCleanup()
        var primary: Throwable? = null
        var registeredHook: Thread? = null
        try {
            nativeServices.prepare(catalog)
            web.start()
            startControl()
            val hook = Thread({ stopping.set(true); stopped.await(30, TimeUnit.SECONDS) }, "deployment-stop")
            Runtime.getRuntime().addShutdownHook(hook)
            registeredHook = hook
            println("[应用] ${config.server} control=${config.bind}:${config.port}")
            while (!stopping.get()) { step(); Thread.sleep(50) }
        } catch (error: Throwable) {
            primary = error
        } finally {
            try {
                cleanup.release { close() }
            } finally {
                stopped.countDown()
                registeredHook?.let { hook ->
                    cleanup.release {
                        try { Runtime.getRuntime().removeShutdownHook(hook) } catch (_: IllegalStateException) { }
                    }
                }
            }
        }
        cleanup.finish(primary)
        return 0
    }
    override fun close() {
        val cleanup = DeploymentCleanup()
        var primary: Throwable? = null
        var workerCleanup: ExecutorService? = null
        try {
            cleanup.release { commandForwarder.close() }
            cleanup.release { web.beginClose() }
            cleanup.release { server.close() }
            workers.values.filter { it.hasEntryResources }.forEach { worker ->
                cleanup.release { worker.requestStop() }
                cleanup.retry({ worker.hasEntryResources }, {
                    nativeServices.drain()
                    worker.step(System.nanoTime())
                }, Duration.ofSeconds(10))
                cleanup.release { worker.close() }
            }
            cleanup.release {
                val executor = Executors.newFixedThreadPool(8).also { workerCleanup = it }
                executor.invokeAll(workers.values.filter { it.template.backend != "PROTOCOL" }
                    .map { worker -> Callable { worker.close() } }).forEach { future -> cleanup.release { future.get() } }
            }
        } catch (error: Throwable) {
            primary = error
        } finally {
            cleanup.release { workerCleanup?.shutdownNow() }
            peers.values.forEach { cleanup.release { it.close() } }
            leases.values.forEach { cleanup.release { it.first.close() } }
            cleanup.finishApplicationClose(nativeServices, web)
            cleanup.release { clusterAgent?.close() }
            cleanup.release { controlStore.close() }
        }
        cleanup.finish(primary)
    }
    companion object {
        private val ORDINARY_ENTRY_SERVICES = RoomComponentDefinition(StandardRoomComponents.ENTRY_SERVICES,
            setOf(StandardRoomCapabilityContracts.ENTRY_ROUTING), setOf(StandardRoomCapabilityContracts.CONNECTION))
        private val ENTRY_SERVICES_DEFINITION = RoomComponentDefinition(StandardRoomComponents.ENTRY_SERVICES,
            setOf(StandardRoomCapabilityContracts.AUTHENTICATION, StandardRoomCapabilityContracts.ENTRY_ROUTING),
            setOf(StandardRoomCapabilityContracts.CONNECTION, StandardRoomCapabilityContracts.CONNECTION_IDENTITY),
            admissionCritical = true)

        fun run(path: Path): Int = try {
            val configuration = DeploymentConfiguration.load(path.toAbsolutePath())
            val root = requireNotNull(ServerDirectory.resolve()) { "Set TSERVER_HOME" }
            DeploymentRuntime(configuration, root).run()
        } catch (e: Exception) { System.err.println("部署失败：${e.javaClass.simpleName}：${e.message}"); 1 }
    }
}

internal fun entryPoolAvailability(
    rooms: List<RoomDescriptor>, cluster: ClusterId, pool: PoolId, compatibility: CompatibilityKey,
): PoolAvailability {
    val candidates = rooms.filter {
        it.spec.role == RoomRole.GAME && it.ref.server.cluster == cluster &&
            pool in it.pools && it.spec.compatibility == compatibility
    }
    val joinableInMatch = candidates.firstNotNullOfOrNull { room ->
        room.endpoint?.takeIf {
            room.lifecycle == RoomLifecycle.READY && room.gamePhase == GamePhase.IN_MATCH &&
                room.admission == AdmissionMode.OPEN && room.capacity.available > 0
        }
    }
    return when {
        candidates.isEmpty() -> PoolAvailability.Missing
        candidates.any { it.acceptsNewPlayers } -> PoolAvailability.Ready
        joinableInMatch != null -> PoolAvailability.Direct(joinableInMatch)
        candidates.all { it.gamePhase == GamePhase.IN_MATCH } -> PoolAvailability.InMatch
        candidates.none { it.capacity.available > 0 } -> PoolAvailability.Full
        else -> PoolAvailability.Busy
    }
}

/** Pure projection; unavailable official/remote diagnostics are never fabricated. */
internal fun roomDiagnosticsResponse(report: RoomDiagnosticsReport, specId: String?, backends: Map<String, String>): JsonObject {
    if (specId == null) return RoomWire.ok(roomDiagnosticsJson(report))
    val backend = backends[specId] ?: return RoomWire.reject(RoomFailure.NOT_FOUND)
    if (backend != "PROTOCOL") return RoomWire.reject(RoomFailure.UNSUPPORTED)
    return RoomWire.ok(roomDiagnosticsJson(RoomDiagnosticsReport(report.availability,
        report.rooms.filter { it.configuration?.specId == specId })))

}

internal fun localProtocolDiagnostics(supported: Boolean, snapshots: List<RoomDiagnosticsSnapshot>): RoomDiagnosticsReport =
    if (supported) RoomDiagnosticsReport(DiagnosticsAvailability.AVAILABLE, snapshots) else RoomDiagnosticsReport.Unsupported
