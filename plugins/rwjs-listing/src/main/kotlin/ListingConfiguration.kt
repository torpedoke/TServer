package tserver.plugins.extraction.listing

import java.net.URI
import java.util.Properties

/**
 * Room-list credentials, parsed separately from transport so a configuration failure never reports a lease.
 *
 * The platform has not published the exact `room_id`/`appKey`/`appSecret` formats, so the character sets and
 * length bounds here are deliberately conservative and must be re-checked against real credentials.
 */
class ListingConfiguration private constructor(
    val platform: URI,
    val roomId: String,
    val appKey: String,
    private val secret: String,
) {
    val appSecret: String get() = secret
    override fun toString(): String = "ListingConfiguration(roomId=$roomId,appKey=<redacted>,appSecret=<redacted>)"

    companion object {
        private const val MAX_BYTES = 16_384
        fun parse(text: String): ListingConfiguration {
            require(text.toByteArray(Charsets.UTF_8).size <= MAX_BYTES) { "Listing configuration too large" }
            val properties = Properties().apply { load(text.reader()) }
            val platform = URI(properties.getProperty("openPlatformUrl", "").trim().trimEnd('/'))
            val scheme = platform.scheme?.lowercase()
            val host = platform.host?.lowercase()
            require((scheme == "https" && !host.isNullOrBlank()) ||
                (scheme == "http" && host in setOf("localhost", "127.0.0.1", "[::1]", "::1"))) { "Unsafe listing platform URL" }
            require(platform.userInfo == null && platform.query == null && platform.fragment == null) { "Listing platform URL must not contain userinfo, query or fragment" }
            require(platform.path.isEmpty() || platform.path == "/") { "Listing platform URL must not contain a path" }
            require(platform.port in -1..65535) { "Invalid listing platform port" }
            val roomId = properties.getProperty("roomId", "").trim()
            require(roomId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid listing room ID" }
            val appKey = properties.getProperty("appKey", "").trim()
            require(appKey.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid listing app key" }
            val secret = properties.getProperty("appSecret", "")
            require(secret.length in 16..512 && secret.none(Char::isISOControl)) { "Invalid listing app secret" }
            return ListingConfiguration(platform, roomId, appKey, secret)
        }
    }
}
