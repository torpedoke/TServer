package tserver.plugins.extraction.web

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** Web 会话只保存在当前 worker 内存；重启后必须重新登录。 */
internal class WebSessions(
    private val ttl: Duration,
    private val clock: () -> Instant = Instant::now,
    private val random: SecureRandom = SecureRandom(),
    private val maxSessions: Int = 512,
) {
    private data class Session(val username: String, val expiresAt: Instant)

    private val sessions = LinkedHashMap<String, Session>()
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    @Synchronized
    fun issue(username: String): String {
        prune()
        if (sessions.size >= maxSessions) {
            sessions.entries.firstOrNull()?.let { sessions.remove(it.key) }
        }
        val token = ByteArray(32).also(random::nextBytes).let(encoder::encodeToString)
        sessions[digest(token)] = Session(username, clock().plus(ttl))
        return token
    }

    @Synchronized
    fun username(token: String?): String? {
        if (token.isNullOrBlank() || token.length > 256) return null
        val key = digest(token)
        val session = sessions[key] ?: return null
        if (!clock().isBefore(session.expiresAt)) {
            sessions.remove(key)
            return null
        }
        return session.username
    }

    @Synchronized
    fun revoke(token: String?) {
        if (token.isNullOrBlank()) return
        sessions.remove(digest(token))
    }

    private fun prune() {
        val now = clock()
        sessions.entries.removeIf { !now.isBefore(it.value.expiresAt) }
    }

    private fun digest(token: String): String =
        encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(StandardCharsets.UTF_8)))
}

/** 简单失败计数，降低在线爆破；不把用户名是否存在暴露给调用者。 */
internal class LoginThrottle(
    private val clock: () -> Instant = Instant::now,
    private val maxFailures: Int = 5,
    private val blockFor: Duration = Duration.ofMinutes(1),
) {
    private data class Attempt(val failures: Int, val blockedUntil: Instant?)
    private val attempts = LinkedHashMap<String, Attempt>()

    @Synchronized
    fun allowed(username: String): Boolean {
        val now = clock()
        val entry = attempts[username] ?: return true
        val blockedUntil = entry.blockedUntil
        if (blockedUntil != null && !now.isBefore(blockedUntil)) {
            attempts.remove(username)
            return true
        }
        return blockedUntil == null
    }

    @Synchronized
    fun failed(username: String) {
        val entry = attempts[username]
        val failures = (entry?.failures ?: 0) + 1
        attempts[username] = if (failures >= maxFailures) {
            Attempt(failures, clock().plus(blockFor))
        } else {
            Attempt(failures, null)
        }
        if (attempts.size > 2_000) attempts.entries.firstOrNull()?.let { attempts.remove(it.key) }
    }

    @Synchronized
    fun succeeded(username: String) {
        attempts.remove(username)
    }
}
