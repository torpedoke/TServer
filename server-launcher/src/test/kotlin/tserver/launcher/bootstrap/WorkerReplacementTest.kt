package tserver.launcher.bootstrap

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.runtime.application.WorkerReplacementSubmission.ACCEPTED
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

class WorkerReplacementTest {
    @Test
    fun `request marker is idempotent and ignores a symbolic link`(@TempDir root: Path) {
        val channel = WorkerReplacementChannel(root)
        val target = Files.writeString(root.resolve("other"), "not a request")
        try {
            Files.createSymbolicLink(root.resolve("replace-other"), target)
        } catch (_: UnsupportedOperationException) {
            // Some Windows test filesystems do not grant symbolic-link creation.
        } catch (_: IOException) {
            // Windows without symbolic-link privilege reports a filesystem exception.
        }
        assertNull(channel.observedRequest())
        assertEquals(ACCEPTED, channel.submit("worker-intent-2"))
        assertEquals(ACCEPTED, channel.submit("worker-intent-2"))
        assertEquals("worker-intent-2", channel.observedRequest())
    }

    @Test
    fun `a request and a confirmed exit are both required to replace the JVM`(@TempDir root: Path) {
        val monitor = WorkerProcessMonitor(grace = Duration.ofSeconds(5))
        val channel = WorkerReplacementChannel(root)
        assertEquals(WorkerExit.Finished(75), withChild("75") { monitor.await(it, channel) { false } })
        assertEquals(ACCEPTED, channel.submit("worker-cleanup-error"))
        withChild("7") { child ->
            assertEquals(WorkerExit.Replace("worker-cleanup-error", child.pid(), 7, escalated = false),
                monitor.await(child, channel) { false })
            assertFalse(child.isAlive)
        }
    }

    @Test
    fun `hung cleanup is terminated before returning replacement authority`(@TempDir root: Path) {
        val monitor = WorkerProcessMonitor(grace = Duration.ofMillis(100), terminationWait = Duration.ofSeconds(2))
        val channel = WorkerReplacementChannel(root)
        assertEquals(ACCEPTED, channel.submit("worker-timeout"))
        withChild("sleep") { child ->
            val result = monitor.await(child, channel) { false }
            assertInstanceOf(WorkerExit.Replace::class.java, result)
            result as WorkerExit.Replace
            assertEquals(child.pid(), result.oldPid)
            assertEquals("worker-timeout", result.operationId)
            assertTrue(result.escalated)
            assertFalse(child.isAlive)
        }
    }

    private fun <T> withChild(argument: String, action: (Process) -> T): T {
        val java = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val child = ProcessBuilder(java.toString(), "-cp", System.getProperty("java.class.path"),
            Child::class.java.name, argument)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        return try {
            action(child)
        } finally {
            if (child.isAlive) {
                child.destroyForcibly()
                child.waitFor(3, TimeUnit.SECONDS)
            }
        }
    }

    object Child {
        @JvmStatic fun main(args: Array<String>) {
            System.exit(if (args[0] == "sleep") {
                Thread.sleep(60_000)
                0
            } else Integer.parseInt(args[0]))
        }
    }
}
