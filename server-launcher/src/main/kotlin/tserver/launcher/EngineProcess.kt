package tserver.launcher

import java.io.File
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 官方 AssetManager 依赖真实 CWD，因此在独立 home 中启动同一个 TServer 程序。 */
internal object EngineProcess {
    private const val WORKER = "TSERVER_ENGINE_WORKER"
    private const val SUPERVISED = "TSERVER_ENGINE_SUPERVISED"
    /** 只有显式控制台重启且清理成功才返回；其他错误退出不会自动重试。 */
    const val RESTART_EXIT_CODE = 75
    /** 关闭钩子里先给 worker 自己的清理留出的有界时间。 */
    private const val GRACEFUL_SHUTDOWN_SECONDS = 10L
    /** 超过优雅等待后的强制终止等待时间。 */
    private const val FORCED_SHUTDOWN_SECONDS = 2L

    fun isSupervisedWorker(): Boolean = System.getenv(WORKER) == "1" && System.getenv(SUPERVISED) == "1"

    fun startIfConfigured(): Int? {
        if (System.getenv(WORKER) == "1") return null
        val gameDir = EngineDirectory.resolve()?.toAbsolutePath()?.normalize() ?: return null
        if (!Files.isDirectory(gameDir.resolve("assets")) || !Files.isDirectory(gameDir.resolve("libs")) ||
            !Files.isRegularFile(gameDir.resolve("game-lib.jar"))) return null
        val serverDir = requireNotNull(ServerDirectory.resolve()) {
            "无法定位服务端数据目录；从源码启动时请设置 TSERVER_HOME。"
        }
        ServerDirectory.prepare(serverDir)
        val stopping = AtomicBoolean(false)
        val active = AtomicReference<Process?>()
        val shutdown = Thread({
            stopping.set(true)
            active.get()?.let(::stopWorker)
        }, "tserver-worker-shutdown")
        Runtime.getRuntime().addShutdownHook(shutdown)
        return try {
            superviseWorkers(stopping::get, {
                runWorker(gameDir, serverDir, stopping, active)
            }) { println("[宿主] 旧服务端进程已退出，正在启动新进程。") }
        } finally {
            try { Runtime.getRuntime().removeShutdownHook(shutdown) } catch (_: IllegalStateException) { }
        }
    }

    private fun runWorker(gameDir: Path, serverDir: Path, stopping: AtomicBoolean,
        active: AtomicReference<Process?>): Int {
        // 当前是引擎启动阶段，home 暂存偏好及运行文件；不读取玩家安装目录的偏好或 Mod。
        val home = Files.createTempDirectory("tserver-official115-").toAbsolutePath().normalize()
        var process: Process? = null
        try {
            val assets = gameDir.resolve("assets").toRealPath()
            try {
                Files.createSymbolicLink(home.resolve("assets"), assets)
            } catch (_: IOException) {
                copyAssets(assets, home.resolve("assets"))
            } catch (_: UnsupportedOperationException) {
                copyAssets(assets, home.resolve("assets"))
            }
            for (directory in listOf("mods", "maps", "replays")) Files.createDirectory(home.resolve(directory))
            val executable = Path.of(System.getProperty("java.home"), "bin",
                if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
            val classpath = System.getProperty("java.class.path").split(File.pathSeparator)
                .joinToString(File.pathSeparator) { Path.of(it).toAbsolutePath().normalize().toString() }
            val builder = ProcessBuilder(executable.toString(), "-Dfile.encoding=UTF-8",
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "-cp", classpath,
                "tserver.launcher.MainKt").directory(home.toFile()).inheritIO()
            builder.environment()[WORKER] = "1"
            builder.environment()[SUPERVISED] = "1"
            builder.environment()[EngineDirectory.ENV_OVERRIDE] = gameDir.toString()
            builder.environment()[ServerDirectory.ENV_OVERRIDE] = serverDir.toString()
            if (stopping.get()) return 0
            process = builder.start()
            active.set(process)
            if (stopping.get()) stopWorker(process)
            return process.waitFor()
        } finally {
            process?.let { child ->
                if (child.isAlive) {
                    child.destroy()
                    if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly().waitFor()
                }
                active.compareAndSet(child, null)
            }
            // 清理失败只告警，不能盖掉子进程的退出码；只吞清理类 IOException。
            try {
                // home 由本次调用创建；不跟随符号链接，不会删除链接指向的官方 assets。
                Files.walk(home).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
            } catch (error: UncheckedIOException) {
                System.err.println("临时运行目录清理失败（不影响退出码）：$home：${error.cause?.message ?: error.message}")
            } catch (error: IOException) {
                System.err.println("临时运行目录清理失败（不影响退出码）：$home：${error.message}")
            }
        }
    }

    private fun stopWorker(child: Process) {
        // Ctrl+C 同时到达父子进程：先等 worker 自己的钩子，超时才强制结束。
        try {
            if (!child.waitFor(GRACEFUL_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
                child.destroy()
                if (!child.waitFor(FORCED_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) child.destroyForcibly().waitFor()
            }
        } catch (_: InterruptedException) {
            child.destroyForcibly()
            try { child.waitFor(FORCED_SHUTDOWN_SECONDS, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            System.err.println("worker 进程关闭失败：${error.javaClass.simpleName}：${error.message}")
        }
    }

    private fun copyAssets(source: Path, target: Path) {
        Files.walk(source).use { paths ->
            paths.forEach { entry ->
                val destination = target.resolve(source.relativize(entry))
                if (Files.isDirectory(entry)) Files.createDirectories(destination)
                else Files.copy(entry, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

/** 非重启退出码直接返回；显式重启失败不进入自动重试循环。 */
internal fun superviseWorkers(stopping: () -> Boolean, run: () -> Int, onRestart: () -> Unit): Int {
    while (!stopping()) {
        val result = run()
        if (result != EngineProcess.RESTART_EXIT_CODE) return result
        if (stopping()) return 0
        onRestart()
    }
    return 0
}
