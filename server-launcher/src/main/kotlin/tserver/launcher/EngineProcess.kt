package tserver.launcher

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Comparator
import java.util.concurrent.TimeUnit

/** 官方 AssetManager 依赖真实 CWD，因此在独立 home 中启动同一个 TServer 程序。 */
internal object EngineProcess {
    private const val WORKER = "TSERVER_ENGINE_WORKER"

    fun startIfConfigured(): Int? {
        if (System.getenv(WORKER) == "1") return null
        val gameDir = EngineDirectory.resolve()?.toAbsolutePath()?.normalize() ?: return null
        if (!Files.isDirectory(gameDir.resolve("assets")) || !Files.isDirectory(gameDir.resolve("libs")) ||
            !Files.isRegularFile(gameDir.resolve("game-lib.jar"))) return null
        val serverDir = requireNotNull(ServerDirectory.resolve()) {
            "无法定位服务端数据目录；从源码启动时请设置 TSERVER_HOME。"
        }
        ServerDirectory.prepare(serverDir)
        // 当前是引擎启动阶段，home 暂存偏好及运行文件；不读取玩家安装目录的偏好或 Mod。
        val home = Files.createTempDirectory("tserver-official115-").toAbsolutePath().normalize()
        var process: Process? = null
        var shutdown: Thread? = null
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
            builder.environment()[EngineDirectory.ENV_OVERRIDE] = gameDir.toString()
            builder.environment()[ServerDirectory.ENV_OVERRIDE] = serverDir.toString()
            process = builder.start()
            val child = process
            shutdown = Thread({
                if (child.isAlive) {
                    child.destroy()
                    if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly()
                }
            }, "tserver-worker-shutdown")
            Runtime.getRuntime().addShutdownHook(shutdown)
            return process.waitFor()
        } finally {
            shutdown?.let { hook ->
                try { Runtime.getRuntime().removeShutdownHook(hook) } catch (_: IllegalStateException) { }
            }
            process?.let { child ->
                if (child.isAlive) {
                    child.destroy()
                    if (!child.waitFor(5, TimeUnit.SECONDS)) child.destroyForcibly().waitFor()
                }
            }
            // home 由本次调用创建；不跟随符号链接，不会删除链接指向的官方 assets。
            Files.walk(home).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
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
