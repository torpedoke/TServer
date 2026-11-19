package tserver.launcher.deployment

import tserver.launcher.cluster.ClusterConfiguration
import tserver.launcher.cluster.CoordinatorLink
import tserver.launcher.cluster.str
import tserver.launcher.entry.LegacyEntryStrategy
import com.google.gson.JsonParser
import tserver.room.*
import java.net.URI
import java.nio.file.*

internal data class DeployedRoom(
    val id: String, val port: Int, val capacity: Int, val compatibility: CompatibilityKey,
    val pools: Set<PoolId>, val role: RoomRole, val mode: EntryMode, val backend: String,
    val routePool: String?, val min: Int, val max: Int,
    val routeCluster: ClusterId? = null,
    val entryStrategy: LegacyEntryStrategy = LegacyEntryStrategy.AUTO_REDIRECT,
    /** 对局中也开放准入：入口按房号直接跳转，由官方引擎裁决是否为原玩家重连。仅对 GAME 房间生效。 */
    val joinInMatch: Boolean = false,
    /** Base HTTP port per worker; 0 disables synchronization, null uses single-room automatic selection. */
    val modSyncPort: Int? = null,
    /** Restore an authenticated original participant; independent from allowing new entrants. */
    val reconnectInMatch: Boolean = false,
)
internal data class ControlPeer(val server: ServerRef, val uri: URI, val token: String)
{ override fun toString() = "ControlPeer(server=$server, uri=$uri, token=<redacted>)" }
internal data class DeploymentConfiguration(
    val server: ServerRef, val bind: String, val port: Int, val publicHost: String, val token: String,
    val rooms: List<DeployedRoom>, val peers: List<ControlPeer>,
    val coordinator: CoordinatorLink? = null,
    /** JVM 参数，逐项传给每个 room worker；用于给每个引擎进程固定堆上限。 */
    val workerJvmArgs: List<String> = emptyList(),
    val authenticationRequired: Boolean = false,
) {
    override fun toString() = "DeploymentConfiguration(server=$server, rooms=${rooms.size}, token=<redacted>)"
    companion object {
        fun load(path: Path): DeploymentConfiguration {
            val o = Files.newBufferedReader(path, Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
            val server = ServerRef(ClusterId(o.str("cluster")), ServerId(o.str("server")))
            val rooms = o.getAsJsonArray("rooms").map { element ->
                val r = element.asJsonObject
                val role = RoomRole.valueOf(r.get("role")?.asString ?: "GAME")
                val backend = r.get("backend")?.asString ?: "OFFICIAL"
                val mode = EntryMode.valueOf(r.get("mode")?.asString ?: "REDIRECT")
                require(backend in setOf("PROTOCOL", "OFFICIAL") && !(backend == "PROTOCOL" && (role != RoomRole.ENTRY || mode != EntryMode.REDIRECT)))
                DeployedRoom(RoomSpecId(r.str("id")).value.also { require(it.length <= 120) }, r.get("port").asInt,
                    (r.get("capacity")?.asInt ?: 10).also { require(it in 1..100) },
                    CompatibilityKey(r.get("protocol")?.asString ?: "official115", r.str("content")),
                    r.getAsJsonArray("pools")?.map { PoolId(it.asString) }?.toSet().orEmpty(), role, mode, backend,
                    r.get("routePool")?.asString?.also { PoolId(it) },
                    r.get("min")?.asInt ?: 1, r.get("max")?.asInt ?: 1,
                    r.get("routeCluster")?.asString?.let(::ClusterId),
                    LegacyEntryStrategy.valueOf(r.get("entryStrategy")?.asString ?: "AUTO_REDIRECT"),
                    r.get("joinInMatch")?.asBoolean ?: false, r.get("modSyncPort")?.asInt,
                    r.get("reconnectInMatch")?.asBoolean ?: false)
            }
            require(rooms.isNotEmpty() && rooms.size <= 64 && rooms.map { it.id }.distinct().size == rooms.size)
            require(rooms.all { it.min in 0..it.max && it.max in 1..32 && it.port in 1..65535 && it.port + it.max - 1 <= 65535 })
            require(rooms.sumOf { it.max } <= 64) { "Deployment supports at most 64 worker slots" }
            val ports = rooms.flatMap { r -> (0 until r.max).map { r.port + it } }
            val port = o.get("controlPort").asInt
            require(port in 1..65535 && port !in ports && ports.distinct().size == ports.size)
            deploymentModSyncPorts(rooms, port) // Validate the entire port plan before starting any process.
            val publicHost = o.str("publicHost").also { RedirectEndpoint(it, 1) }
            val peers = o.getAsJsonArray("peers")?.map { e ->
                val p = e.asJsonObject
                ControlPeer(ServerRef(ClusterId(p.str("cluster")), ServerId(p.str("server"))), URI(p.str("url")),
                    System.getenv(p.str("tokenEnv")) ?: error("Missing peer token environment"))
            }.orEmpty()
            require(peers.map { it.server }.distinct().size == peers.size && peers.none { it.server == server })
            val token = System.getenv(o.str("tokenEnv")) ?: error("Missing deployment control token environment")
            require(token.length >= 24)
            val bind = o.get("controlBind")?.asString ?: "127.0.0.1"
            require(bind in setOf("127.0.0.1", "::1", "localhost")) { "Bind control to loopback and expose remote HTTPS through a reverse proxy" }
            val coordinator = o.getAsJsonObject("coordinator")?.let {
                CoordinatorLink(ServerId(it.str("id")).value, ClusterConfiguration.uri(it.str("url")), ClusterConfiguration.secret(it))
            }
            require(coordinator == null || peers.isEmpty()) { "coordinator and legacy peers cannot be enabled together" }
            val jvmArgs = o.getAsJsonArray("workerJvmArgs")?.map { it.asString } ?: emptyList()
            jvmArgs.forEach {
                require(it.startsWith("-X") && it.length in 2..256 && it.none(Char::isWhitespace) && it.none(Char::isISOControl)) {
                    "workerJvmArgs 只接受 -X 开头的单个参数，实际为：$it"
                }
            }
            require(!o.has("testNamePassword")) {
                "testNamePassword was removed: configure authenticationRequired and an explicitly granted entry provider"
            }
            val authentication = o.get("authenticationRequired")?.asBoolean ?: false
            require(rooms.none { it.reconnectInMatch && (!authentication || it.role != RoomRole.GAME) }) {
                "reconnectInMatch requires an authenticated GAME placement"
            }
            if (authentication) {
                // Current authority transport is local; reject unsupported remote trust propagation explicitly.
                require(peers.isEmpty() && coordinator == null && rooms.all { it.routeCluster == null || it.routeCluster == server.cluster }) {
                    "Authenticated transfers currently support local authority transport only"
                }
                require(rooms.any { it.role == RoomRole.GAME && it.backend == "OFFICIAL" }) {
                    "Authentication requires at least one compatible official game authority"
                }
            }
            return DeploymentConfiguration(server, bind, port, publicHost, token, rooms, peers, coordinator, jvmArgs, authentication)
        }
    }
}
