package tserver.plugins.extraction.identity

import tserver.api.io.IoValue

internal object PlatformResponses {
    fun text(data: Map<String, IoValue>, key: String): String? = (data[key] as? IoValue.Text)?.value
    fun seconds(data: Map<String, IoValue>, key: String): Long? {
        val number = (data[key] as? IoValue.Number)?.value ?: return null
        if (!number.isFinite() || number < 0 || number > 9_007_199_254_740_991.0 || number % 1.0 != 0.0) return null
        return number.toLong()
    }
    fun challenge(data: Map<String, IoValue>, now: Long): Challenge? {
        val id = text(data, "challenge_id")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
        val observer = text(data, "observer_token")?.takeIf { it.matches(Regex("[0-9a-f]{64}")) } ?: return null
        val expiry = seconds(data, "expires_at") ?: return null
        if (expiry !in (now + 1)..(now + 60)) return null
        return Challenge(id, observer, expiry)
    }
    fun account(data: Map<String, IoValue>, now: Long): Account? {
        val id = text(data, "account_id")?.takeIf { it.matches(Regex("[1-9][0-9]{0,18}")) } ?: return null
        val expiry = seconds(data, "expires_at") ?: return null
        if (expiry !in (now + 1)..(now + 120)) return null
        return Account(id, expiry)
    }
    /** Official node-heartbeat lease: `ok`, both ids, a future lease within 180 s and a 1..120 s interval. */
    fun heartbeat(data: Map<String, IoValue>, config: IdentityConfiguration, now: Long): Heartbeat? {
        if ((data["ok"] as? IoValue.Bool)?.value != true) return null
        if (text(data, "server_id") != config.serverId || text(data, "game_app_id") != config.gameAppId) return null
        val expiry = seconds(data, "expires_at") ?: return null
        if (expiry <= now || expiry > now + 180) return null
        val interval = seconds(data, "heartbeat_interval_seconds") ?: return null
        if (interval !in 1..120) return null
        return Heartbeat(expiry, interval)
    }
    data class Challenge(val id: String, val observer: String, val expiresAt: Long)
    data class Account(val id: String, val expiresAt: Long)
    data class Heartbeat(val expiresAt: Long, val intervalSeconds: Long)
}
