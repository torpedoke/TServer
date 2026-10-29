package tserver.launcher

import com.google.gson.*
import tserver.room.*
import java.net.URI
import java.nio.file.*

internal class CoordinatorLink(val id: String, val url: URI, val token: String) {
    override fun toString() = "CoordinatorLink(id=$id, token=<redacted>)"
}
internal class ClusterMember(val server: ServerId, val url: URI, val token: String)
internal class GatewayLink(val cluster: ClusterId, val url: URI, val token: String)
internal class ClusterConfiguration(val id: String, val cluster: ClusterId, val bind: String, val port: Int,
    val adminToken: String, val members: List<ClusterMember>, val gateways: List<GatewayLink>,
    val trustedGateways: Map<ClusterId,String>, val leaseMillis: Long = 5000,
) {
    companion object {
        fun secret(o: JsonObject, key: String = "tokenEnv"): String = requireNotNull(System.getenv(o.str(key))) { "Missing configured control credential environment" }
            .also { require(it.length >= 24) { "Control credential too short" } }
        fun uri(text: String): URI = URI(text).also {
            require(it.userInfo == null && it.query == null && it.fragment == null && it.path in listOf("", "/"))
            require(it.scheme == "https" || it.scheme == "http" && it.host in setOf("127.0.0.1", "localhost", "::1"))
        }
        fun load(path: Path): ClusterConfiguration {
            val o = Files.newBufferedReader(path, Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
            val cluster = ClusterId(o.str("cluster")); val id = ServerId(o.str("id")).value
            val bind = o.get("bind")?.asString ?: "127.0.0.1"; require(bind in setOf("127.0.0.1", "localhost", "::1"))
            val port = o.get("port").asInt.also { require(it in 1..65535) }
            val members = o.getAsJsonArray("members").map { e -> e.asJsonObject.let { ClusterMember(ServerId(it.str("server")),uri(it.str("url")),secret(it)) } }
            require(members.size in 1..64 && members.map { it.server }.distinct().size == members.size)
            val gateways = o.getAsJsonArray("gateways")?.map { e -> e.asJsonObject.let { GatewayLink(ClusterId(it.str("cluster")),uri(it.str("url")),secret(it)) } }.orEmpty()
            val trusted = o.getAsJsonArray("trustedGateways")?.map { e -> e.asJsonObject.let { ClusterId(it.str("cluster")) to secret(it) } }.orEmpty()
            require(trusted.map { it.first }.distinct().size == trusted.size && trusted.none { it.first == cluster })
            require(gateways.map { it.cluster }.distinct().size == gateways.size && gateways.none { it.cluster == cluster })
            val ttl = o.get("leaseMs")?.asLong ?: 5000; require(ttl in 3000..60000)
            return ClusterConfiguration(id, cluster, bind, port, secret(o,"adminTokenEnv"), members, gateways, trusted.toMap(), ttl)
        }
    }
}
