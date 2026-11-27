package tserver.launcher.bootstrap

import tserver.runtime.application.WorkerReplacementSubmission
import tserver.runtime.application.WorkerReplacementSubmission.*
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Private per-child channel. Creating the marker publishes the complete, host-issued ID atomically. */
internal class WorkerReplacementChannel(private val directory: Path) {
    val scratchDirectory: Path get() = directory.resolveSibling("scratch")
    fun submit(operationId: String): WorkerReplacementSubmission {
        require(OPERATION_ID.matches(operationId))
        val marker = directory.resolve(PREFIX + operationId)
        val result = try {
            Files.createFile(marker)
            ACCEPTED
        } catch (_: FileAlreadyExistsException) {
            if (Files.isRegularFile(marker, NOFOLLOW_LINKS)) ACCEPTED else UNAVAILABLE
        } catch (_: NoSuchFileException) {
            UNAVAILABLE
        } catch (error: IOException) {
            System.err.println("[宿主] worker 回收交接结果未知：operation=$operationId ${error.javaClass.simpleName}")
            UNKNOWN
        } catch (_: SecurityException) {
            UNAVAILABLE
        }
        println("[宿主] worker 回收请求：operation=$operationId pid=${ProcessHandle.current().pid()} result=$result")
        return result
    }

    fun observedRequest(): String? = try {
        Files.newDirectoryStream(directory, "$PREFIX*").use { markers ->
            markers.firstNotNullOfOrNull { marker ->
                marker.fileName.toString().removePrefix(PREFIX).takeIf {
                    OPERATION_ID.matches(it) && Files.isRegularFile(marker, NOFOLLOW_LINKS)
                }
            }
        }
    } catch (_: NoSuchFileException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    companion object {
        const val DIRECTORY_ENV = "TSERVER_ENGINE_CONTROL_DIR"
        private const val PREFIX = "replace-"
        private val OPERATION_ID = Regex("[a-zA-Z0-9_-]{1,96}")
    }
}

/** Only a confirmed exit with a request from that worker's private directory can authorize replacement. */
internal sealed interface WorkerExit {
    data class Finished(val code: Int) : WorkerExit
    data class Replace(val operationId: String, val oldPid: Long, val exitCode: Int, val escalated: Boolean) : WorkerExit
}

internal class WorkerProcessMonitor(
    private val grace: Duration = Duration.ofSeconds(10),
    private val terminationWait: Duration = Duration.ofSeconds(2),
) {
    fun await(child: Process, channel: WorkerReplacementChannel, stopping: () -> Boolean): WorkerExit {
        var operationId: String? = null
        var began = 0L
        while (true) {
            val exited = child.waitFor(100, TimeUnit.MILLISECONDS)
            // The parent shutdown hook owns the stop wait and its escalation.
            if (stopping()) return WorkerExit.Finished(0)
            if (operationId == null) {
                operationId = channel.observedRequest()
                if (operationId != null) {
                    began = System.nanoTime()
                    println("[监督] 已接管 worker 回收：operation=$operationId oldPid=${child.pid()}")
                }
            }
            if (exited) return if (operationId == null) WorkerExit.Finished(child.exitValue())
                else WorkerExit.Replace(operationId, child.pid(), child.exitValue(), escalated = false)
            if (operationId != null && System.nanoTime() - began >= grace.toNanos()) {
                System.err.println("[监督] worker 清理超过期限，终止旧进程：operation=$operationId oldPid=${child.pid()}")
                if (!terminate(child)) {
                    System.err.println("[监督] 旧 worker 未退出，暂停回收：operation=$operationId oldPid=${child.pid()}")
                    return WorkerExit.Finished(1)
                }
                return WorkerExit.Replace(operationId, child.pid(), child.exitValue(), escalated = true)
            }
        }
    }

    /** Give a system stop one grace window for the child to run its shutdown hook. */
    fun stop(child: Process): Boolean = stopSafely(child) {
        if (!child.isAlive) return@stopSafely true
        if (child.supportsNormalTermination()) child.destroy()
        child.waitFor(grace.toMillis(), TimeUnit.MILLISECONDS) || force(child)
    }

    fun terminate(child: Process): Boolean = stopSafely(child) {
        if (!child.isAlive) return@stopSafely true
        child.destroy()
        child.waitFor(terminationWait.toMillis(), TimeUnit.MILLISECONDS) || force(child)
    }

    private fun force(child: Process): Boolean {
        child.destroyForcibly()
        return child.waitFor(terminationWait.toMillis(), TimeUnit.MILLISECONDS)
    }

    private inline fun stopSafely(child: Process, action: () -> Boolean): Boolean = try {
        action()
    } catch (_: InterruptedException) {
        child.destroyForcibly()
        Thread.currentThread().interrupt()
        !child.isAlive
    }
}

internal fun superviseWorkers(stopping: () -> Boolean, run: () -> WorkerExit, onRestart: (WorkerExit.Replace) -> Unit): Int {
    while (!stopping()) {
        val result = run()
        if (stopping()) return 0
        when (result) {
            is WorkerExit.Finished -> return result.code
            is WorkerExit.Replace -> onRestart(result)
        }
    }
    return 0
}
