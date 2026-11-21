package tserver.launcher.bootstrap

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

internal data class IdleRecyclePolicy(val idle: Duration, val review: Duration, val limitKiB: Long) {
    companion object {
        fun load(env: Map<String, String>): IdleRecyclePolicy? {
            when (env["TSERVER_IDLE_RECYCLE_ENABLED"]) {
                "0", "false" -> return null
                null, "1", "true" -> Unit
                else -> error("Invalid TSERVER_IDLE_RECYCLE_ENABLED")
            }
            fun value(key: String, default: Long, max: Long): Long {
                val raw = env[key] ?: return default
                return requireNotNull(raw.toLongOrNull()?.takeIf { it in 1..max }) { "Invalid $key" }
            }
            return IdleRecyclePolicy(Duration.ofSeconds(value("TSERVER_IDLE_RECYCLE_SECONDS", 600, 604800)),
                Duration.ofSeconds(value("TSERVER_IDLE_RECYCLE_REVIEW_SECONDS", 5, 300)),
                value("TSERVER_IDLE_RECYCLE_MIB", 800, Int.MAX_VALUE.toLong()) * 1024)
        }
    }
}

internal fun workerPssKiB(path: Path = Path.of("/proc/self/smaps_rollup")): Long? = try {
    Files.newBufferedReader(path).useLines { lines ->
        lines.firstOrNull { it.startsWith("Pss:") }?.trim()?.split(Regex("\\s+"))?.takeIf {
            it.size == 3 && it[2] == "kB"
        }?.get(1)?.toLongOrNull()?.takeIf { it > 0 }
    }
} catch (_: IOException) { null } catch (_: SecurityException) { null }

/** Each step follows a fresh owner-cycle roster observation. The original gate owns its release callback. */
internal class IdleWorkerRecycle(private val policy: IdleRecyclePolicy,
    private val memory: () -> Long? = { workerPssKiB() }, private val clock: () -> Long = System::nanoTime) {
    private var scope: Any? = null
    private var since = 0L
    private var previous: Long? = null
    private var sampled: Long? = null
    private var pausedAt = 0L
    private var release: (() -> Unit)? = null

    fun step(observed: Any?, ready: () -> Boolean, pause: () -> Boolean, resume: () -> Unit, restart: () -> Boolean) {
        val now = clock()
        if (scope != observed || observed == null || previous?.let { now - it > MAX_GAP } == true) {
            release?.invoke()
            release = null
            scope = observed
            since = now
            sampled = null
        }
        previous = now
        if (observed == null || now - since < policy.idle.toNanos()) return
        if (release != null) {
            if (now - pausedAt < policy.review.toNanos()) return
            val aboveLimit = (memory() ?: 0) > policy.limitKiB
            if (!aboveLimit || !ready() || !restart()) release?.invoke()
            release = null
            scope = null
            return
        }
        if (sampled?.let { now - it < SAMPLE_INTERVAL } == true) return
        sampled = now
        val pss = memory() ?: return
        if (pss > policy.limitKiB && ready() && pause()) {
            pausedAt = now
            release = resume
            println("[宿主] 空大厅 worker PSS=${pss / 1024} MiB，暂停准入，等待复核。")
        }
    }
    private companion object {
        val MAX_GAP = Duration.ofSeconds(5).toNanos()
        val SAMPLE_INTERVAL = Duration.ofSeconds(5).toNanos()
    }
}
