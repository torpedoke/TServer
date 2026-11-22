package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.Files
import java.time.Duration

class IdleWorkerRecycleTest {
    private var now = 0L
    private var pss: Long? = 801
    private var scope: String? = "room-a"
    private var workDrained = true
    private val actions = mutableListOf<String>()
    private val watcher = IdleWorkerRecycle(IdleRecyclePolicy(Duration.ofSeconds(3), Duration.ofSeconds(2), 800),
        { pss }, { now })
    private fun step(second: Long) {
        now = Duration.ofSeconds(second).toNanos()
        watcher.step(scope, { workDrained }, { actions.add("pause") }, { actions.add("resume") }, { actions.add("restart") })
    }

    @Test fun `strict limit and second observation before restart`() {
        pss = 800
        (0L..3).forEach(::step)
        assertTrue(actions.isEmpty())
        pss = 801
        (4L..9).forEach(::step)
        assertEquals(listOf("pause"), actions)
        step(10)
        assertEquals(listOf("pause", "restart"), actions)
    }

    @Test fun `lost scope cancels review and resets timer including long sampling gaps`() {
        step(0); step(3)
        scope = null; step(4)
        scope = "room-b"; step(5); step(20); step(22)
        assertEquals(listOf("pause", "resume"), actions)
        step(23); scope = "new-generation"; step(24)
        assertEquals(listOf("pause", "resume", "pause", "resume"), actions)
    }

    @Test fun `unknown memory or pending plugin work releases gate`() {
        step(0); step(3); pss = null; step(5)
        pss = 801; step(6); step(9); workDrained = false; step(11)
        assertEquals(listOf("pause", "resume", "pause", "resume"), actions)
    }

    @Test fun `configuration and Linux PSS use the measured units`(@TempDir dir: Path) {
        val defaults = requireNotNull(IdleRecyclePolicy.load(emptyMap()))
        assertEquals(Duration.ofMinutes(10), defaults.idle)
        assertEquals(800L * 1024, defaults.limitKiB)
        assertNull(IdleRecyclePolicy.load(mapOf("TSERVER_IDLE_RECYCLE_ENABLED" to "0")))
        assertThrows(IllegalArgumentException::class.java) { IdleRecyclePolicy.load(mapOf("TSERVER_IDLE_RECYCLE_SECONDS" to "0")) }
        val file = dir.resolve("smaps_rollup")
        assertNull(workerPssKiB(file))
        Files.writeString(file, "Rss: 99999 kB\nPss:       700 kB\nPss_Dirty: 222 kB\n")
        assertEquals(700L, workerPssKiB(file))
    }
}
