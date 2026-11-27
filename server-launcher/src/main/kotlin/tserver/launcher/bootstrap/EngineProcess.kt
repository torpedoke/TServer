package tserver.launcher.bootstrap

import tserver.headless.official115.Official115RuntimeHome
import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.atomic.AtomicBoolean

/** Official AssetManager requires its own real CWD. This launcher also owns the child process. */
internal object EngineProcess {
    private const val WORKER = "TSERVER_ENGINE_WORKER"
    private const val SUPERVISED = "TSERVER_ENGINE_SUPERVISED"

    fun replacementChannel(): WorkerReplacementChannel? {
        if (System.getenv(WORKER) != "1" || System.getenv(SUPERVISED) != "1") return null
        val directory = System.getenv(WorkerReplacementChannel.DIRECTORY_ENV)?.let(Path::of) ?: return null
        return if (directory.isAbsolute && Files.isDirectory(directory)) WorkerReplacementChannel(directory) else null
    }

    fun startIfConfigured(): Int? {
        if (System.getenv(WORKER) == "1") return null
        val gameDir = EngineDirectory.resolve()?.toAbsolutePath()?.normalize() ?: return null
        if (!Files.isDirectory(gameDir.resolve("assets")) || !Files.isDirectory(gameDir.resolve("libs")) ||
            !Files.isRegularFile(gameDir.resolve("game-lib.jar"))) return null
        val serverDir = requireNotNull(ServerDirectory.resolve()) {
            "无法定位服务端数据目录；从源码启动时请设置 TSERVER_HOME。"
        }
        ServerDirectory.prepare(serverDir)
        val monitor = WorkerProcessMonitor()
        val stopping = AtomicBoolean(false)
        val childLock = Any()
        var active: Process? = null
        val shutdown = Thread({
            synchronized(childLock) {
                stopping.set(true)
                active?.let { if (!monitor.stop(it)) System.err.println("[监督] 停服时旧 worker 仍未退出：pid=${it.pid()}") }
            }
        }, "tserver-worker-shutdown")
        Runtime.getRuntime().addShutdownHook(shutdown)
        return try {
            superviseWorkers(stopping::get, run = {
                val home = Files.createTempDirectory("tserver-official115-").toAbsolutePath().normalize()
                var child: Process? = null
                var result: WorkerExit? = null
                try {
                    Official115RuntimeHome.prepare(gameDir, home)
                    val control = Files.createDirectory(home.resolve("control"))
                    val builder = workerBuilder(home, gameDir, serverDir, control)
                    child = synchronized(childLock) {
                        if (stopping.get()) null else builder.start().also { active = it }
                    }
                    val started = child
                    if (started == null) WorkerExit.Finished(0) else {
                        println("[监督] worker 已启动：launcherPid=${ProcessHandle.current().pid()} workerPid=${started.pid()}")
                        monitor.await(started, WorkerReplacementChannel(control), stopping::get).also { result = it }
                    }
                } catch (_: InterruptedException) {
                    WorkerExit.Finished(1)
                } finally {
                    synchronized(childLock) {
                        // On an unexpected monitor error, still retain ownership and try to stop the child.
                        if (result == null && child?.isAlive == true) monitor.terminate(child)
                        if (child?.isAlive != true) active = null
                    }
                    if (child?.isAlive != true) removeHome(home)
                    else System.err.println("[监督] worker 仍存活，保留临时目录：$home")
                }
            }) { exit ->
                println("[监督] 旧 worker 已退出：operation=${exit.operationId} oldPid=${exit.oldPid} " +
                    "exit=${exit.exitCode} escalated=${exit.escalated}，启动新进程。")
            }
        } finally {
            // Retain the stop hook if a child is still alive after a failed termination attempt.
            if (synchronized(childLock) { active?.isAlive != true }) {
                try { Runtime.getRuntime().removeShutdownHook(shutdown) } catch (_: IllegalStateException) { }
            }
        }
    }

    private fun workerBuilder(home: Path, gameDir: Path, serverDir: Path, control: Path): ProcessBuilder {
        val executable = Path.of(System.getProperty("java.home"), "bin",
            if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val classpath = System.getProperty("java.class.path").split(File.pathSeparator)
            .joinToString(File.pathSeparator) { Path.of(it).toAbsolutePath().normalize().toString() }
        val nativeTemp = Files.createDirectory(home.resolve("sqlite-native"))
        return ProcessBuilder(executable.toString(), "-Dfile.encoding=UTF-8", "-Dorg.sqlite.tmpdir=$nativeTemp",
            "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", classpath,
            "tserver.launcher.MainKt").directory(home.toFile()).inheritIO().apply {
            environment()[WORKER] = "1"
            environment()[SUPERVISED] = "1"
            environment()[WorkerReplacementChannel.DIRECTORY_ENV] = control.toString()
            environment()[EngineDirectory.ENV_OVERRIDE] = gameDir.toString()
            environment()[ServerDirectory.ENV_OVERRIDE] = serverDir.toString()
        }
    }

    private fun removeHome(home: Path) {
        try {
            // No symlink traversal: assets may link back to the official engine directory.
            Files.walk(home).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        } catch (error: UncheckedIOException) {
            System.err.println("[监督] 临时运行目录清理失败：$home：${error.cause?.message}")
        } catch (error: IOException) {
            System.err.println("[监督] 临时运行目录清理失败：$home：${error.message}")
        }
    }
}
