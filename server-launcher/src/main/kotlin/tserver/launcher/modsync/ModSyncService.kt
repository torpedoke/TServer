package tserver.launcher.modsync

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import tserver.game.EXECUTION_NOT_STARTED
import tserver.game.OperationFailureCode
import tserver.game.OperationRejectionDetail
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.web.transport.JvmHttpDefaults
import tserver.runtime.room.RoomAdmissionLedger
import tserver.room.RoomResult

/**
 * TXJS 现有 relaymod 协议的只读服务器端。
 *
 * - 清单与文件路径完全沿用 `/api/v1/rooms/{key}`、`/api/v1/files/{sha256}`；
 * - Presence 使用 `/api/v1/rooms/{key}/peers/{peer_id}`，原版 TXJS 无需改动；
 * - 额外提供最小 RWList `/servers` 列表，让列表进房产生的 `sid:<server_id>` 能命中本服务；
 * - 不接收 Mod 上传、不信任客户端名称或 User-Agent，也不修改锁步协议。
 */
internal class ModSyncService(
    private val configuration: ModSyncConfiguration,
    private val gamePort: Int,
    private val cache: Path,
    private val clock: () -> Long = System::nanoTime,
    private val preparedContent: PreparedContent? = null,
) : AutoCloseable {
    private data class Room(
        val scope: String,
        val status: String,
        val gameVersion: String,
        val hostUnitsChecksum: Long?,
        val lobby: Boolean,
        /** 打包完成前也要让客户端看到“有 Mod”，避免它把空清单当成原版房直接进。 */
        val pendingNames: List<String> = emptyList(),
        val mods: List<SyncArtifact> = emptyList(),
        val packError: PackError? = null,
    )

    /** 只公开本服务定义的稳定分类；源校验/IO 异常可能包含本机路径。 */
    private enum class PackError(val code: String, val diagnostic: String) {
        MOD_COUNT_EXCEEDED("mod_count_exceeded", "启用 Mod 数量超限（最多 64 个）"),
        INVALID_MOD_NAME("invalid_mod_name", "无效 Mod 显示名"),
        DUPLICATE_MOD_NAME("duplicate_mod_name", "启用 Mod 显示名重复，无法生成同步清单"),
        TOTAL_SIZE_EXCEEDED("total_size_exceeded", "模组传输总大小超限"),
        PACK_FAILED("pack_failed", "Mod 同步工件准备失败"),
    }

    private class PackRejected(val failure: PackError) : RuntimeException(failure.diagnostic)

    private data class Peer(
        val id: String,
        val secret: String,
        val ip: String,
        val name: String,
        val phase: String,
        val currentModName: String,
        val currentBytes: Long,
        val currentTotal: Long,
        val modIndex: Int,
        val modCount: Int,
        val updatedAt: String,
        var touched: Long,
    )

    /** Presence 可过期，但已放行的游戏连接必须一直受到开局门控。 */
    private data class AdmittedConnection(val peerId: String, val secret: String, val name: String, val ip: String) {
        fun matches(peer: Peer): Boolean = peerId == peer.id && secret == peer.secret && name == peer.name && ip == peer.ip
    }

    private data class PendingSync(
        val presences: Int = 0,
        val connections: List<String> = emptyList(),
        val reservations: Int = 0,
    ) {
        val total: Int get() = presences + connections.size + reservations
        val blocker: String? get() = when {
            presences > 0 -> SYNC_PRESENCE
            connections.isNotEmpty() -> SYNC_CONNECTION
            reservations > 0 -> SYNC_RESERVED
            else -> null
        }
    }

    private class PeerForbidden : RuntimeException()

    internal data class PeerUpdate(
        val displayName: String,
        val phase: String,
        val currentModName: String = "",
        val currentBytes: Long = 0,
        val currentTotal: Long = 0,
        val modIndex: Int = 0,
        val modCount: Int = 0,
    )

    internal data class PeerResult(val created: Boolean, val peerSecret: String?, val peer: PeerView)
    internal data class PeerView(
        val peerId: String,
        val displayName: String,
        val phase: String,
        val currentModName: String,
        val currentBytes: Long,
        val currentTotal: Long,
        val modIndex: Int,
        val modCount: Int,
        val updatedAt: String,
        val ip: String?,
    )

    private val mutex = Any()
    private val gson = Gson()
    private val closed = AtomicBoolean()
    private val serverId = configuration.serverId.removePrefix("sid:")
        .ifBlank { UUID.randomUUID().toString().replace("-", "") }
    private val roomKey = "sid:$serverId"
    private val advertiseHost = configuration.advertiseHost.ifBlank(::detectAdvertiseHost)
    private val gameEndpoint = endpoint(advertiseHost, gamePort)
    private val connectEndpoint = endpoint(advertiseHost, configuration.connectPort ?: gamePort)
    private val packer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "tserver-modsync-pack").apply { isDaemon = true }
    }
    private val httpWorkers = ThreadPoolExecutor(
        2, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        { task -> Thread(task, "tserver-modsync-http").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    // 慢速文件响应不占控制面线程，避免下载耗尽线程后 Presence 心跳超时。
    private val downloads = ThreadPoolExecutor(
        4, 4, 0, TimeUnit.SECONDS, ArrayBlockingQueue(8),
        { task -> Thread(task, "tserver-modsync-download").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy(),
    )
    private var server: HttpServer? = null
    @Volatile private var listeningPort = configuration.port
    private var room: Room? = null
    private var contentSnapshot: DirectContentArtifact? = null
    private var startingKey: String? = null
    private var roomSecret = randomSecret()
    private var lastBlockedLog: Long? = null
    private val peers = linkedMapOf<String, Peer>()
    private val admitted = java.util.IdentityHashMap<Any, AdmittedConnection>()
    private val ownedFiles = java.util.concurrent.ConcurrentHashMap.newKeySet<Path>()
    @Volatile private var packing = false
    @Volatile private var admissionLedger: RoomAdmissionLedger? = null
    internal data class ResumeStatus(val scope: String?, val serverInstance: String, val phase: String, val available: Boolean)
    internal interface ResumeProvider {
        fun status(): ResumeStatus
        fun issue(scope: String, admittedSyncToken: String): RoomResult<DirectModSyncProtocol.ResumeGrant>
        fun check(scope: String, secret: String, attemptNonce: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> =
            RoomResult.Rejected(tserver.room.RoomFailure.UNSUPPORTED)
    }
    @Volatile private var resumeProvider: ResumeProvider? = null
    fun attachResume(provider: ResumeProvider?) { resumeProvider = provider }
    fun attachAdmission(ledger: RoomAdmissionLedger?) { admissionLedger = ledger }
    fun syncPending(): Int = synchronized(mutex) { pendingSync().total }

    fun start(): InetSocketAddress? = synchronized(mutex) {
        if (!configuration.enabled || !configuration.httpEnabled) return null
        check(!closed.get())
        check(server == null)
        JvmHttpDefaults.applyOnce()
        val http = HttpServer.create(InetSocketAddress(configuration.bindAddress, configuration.port), 32)
        try {
            http.executor = httpWorkers
            http.createContext("/") { exchange ->
                var closeHere = true
                try {
                    closeHere = !handle(exchange)
                } catch (_: IllegalArgumentException) {
                    runCatching { json(exchange, 400, mapOf("error" to "invalid_request")) }
                } catch (_: PeerForbidden) {
                    runCatching { json(exchange, 403, mapOf("error" to "forbidden")) }
                } catch (_: com.google.gson.JsonParseException) {
                    runCatching { json(exchange, 400, mapOf("error" to "invalid_json")) }
                } catch (error: Exception) {
                    if (!closed.get()) System.err.println("[ModSync] 请求失败：${error.javaClass.simpleName}")
                    runCatching { json(exchange, 500, mapOf("error" to "internal_error")) }
                } finally {
                    if (closeHere) exchange.close()
                }
            }
            http.start()
            server = http
            listeningPort = http.address.port
            if (configuration.advertiseHost.isBlank()) {
                System.out.println(
                    "[ModSync] advertise_host 自动选择 $advertiseHost；若客户端不可达请显式配置 mods.sync.advertise_host"
                )
            }
            http.address
        } catch (error: Throwable) {
            http.stop(0)
            throw error
        }
    }

    fun endpoint(): String = "http://${endpoint(advertiseHost, listeningPort)}"

    fun roomKey(): String = roomKey

    /** Called by the independent game-port IO worker after prefix classification. */
    fun serveDirect(socket: java.net.Socket) = DirectModSyncProtocol.serve(socket) {
        synchronized(mutex) {
            if (closed.get() || !configuration.enabled) null
            else room?.let { DirectSyncRoom(it.scope, it.status, it.gameVersion,
                it.lobby && startingKey != roomKey, it.hostUnitsChecksum, it.mods, content = preparedContent?.artifact) }
        }
    }
    fun serveDirectV2(socket: java.net.Socket) = DirectModSyncProtocol.serveV2(socket, {
        synchronized(mutex) {
            if (closed.get() || !configuration.enabled) null
            else room?.let { DirectSyncRoom(it.scope, it.status, it.gameVersion,
                it.lobby && startingKey != roomKey, it.hostUnitsChecksum, it.mods, content = preparedContent?.artifact) }
        }
    }, object : DirectModSyncProtocol.LeaseAuthority {
        override fun reserve(scope: String, token: String) = admissionLedger?.reserveSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
        override fun renew(scope: String, token: String) = admissionLedger?.renewSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_FOUND)
        override fun release(scope: String, token: String) = admissionLedger?.releaseSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_FOUND)
    })

    fun serveDirectV3(socket: java.net.Socket) = DirectModSyncProtocol.serveV3(socket, {
        // Copy authority facts before taking the content mutex; no engine/IO runs under either lock.
        val provider = resumeProvider
        val resume = provider?.status()
        synchronized(mutex) {
            if (closed.get() || !configuration.enabled) null
            else room?.let {
                val lobby = it.lobby && startingKey != roomKey
                val phase = if (resume?.scope == it.scope && resume.available && (resume.phase == "lobby") == lobby)
                    resume.phase else "unavailable"
                DirectSyncRoom(it.scope, it.status, it.gameVersion, lobby, it.hostUnitsChecksum, it.mods,
                    resume?.serverInstance.orEmpty(), phase, if (provider == null) 0 else 1, content = preparedContent?.artifact)
            }
        }
    }, object : DirectModSyncProtocol.LeaseAuthority {
        override fun reserve(scope: String, token: String) = admissionLedger?.reserveSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
        override fun renew(scope: String, token: String) = admissionLedger?.renewSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_FOUND)
        override fun release(scope: String, token: String) = admissionLedger?.releaseSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_FOUND)
    }, DirectModSyncProtocol.ResumeAuthority { scope, token ->
        if (closed.get() || !configuration.enabled) RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
        else resumeProvider?.issue(scope, token) ?: RoomResult.Rejected(tserver.room.RoomFailure.UNSUPPORTED)
    })

    fun serveDirectV4(socket: java.net.Socket) = DirectModSyncProtocol.serveV4(socket, {
        val provider = resumeProvider
        val resume = provider?.status()
        synchronized(mutex) {
            if (closed.get() || !configuration.enabled) null else room?.let {
                val lobby = it.lobby && startingKey != roomKey
                val phase = if (resume?.scope == it.scope && resume.available && (resume.phase == "lobby") == lobby) resume.phase else "unavailable"
                DirectSyncRoom(it.scope, it.status, it.gameVersion, lobby, it.hostUnitsChecksum, it.mods,
                    resume?.serverInstance.orEmpty(), phase, if (provider == null) 0 else 3, contentSnapshot)
            }
        }
    }, object : DirectModSyncProtocol.LeaseAuthority {
        override fun reserve(scope: String, token: String) = admissionLedger?.reserveSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
        override fun reserveContent(scope: String, token: String, revision: String) = if (!readyContent(scope, revision))
            RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY) else
            admissionLedger?.reserveSync(scope, token, 4, revision.ifEmpty { null }) ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
        override fun contentReady(scope: String, token: String, revision: String) = if (!readyContent(scope, revision))
            RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY) else
            admissionLedger?.markContentReady(scope, token, revision) ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
        override fun renew(scope: String, token: String) = admissionLedger?.renewSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_FOUND)
        override fun release(scope: String, token: String) = admissionLedger?.releaseSync(scope, token)
            ?: RoomResult.Rejected(tserver.room.RoomFailure.NOT_FOUND)
    }, object : DirectModSyncProtocol.ResumeAuthority {
        override fun issue(scope: String, admittedSyncToken: String) =
            if (closed.get() || !configuration.enabled) RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
            else resumeProvider?.issue(scope, admittedSyncToken) ?: RoomResult.Rejected(tserver.room.RoomFailure.UNSUPPORTED)
        override fun check(scope: String, secret: String, attemptNonce: String) =
            if (closed.get() || !configuration.enabled) RoomResult.Rejected(tserver.room.RoomFailure.NOT_READY)
            else resumeProvider?.check(scope, secret, attemptNonce) ?: RoomResult.Rejected(tserver.room.RoomFailure.UNSUPPORTED)
    })

    private fun readyContent(scope: String, revision: String): Boolean = synchronized(mutex) {
        !closed.get() && room?.let { it.scope == scope && it.status == "ready" && it.hostUnitsChecksum != null &&
            preparedContent?.revision.orEmpty() == revision } == true
    }

    /** 宿主循环只捕获事实，资源验证和打包在独立IO工作者执行。 */
    fun observe(
        scope: String?,
        lobby: Boolean,
        sources: List<SyncSource>?,
        hostUnitsChecksum: Long?,
        gameVersion: String = GAME_VERSION,
    ) {
        if (!configuration.enabled || closed.get()) return
        admissionLedger?.publishSyncScope(scope)
        val toPack: Pair<String, List<SyncSource>>? = synchronized(mutex) {
            prunePeers()
            if (scope == null || sources == null) {
                room = null
                startingKey = null
                peers.clear()
                admitted.clear()
                return
            }
            val current = room
            if (current == null || current.scope != scope) {
                room = Room(
                    scope = scope,
                    status = "preparing",
                    gameVersion = gameVersion,
                    hostUnitsChecksum = hostUnitsChecksum,
                    lobby = lobby && startingKey != roomKey,
                    pendingNames = sources.map { it.name }.sorted(),
                )
                startingKey = null
                peers.clear()
                admitted.clear()
                roomSecret = randomSecret()
            } else {
                room = current.copy(
                    gameVersion = gameVersion,
                    hostUnitsChecksum = hostUnitsChecksum ?: current.hostUnitsChecksum,
                    lobby = if (startingKey == roomKey) false else lobby,
                    pendingNames = if (current.mods.isEmpty()) sources.map { it.name }.sorted() else emptyList(),
                )
            }
            val effective = requireNotNull(room)
            if (effective.status == "error") {
                // 内容在一个房间代次内固定；空列表也不能清除失败，下一次开房才重试。
                null
            } else if (preparedContent != null && effective.status == "ready") {
                null
            } else if (sources.isEmpty() && preparedContent == null) {
                room = effective.copy(status = "ready", pendingNames = emptyList())
                null
            } else if (effective.hostUnitsChecksum == null) {
                room = effective.copy(status = "preparing")
                null
            } else if (effective.mods.isNotEmpty() || packing) {
                null
            } else {
                room = effective.copy(pendingNames = sources.map { it.name }.sorted())
                packing = true
                scope to sources.toList()
            }
        }
        if (toPack != null) submitPack(toPack.first, toPack.second)
    }

    private fun submitPack(scope: String, sources: List<SyncSource>) {
        try {
            packer.execute {
                val artifacts = mutableListOf<SyncArtifact>()
                try {
                    if (preparedContent != null) {
                        sources.forEach { it.verify() }
                        preparedContent.verifyLoaded(sources.associate { it.directory.fileName.toString() to it.directory })
                        // The worker is single-threaded. Reuse the snapshot while this service owns the revision.
                        val snapshot = contentSnapshot ?: preparedContent.snapshotArtifact(cache).also { ownedFiles.add(it.file.file) }
                        synchronized(mutex) {
                            if (!closed.get() && room?.scope == scope) {
                                contentSnapshot = snapshot
                                room = room!!.copy(status = "ready", pendingNames = emptyList(), mods = emptyList())
                            }
                        }
                        return@execute
                    }
                    if (sources.size > 64) throw PackRejected(PackError.MOD_COUNT_EXCEEDED)
                    if (sources.any {
                        it.name.isBlank() || it.name.length > 512 || it.name.any(Char::isISOControl)
                    }) throw PackRejected(PackError.INVALID_MOD_NAME)
                    if (sources.map { it.name }.distinct().size != sources.size) {
                        // TXJS 使用原始 name 匹配 Mod；拒绝歧义，不自动重命名。
                        throw PackRejected(PackError.DUPLICATE_MOD_NAME)
                    }
                    var total = 0L
                    sources.sortedBy { it.name }.forEach { source ->
                        val artifact = ModSyncArtifact.prepare(source, cache, configuration.maxModBytes)
                        ownedFiles.add(artifact.file)
                        artifacts += artifact
                        total += artifact.size
                        if (total > configuration.maxTotalBytes) {
                            throw PackRejected(PackError.TOTAL_SIZE_EXCEEDED)
                        }
                    }
                    synchronized(mutex) {
                        if (!closed.get() && room?.scope == scope) {
                            room = room!!.copy(
                                status = "ready", pendingNames = emptyList(), mods = artifacts.toList(), packError = null,
                            )
                        }
                    }
                    System.out.println(
                        "[ModSync] 清单已就绪：room=$roomKey，${artifacts.size} 个 Mod，$total 字节"
                    )
                } catch (error: Exception) {
                    val failure = (error as? PackRejected)?.failure ?: PackError.PACK_FAILED
                    synchronized(mutex) {
                        if (room?.scope == scope) room = room!!.copy(status = "error", packError = failure)
                    }
                    if (!closed.get()) System.err.println("[ModSync] 准备失败：${failure.code}（${failure.diagnostic}）")
                } finally {
                    val retained = synchronized(mutex) {
                        buildSet {
                            if (room?.scope == scope) room?.mods?.forEach { add(it.file) }
                            contentSnapshot?.let { add(it.file.file) }
                        }
                    }
                    ownedFiles.filter { it !in retained }.forEach { file ->
                        runCatching { Files.deleteIfExists(file) }.onSuccess { ownedFiles.remove(file) }
                    }
                    packing = false
                }
            }
        } catch (error: RejectedExecutionException) {
            synchronized(mutex) {
                packing = false
                if (room?.scope == scope) room = room!!.copy(status = "error", packError = PackError.PACK_FAILED)
            }
            if (!closed.get()) throw error
        }
    }

    /** 加入者 `joining/waiting/downloading/applying` 时允许原版包 110 校验和暂时不一致。 */
    fun allowsChecksumMismatch(connection: Any, name: String?, ip: String?): Boolean = synchronized(mutex) {
        if (preparedContent != null) return false
        prunePeers()
        val current = room ?: return false
        if (!current.lobby || startingKey == roomKey) return false
        val peerName = name?.trim().orEmpty()
        val clientIp = normalizeIp(ip) ?: return false
        // 同名同 IP 的多个 Presence 无法安全区分；一个 peer 也不能同时认领两个连接。
        val peer = peers.values.singleOrNull {
            it.phase != PHASE_SYNCED && it.name == peerName && it.ip == clientIp
        } ?: return false
        if (admitted.entries.any { (other, value) -> other !== connection && value.peerId == peer.id }) return false
        admitted[connection] = AdmittedConnection(peer.id, peer.secret, peer.name, peer.ip)
        true
    }

    /** 官方连接关闭回调，不依赖昵称，也不删除可能正在重连的 Presence。 */
    fun connectionClosed(connection: Any) = synchronized(mutex) { admitted.remove(connection); Unit }

    /** 同步状态门控；准入的原子开局边界只由外层 StartAdmissionGuard 持有，不能重复 beginStart。 */
    fun guardStart(start: () -> OperationResult): OperationResult {
        val guarded = synchronized(mutex) {
            val current = room
            if (current == null || !current.lobby) return@synchronized false
            val pending = pendingSync()
            val blocker = pending.blocker
            if (blocker != null) {
                val now = clock()
                if (lastBlockedLog?.let { now - it < TimeUnit.SECONDS.toNanos(5) } != true) {
                    System.out.println(
                        "[ModSync] 暂缓开局：未完成 Presence=${pending.presences}" +
                            "，等待 Presence 确认的连接=${pending.connections.size}，同步预约=${pending.reservations}"
                    )
                    lastBlockedLog = now
                }
                return OperationResult.Rejected(RejectReason.INVALID_STATE, OperationRejectionDetail(
                    OperationFailureCode.MOD_SYNC_PENDING, "mod-sync",
                    mapOf(EXECUTION_NOT_STARTED to "true", "pending" to pending.total.toString(), "blocker" to blocker),
                ))
            }
            startingKey = roomKey
            room = current.copy(lobby = false)
            true
        }
        if (!guarded) return start()
        var accepted = false
        try {
            return start().also { accepted = it == OperationResult.Accepted }
        } finally {
            synchronized(mutex) {
                if (startingKey == roomKey) startingKey = null
                if (!accepted) room = room?.copy(lobby = true)
            }
        }
    }

    internal fun upsertPeer(
        key: String,
        peerId: String,
        update: PeerUpdate,
        suppliedSecret: String?,
        ip: String?,
    ): PeerResult? = synchronized(mutex) {
        prunePeers()
        val current = room ?: return null
        if (key != roomKey || !current.lobby || current.status == "error") return null
        require(peerId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "peer_id 无效" }
        val name = update.displayName.trim()
        require(name.length in 1..64 && name.none(Char::isISOControl)) { "display_name 无效" }
        require(update.phase in PHASES) { "phase 无效" }
        require(update.currentModName.length <= 512 && update.currentModName.none(Char::isISOControl)) {
            "current_mod_name 无效"
        }
        require(update.currentBytes in 0..MAX_PROGRESS && update.currentTotal in 0..MAX_PROGRESS &&
            update.modIndex in 0..MAX_INDEX && update.modCount in 0..MAX_INDEX) { "进度字段无效" }
        val clientIp = normalizeIp(ip) ?: return null
        val now = clock()
        val existing = peers[peerId]
        if (existing != null) {
            require(existing.ip == clientIp) { "peer IP 不一致" }
            if (!secretEquals(existing.secret, suppliedSecret)) throw PeerForbidden()
            val updated = existing.copy(
                name = name,
                phase = update.phase,
                currentModName = update.currentModName,
                currentBytes = update.currentBytes,
                currentTotal = update.currentTotal,
                modIndex = update.modIndex,
                modCount = update.modCount,
                updatedAt = Instant.now().toString(),
                touched = now,
            )
            peers[peerId] = updated
            if (updated.phase == PHASE_SYNCED) releaseSyncedConnections(updated)
            if (existing.phase != updated.phase) {
                System.out.println("[ModSync] ${updated.name}: ${existing.phase} -> ${updated.phase}")
            }
            PeerResult(false, null, view(updated))
        } else {
            require(peers.size < MAX_PEERS && peers.values.count { it.ip == clientIp } < MAX_PEERS_PER_IP) {
                "peer 数量超限"
            }
            // 心跳超时或 DELETE 后，只有原 secret 才能恢复与游戏连接绑定的 Presence。
            val reserved = admitted.values.firstOrNull { it.peerId == peerId }
            if (reserved != null && (!secretEquals(reserved.secret, suppliedSecret) ||
                    reserved.ip != clientIp || reserved.name != name)) throw PeerForbidden()
            val created = Peer(
                id = peerId,
                secret = reserved?.secret ?: randomSecret(),
                ip = clientIp,
                name = name,
                phase = update.phase,
                currentModName = update.currentModName,
                currentBytes = update.currentBytes,
                currentTotal = update.currentTotal,
                modIndex = update.modIndex,
                modCount = update.modCount,
                updatedAt = Instant.now().toString(),
                touched = now,
            )
            peers[peerId] = created
            if (created.phase == PHASE_SYNCED && reserved != null) releaseSyncedConnections(created)
            System.out.println("[ModSync] ${created.name}: new peer ${created.phase}")
            PeerResult(true, created.secret, view(created))
        }
    }

    private fun releaseSyncedConnections(peer: Peer) {
        admitted.entries.removeIf { (_, connection) -> connection.matches(peer) }
    }

    internal fun deletePeer(key: String, peerId: String, peerSecret: String?, roomSecret: String?): Boolean =
        synchronized(mutex) {
            if (key != roomKey) return false
            val peer = peers[peerId] ?: return true
            when {
                roomSecret != null && secretEquals(this.roomSecret, roomSecret) -> peers.remove(peerId)
                secretEquals(peer.secret, peerSecret) -> peers.remove(peerId)
                else -> return false
            }
            true
        }

    internal fun clearPeers(key: String, roomSecret: String): Boolean = synchronized(mutex) {
        if (key != roomKey || !secretEquals(this.roomSecret, roomSecret)) return false
        peers.clear()
        true
    }

    internal fun peers(key: String, roomSecret: String?, peerSecret: String?): List<PeerView>? =
        synchronized(mutex) {
            prunePeers()
            if (key != roomKey) return null
            val host = roomSecret != null && secretEquals(this.roomSecret, roomSecret)
            val peerView = !host && peerSecret != null && peers.values.any { secretEquals(it.secret, peerSecret) }
            if (!host && !peerView) return null
            peers.values.map { view(it, includeIp = host) }
        }

    /** 供本机调试页/控制台读取，不包含任何 secret。 */
    fun status(): Map<String, Any?> = synchronized(mutex) {
        val pending = pendingSync()
        val current = room
        linkedMapOf<String, Any?>(
            "enabled" to configuration.enabled,
            "server_id" to serverId,
            "room_key" to roomKey,
            "game_endpoint" to gameEndpoint,
            "connect_endpoint" to connectEndpoint,
            "room_name" to configuration.roomName,
            "status" to current?.status,
            "lobby" to current?.lobby,
            "host_units_checksum" to current?.hostUnitsChecksum,
            "mods" to current?.mods?.map { it.descriptor() }.orEmpty(),
            "peers" to peers.values.map {
                mapOf(
                    "display_name" to it.name,
                    "phase" to it.phase,
                    "current_mod_name" to it.currentModName,
                    "current_bytes" to it.currentBytes,
                    "current_total" to it.currentTotal,
                    "mod_index" to it.modIndex,
                    "mod_count" to it.modCount,
                    "updated_at" to it.updatedAt,
                )
            },
            "sync_pending" to pending.total,
            "sync_blockers" to mapOf(
                SYNC_PRESENCE to pending.presences,
                SYNC_CONNECTION to pending.connections.size,
                SYNC_RESERVED to pending.reservations,
            ),
            "pending_connections" to admitted.values.map { mapOf("display_name" to it.name) },
            "client_config" to mapOf(
                "roomListApiUrls" to endpoint(),
                "modSyncApiUrls" to endpoint(),
                "join" to "从该列表进入房间；原版 TXJS 会用 sid 查询房间清单",
            ),
        ).apply {
            current?.packError?.let { put("error_code", it.code) }
        }
    }

    /** Called under mutex. Count each connection without a matching, unfinished Presence separately. */
    private fun pendingSync(): PendingSync {
        prunePeers()
        if (room?.lobby != true) return PendingSync()
        val connections = admitted.values.mapNotNull { connection ->
            val peer = peers[connection.peerId]
            connection.name.takeUnless { peer != null && peer.phase != PHASE_SYNCED && connection.matches(peer) }
        }
        return PendingSync(
            presences = peers.values.count { it.phase != PHASE_SYNCED },
            connections = connections,
            // Admission owns the lifecycle and the finer-grained reasons for Direct leases.
            reservations = admissionLedger?.syncPendingCount() ?: 0,
        )
    }

    private fun prunePeers() {
        val now = clock()
        peers.entries.removeIf { (_, peer) -> now - peer.touched > PEER_TTL }
    }

    private fun handle(e: HttpExchange): Boolean {
        if (closed.get()) {
            json(e, 503, mapOf("error" to "stopping"))
            return false
        }
        val path = e.requestURI.path
        if (preparedContent != null && path.startsWith("/api/")) {
            json(e, 409, mapOf("error" to "upgrade_required")); return false
        }
        require(path.length <= 512 && '\u0000' !in path)
        if (path == "/health" && e.requestMethod == "GET") {
            json(e, 200, mapOf("code" to 0, "data" to mapOf(
                "status" to "ok",
                "allow_custom_name" to false,
            )))
            return false
        }
        if (configuration.publicList && path == "/servers/room-types" && e.requestMethod == "GET") {
            json(e, 200, mapOf("code" to 0, "data" to mapOf("room_types" to listOf("模组同步", "默认"))))
            return false
        }
        if (configuration.publicList && path == "/servers" && e.requestMethod == "GET") {
            json(e, 200, mapOf("code" to 0, "data" to serverList()))
            return false
        }
        if (path == "/tserver/modsync/status" && e.requestMethod == "GET") {
            json(e, 200, status())
            return false
        }
        if (!path.startsWith("/api/v1/")) {
            json(e, 404, mapOf("error" to "not_found"))
            return false
        }
        val parts = path.removePrefix("/api/v1/").split('/')
        return when {
            parts.size == 2 && parts[0] == "rooms" && e.requestMethod == "GET" ->
                manifest(e, parts[1])
            parts.size == 4 && parts[0] == "rooms" && parts[2] == "peers" ->
                peerById(e, parts[1], parts[3])
            parts.size == 3 && parts[0] == "rooms" && parts[2] == "peers" ->
                peerList(e, parts[1])
            parts.size == 2 && parts[0] == "files" && e.requestMethod in setOf("GET", "HEAD") ->
                file(e, parts[1])
            else -> {
                json(e, 404, mapOf("error" to "not_found"))
                false
            }
        }
    }

    private fun manifest(e: HttpExchange, key: String): Boolean {
        val current = synchronized(mutex) { room }
        if (current == null || key != roomKey) {
            json(e, 404, mapOf("error" to "room_not_found"))
            return false
        }
        if (current.status == "error") {
            json(e, 503, mapOf(
                "error" to "manifest_unavailable",
                "error_code" to (current.packError ?: PackError.PACK_FAILED).code,
            ))
            return false
        }
        val descriptors = if (current.mods.isNotEmpty()) current.mods.map { it.descriptor() } else {
            current.pendingNames.map { name ->
                mapOf("name" to name, "size" to 0L, "sha256" to "0".repeat(64))
            }
        }
        val body = linkedMapOf<String, Any>(
            "status" to current.status,
            "game_version" to current.gameVersion,
            "mods" to descriptors,
        )
        current.hostUnitsChecksum?.let { body["host_units_checksum"] = it }
        json(e, 200, body)
        return false
    }

    private fun peerById(e: HttpExchange, key: String, peerId: String): Boolean {
        when (e.requestMethod) {
            "PUT" -> {
                val body = body(e)
                val update = PeerUpdate(
                    displayName = string(body, "display_name"),
                    phase = string(body, "phase"),
                    currentModName = optionalString(body, "current_mod_name"),
                    currentBytes = optionalLong(body, "current_bytes"),
                    currentTotal = optionalLong(body, "current_total"),
                    modIndex = optionalInt(body, "mod_index"),
                    modCount = optionalInt(body, "mod_count"),
                )
                val result = upsertPeer(
                    key, peerId, update,
                    e.requestHeaders.getFirst(HEADER_PEER_SECRET),
                    e.remoteAddress.address.hostAddress,
                )
                if (result == null) {
                    json(e, 409, mapOf("error" to "peer_not_accepted"))
                } else {
                    val data = linkedMapOf<String, Any>(
                        "peer_id" to result.peer.peerId,
                        "display_name" to result.peer.displayName,
                        "phase" to result.peer.phase,
                        "current_mod_name" to result.peer.currentModName,
                        "current_bytes" to result.peer.currentBytes,
                        "current_total" to result.peer.currentTotal,
                        "mod_index" to result.peer.modIndex,
                        "mod_count" to result.peer.modCount,
                        "updated_at" to result.peer.updatedAt,
                    )
                    result.peerSecret?.let { data["peer_secret"] = it }
                    json(e, if (result.created) 201 else 200, data)
                }
                return false
            }
            "DELETE" -> {
                val accepted = deletePeer(
                    key, peerId,
                    e.requestHeaders.getFirst(HEADER_PEER_SECRET),
                    e.requestHeaders.getFirst(HEADER_ROOM_SECRET),
                )
                if (!accepted) json(e, 403, mapOf("error" to "forbidden"))
                else json(e, 200, mapOf("ok" to true))
                return false
            }
            else -> {
                json(e, 405, mapOf("error" to "method_not_allowed"))
                return false
            }
        }
    }

    private fun peerList(e: HttpExchange, key: String): Boolean {
        when (e.requestMethod) {
            "GET" -> {
                val list = peers(
                    key,
                    e.requestHeaders.getFirst(HEADER_ROOM_SECRET),
                    e.requestHeaders.getFirst(HEADER_PEER_SECRET),
                )
                if (list == null) json(e, 403, mapOf("error" to "forbidden"))
                else json(e, 200, mapOf("peers" to list.map(::peerJson)))
                return false
            }
            "DELETE" -> {
                val secret = e.requestHeaders.getFirst(HEADER_ROOM_SECRET)
                val accepted = secret != null && clearPeers(key, secret)
                if (!accepted) json(e, 403, mapOf("error" to "forbidden"))
                else json(e, 200, mapOf("ok" to true))
                return false
            }
            else -> {
                json(e, 405, mapOf("error" to "method_not_allowed"))
                return false
            }
        }
    }

    private fun peerJson(peer: PeerView): Map<String, Any?> = linkedMapOf<String, Any?>(
        "peer_id" to peer.peerId,
        "display_name" to peer.displayName,
        "phase" to peer.phase,
        "current_mod_name" to peer.currentModName,
        "current_bytes" to peer.currentBytes,
        "current_total" to peer.currentTotal,
        "mod_index" to peer.modIndex,
        "mod_count" to peer.modCount,
        "updated_at" to peer.updatedAt,
        "ip" to peer.ip,
    ).filterValues { it != null }

    private fun serverList(): Map<String, Any> {
        val (current, ledger) = synchronized(mutex) { room to admissionLedger }
        val capacity = current?.takeIf { it.lobby }?.let { ledger?.publishedSyncCapacity(it.scope) }
        val entries = if (current == null || !current.lobby) emptyList() else listOf(
            linkedMapOf(
                "name" to configuration.roomName,
                "ip" to connectEndpoint,
                "needpass" to false,
                "mapname" to "",
                "roomtype" to if (current.mods.isEmpty() && current.pendingNames.isEmpty()) "默认" else "模组同步",
                "max_players" to (capacity?.limit ?: 0),
                "current_players" to (capacity?.occupied ?: 0),
                "required_mod" to gson.toJson(
                    (if (current.mods.isNotEmpty()) current.mods.map { it.name } else current.pendingNames)
                        .map { mapOf("modName" to it) },
                ),
                "available" to if (capacity == null || current.status == "error") "0" else "1",
                "server_id" to serverId,
            )
        )
        return linkedMapOf(
            "total" to entries.size,
            "page" to 1,
            "page_size" to 100,
            "list" to entries,
        )
    }

    private fun file(e: HttpExchange, hash: String): Boolean {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        val current = synchronized(mutex) { room }
        val mod = current?.mods?.firstOrNull { it.sha256 == hash }
        if (current == null || current.status != "ready" || mod == null) {
            json(e, 404, mapOf("error" to "file_not_found"))
            return false
        }
        try {
            downloads.execute {
                try {
                    sendFile(e, mod)
                } catch (_: Exception) {
                    runCatching { json(e, 500, mapOf("error" to "download_failed")) }
                } finally {
                    e.close()
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            json(e, 503, mapOf("error" to "download_busy"))
            return false
        }
    }

    private fun body(e: HttpExchange): JsonObject {
        require(e.requestHeaders.getFirst("Content-Type")?.startsWith("application/json") == true)
        val data = e.requestBody.readNBytes(MAX_JSON_BYTES + 1)
        require(data.size <= MAX_JSON_BYTES)
        val parsed = JsonParser.parseString(data.toString(Charsets.UTF_8))
        require(parsed.isJsonObject)
        return parsed.asJsonObject
    }

    private fun string(body: JsonObject, name: String): String {
        val value = body.get(name)
        require(value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }

    private fun optionalString(body: JsonObject, name: String): String {
        val value = body.get(name) ?: return ""
        require(value.isJsonPrimitive && value.asJsonPrimitive.isString)
        return value.asString
    }

    private fun optionalLong(body: JsonObject, name: String): Long {
        val value = body.get(name) ?: return 0L
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return value.asLong
    }

    private fun optionalInt(body: JsonObject, name: String): Int {
        val value = body.get(name) ?: return 0
        require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber)
        return value.asInt
    }

    private fun json(e: HttpExchange, status: Int, data: Any) {
        e.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        e.responseHeaders.set("Cache-Control", "no-store")
        e.responseHeaders.set("X-Content-Type-Options", "nosniff")
        e.responseHeaders.set("Connection", "close")
        val bytes = gson.toJson(data).toByteArray(Charsets.UTF_8)
        e.sendResponseHeaders(status, bytes.size.toLong())
        e.responseBody.use { it.write(bytes) }
    }

    private fun sendFile(e: HttpExchange, mod: SyncArtifact) {
        var first = 0L
        var last = mod.size - 1
        val range = e.requestHeaders.getFirst("Range")
        if (range != null) {
            val match = Regex("bytes=([0-9]{1,12})-([0-9]{0,12})").matchEntire(range)
            if (match == null) {
                e.responseHeaders.set("Content-Range", "bytes */${mod.size}")
                json(e, 416, mapOf("error" to "range"))
                return
            }
            first = match.groupValues[1].toLong()
            last = match.groupValues[2].takeIf { it.isNotEmpty() }?.toLong()?.coerceAtMost(last) ?: last
            if (first > last || first >= mod.size) {
                e.responseHeaders.set("Content-Range", "bytes */${mod.size}")
                json(e, 416, mapOf("error" to "range"))
                return
            }
        }
        e.responseHeaders.set("Content-Type", "application/octet-stream")
        e.responseHeaders.set("Accept-Ranges", "bytes")
        e.responseHeaders.set("ETag", "\"${mod.sha256}\"")
        e.responseHeaders.set("X-Content-Type-Options", "nosniff")
        e.responseHeaders.set("Connection", "close")
        val size = last - first + 1
        if (range != null) e.responseHeaders.set("Content-Range", "bytes $first-$last/${mod.size}")
        if (e.requestMethod == "HEAD") {
            e.responseHeaders.set("Content-Length", size.toString())
            e.sendResponseHeaders(if (range == null) 200 else 206, -1)
            return
        }
        FileChannel.open(mod.file, READ).use { channel ->
            require(channel.size() == mod.size)
            e.sendResponseHeaders(if (range == null) 200 else 206, size)
            e.responseBody.use { output ->
                channel.position(first)
                val buffer = ByteBuffer.allocate(64 * 1024)
                var remaining = size
                while (remaining > 0 && !closed.get()) {
                    buffer.clear().limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                    val count = channel.read(buffer)
                    if (count < 0) error("Mod 制品被截断")
                    output.write(buffer.array(), 0, count)
                    remaining -= count
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(mutex) {
            room = null
            peers.clear()
            admitted.clear()
            startingKey = null
        }
        synchronized(mutex) { server.also { server = null } }?.stop(0)
        packer.shutdownNow()
        httpWorkers.shutdownNow()
        downloads.shutdownNow()
        val packerStopped = packer.awaitTermination(5, TimeUnit.SECONDS)
        val workersStopped = httpWorkers.awaitTermination(5, TimeUnit.SECONDS)
        val downloadsStopped = downloads.awaitTermination(5, TimeUnit.SECONDS)
        val stopped = packerStopped && workersStopped && downloadsStopped
        if (stopped) {
            ownedFiles.forEach { file -> Files.deleteIfExists(file) }
            ownedFiles.clear()
            Files.deleteIfExists(cache)
        }
        check(stopped) { "ModSync IO 工作者尚未退出" }
    }

    private fun view(peer: Peer, includeIp: Boolean = true) = PeerView(
        peer.id, peer.name, peer.phase, peer.currentModName, peer.currentBytes, peer.currentTotal,
        peer.modIndex, peer.modCount, peer.updatedAt, if (includeIp) peer.ip else null,
    )

    private fun secretEquals(expected: String, supplied: String?): Boolean =
        supplied != null && java.security.MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            supplied.toByteArray(Charsets.UTF_8),
        )

    companion object {
        const val GAME_VERSION = "176"
        private const val PHASE_SYNCED = "synced"
        private const val SYNC_PRESENCE = "sync_presence"
        private const val SYNC_CONNECTION = "sync_connection"
        private const val SYNC_RESERVED = "direct_sync_pending"
        private val PHASES = setOf("joining", "waiting_host", "downloading", "applying", PHASE_SYNCED)
        private val PEER_TTL = Duration.ofSeconds(45).toNanos()
        private const val MAX_PEERS = 64
        private const val MAX_PEERS_PER_IP = 8
        private const val MAX_PROGRESS = 4L * 1024 * 1024 * 1024
        private const val MAX_INDEX = 4096
        private const val MAX_JSON_BYTES = 64 * 1024
        private const val HEADER_ROOM_SECRET = "X-Secret"
        private const val HEADER_PEER_SECRET = "X-Peer-Secret"

        private fun randomSecret(): String =
            UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")

        private fun normalizeIp(ip: String?): String? {
            if (ip == null) return null
            var value = ip.trim()
            if (value.startsWith("[") && value.endsWith("]")) value = value.substring(1, value.length - 1)
            value = value.substringBefore('%')
            if (value.startsWith("::ffff:", ignoreCase = true) && value.substringAfter(':').contains('.')) {
                value = value.substringAfter("::ffff:")
            }
            return value.takeIf { it.isNotEmpty() }
        }

        private fun endpoint(host: String, port: Int): String =
            if (host.contains(':')) "[$host]:$port" else "$host:$port"

        private fun detectAdvertiseHost(): String {
            val candidates = runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
                    .flatMap { it.inetAddresses.toList() }
                    .filterIsInstance<InetAddress>()
                    .filter { it is java.net.Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    .mapNotNull { it.hostAddress }
            }.getOrDefault(emptyList())
            fun rank(address: String): Int = when {
                address.startsWith("192.168.") -> 0
                address.startsWith("10.") -> 1
                address.matches(Regex("""172\.(1[6-9]|2[0-9]|3[01])\..*""")) -> 2
                address.startsWith("169.254.") -> 9
                address.startsWith("198.18.") || address.startsWith("198.19.") -> 9
                else -> 5
            }
            return candidates.minWithOrNull(compareBy(::rank)) ?: "127.0.0.1"
        }
    }
}
