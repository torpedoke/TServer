package tserver.headless.official115

import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/** 每个 worker 独立的运行目录。官方安装中的静态资源可读，但可写 Mod 根必须在 home 内。 */
object Official115RuntimeHome {
    fun prepare(gameDir: Path, home: Path, linkStaticResources: Boolean = true) {
        val gameRoot = gameDir.toRealPath()
        val sourceAssets = gameRoot.resolve("assets").toRealPath()
        require(home.isAbsolute && home.parent != null && Files.isDirectory(home) &&
            !Files.isSymbolicLink(home) && !isOther(home)) { "引擎 home 必须是已创建的独立目录：$home" }
        val root = home.toRealPath()
        require(!root.startsWith(gameRoot) && !gameRoot.startsWith(root)) {
            "引擎 home 不能位于官方安装目录：$root"
        }
        val assets = root.resolve("assets")
        createRealDirectory(assets)
        Files.list(sourceAssets).use { entries ->
            entries.filter { it.fileName.toString() != "builtin_mods_enabled" }.forEach { source ->
                val destination = assets.resolve(source.fileName.toString())
                require(!Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) { "静态目标已存在：$destination" }
                if (linkStaticResources) linkStatic(source, destination) else copyStatic(source, destination)
            }
        }
        createRealDirectory(assets.resolve("builtin_mods_enabled"))
        for (name in listOf("mods", "maps", "replays")) createRealDirectory(root.resolve(name))
        verifyWritableRoot(assets.resolve("builtin_mods_enabled"), root)
    }

    /** 同时覆盖符号链接和 Windows junction；不跟随父级链接判断是否安全。 */
    fun verifyWritableRoot(directory: Path, home: Path) {
        val root = home.toAbsolutePath().normalize()
        val target = directory.toAbsolutePath().normalize()
        require(target.startsWith(root) && target != root) { "可写目录不在独立 home 内：$target" }
        var current = target
        while (current != root) {
            require(!Files.isSymbolicLink(current) && !isOther(current)) {
                "可写目录不能是链接或 junction：$current"
            }
            require(Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) { "可写路径不是目录：$current" }
            current = current.parent ?: break
        }
        require(!Files.isSymbolicLink(root) && !isOther(root)) { "独立 home 不能是链接：$root" }
        require(target.toRealPath().startsWith(root.toRealPath())) { "可写目录越出独立 home：$target" }
    }

    fun createRealDirectory(directory: Path) {
        try {
            Files.createDirectory(directory)
        } catch (_: FileAlreadyExistsException) {
            // 后面对已有目录也检查 NOFOLLOW 和 reparse point。
        }
        verifyWritableRoot(directory, directory.parent)
    }

    private fun isOther(path: Path): Boolean =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).isOther

    private fun linkStatic(source: Path, destination: Path) {
        try {
            Files.createSymbolicLink(destination, source)
        } catch (_: IOException) {
            copyStatic(source, destination)
        } catch (_: UnsupportedOperationException) {
            copyStatic(source, destination)
        }
    }

    private fun copyStatic(source: Path, destination: Path) {
        Files.walk(source).use { paths ->
            paths.forEach { entry ->
                require(!Files.isSymbolicLink(entry) && !isOther(entry)) { "静态资源不能包含链接：$entry" }
                val target = destination.resolve(source.relativize(entry))
                if (Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(target)
                else Files.copy(entry, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}
