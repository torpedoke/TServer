package tserver.plugins.extraction.identity

import java.net.URI
import java.util.Properties
import java.util.UUID
import tserver.plugins.extraction.contracts.IdentityContract

/** Parsed separately from transport so configuration failures never enable identity. */
class IdentityConfiguration private constructor(
    val platform: URI,
    val serverId: String,
    private val secret: String,
    val gameAppId: String,
    val directGamePort: Int?,
) {
    val serverSecret: String get() = secret
    /** Same switch as the official plugin: a configured local Direct port means expansion reporting is on. */
    val reportsLoadedExpansion: Boolean get() = directGamePort != null
    override fun toString(): String = "IdentityConfiguration(serverId=$serverId,gameAppId=$gameAppId,directGamePort=$directGamePort,secret=<redacted>)"

    companion object {
        private const val MAX_BYTES = 16_384
        fun parse(text: String): IdentityConfiguration {
            require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "Identity configuration too large" }
            val properties = Properties().apply { load(text.reader()) }
            val platform = URI(properties.getProperty("openPlatformUrl", "").trim().trimEnd('/'))
            val scheme = platform.scheme?.lowercase()
            val host = platform.host?.lowercase()
            require((scheme == "https" && !host.isNullOrBlank()) ||
                (scheme == "http" && host in setOf("localhost", "127.0.0.1", "[::1]", "::1"))) { "Unsafe identity platform URL" }
            require(platform.userInfo == null && platform.query == null && platform.fragment == null) { "Identity platform URL must not contain userinfo, query or fragment" }
            require(platform.path.isEmpty() || platform.path == "/") { "Identity platform URL must not contain a path" }
            require(platform.port in -1..65535) { "Invalid identity platform port" }
            val serverId = properties.getProperty("serverId", "").trim()
            require(serverId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "Invalid identity server ID" }
            val secret = properties.getProperty("serverSecret", "")
            require(secret.length in 33..256 && secret.none(Char::isISOControl)) { "Invalid identity server secret" }
            val gameAppId = properties.getProperty("gameAppId", "").trim()
            require(gameAppId.isNotEmpty() && IdentityContract.validUuid(gameAppId)) { "Invalid identity game app ID" }
            val canonical = UUID.fromString(gameAppId).toString()
            require(canonical == gameAppId) { "Identity game app ID must be canonical" }
            val port = properties.getProperty("directGamePort", "").trim()
            val directGamePort = if (port.isEmpty()) null else port.toInt().also { require(it in 1..65535) }
            return IdentityConfiguration(platform, serverId, secret, gameAppId, directGamePort)
        }
    }
}
