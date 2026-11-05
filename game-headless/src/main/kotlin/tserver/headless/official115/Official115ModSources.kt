package tserver.headless.official115

import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** 一个目录或一个原版 ZIP 压缩包对应一个 mod；容器目录本身不是 mod。 */
internal data class Official115ModSource(val id: String, val path: Path, val archive: Boolean)

internal object Official115ModSources {
    private val supportedArchives = setOf("rwmod", "zip")

    fun select(root: Path, enabledIds: Set<String>): Map<String, Official115ModSource> {
        val found = linkedMapOf<String, Official115ModSource>()
        val invalidIds = mutableSetOf<String>()
        fun register(source: Official115ModSource) {
            if (!isValidId(source.id)) {
                invalidIds.add(source.id)
                return
            }
            // 官方记录不区分文件系统平台；提前拒绝 Windows 与 Linux 上含义不同的同名来源。
            val previous = found.values.firstOrNull { it.id.equals(source.id, ignoreCase = true) }
            require(previous == null) { "发现重复 mod ID：${source.id}，来源=${previous?.path} 与 ${source.path}" }
            found[source.id] = source
        }
        fun visit(directory: Path) {
            requireReal(directory)
            if (Files.isRegularFile(directory.resolve("mod-info.txt"), NOFOLLOW_LINKS)) {
                register(Official115ModSource(directory.fileName.toString(), directory, false))
                return // mod 内部可以有自己的目录结构，但不能嵌套另一个 mod。
            }
            Files.list(directory).use { paths ->
                paths.sorted(compareBy { it.fileName.toString().lowercase(Locale.ROOT) }).forEach { entry ->
                    requireReal(entry)
                    when {
                        Files.isDirectory(entry, NOFOLLOW_LINKS) -> visit(entry)
                        Files.isRegularFile(entry, NOFOLLOW_LINKS) -> {
                            val name = entry.fileName.toString()
                            val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                            if (extension in supportedArchives) {
                                register(Official115ModSource(name.substringBeforeLast('.'), entry, true))
                            }
                        }
                    }
                }
            }
        }
        visit(root)
        val selected = enabledIds.mapNotNull { id -> found[id] }
        for ((index, source) in selected.withIndex()) {
            require(selected.drop(index + 1).none { other ->
                source.path == other.path || source.path.startsWith(other.path) || other.path.startsWith(source.path)
            }) { "不能同时启用同一 mod 或其容器：${source.id}" }
        }
        require(enabledIds.intersect(invalidIds).isEmpty()) {
            "mod ID 无效：${enabledIds.intersect(invalidIds)}；请重命名目录或压缩包"
        }
        return enabledIds.sorted().associateWith { id ->
            requireNotNull(found[id]) {
                "未找到启用的 mod：$id；请检查 mods.enabled 与 mods 目录"
            }
        }
    }

    /** 在私有 staging 内解包；只复制本 mod 内的普通文件，绝不沿用压缩包内的绝对路径。 */
    fun materialize(source: Official115ModSource, destination: Path) {
        if (!source.archive) {
            Files.walk(source.path).use { paths -> paths.sorted().forEach { entry ->
                requireReal(entry)
                val target = destination.resolve(source.path.relativize(entry))
                if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                    if (target != destination) Files.createDirectory(target)
                } else Files.copy(entry, target)
            } }
            return
        }
        extract(source.path, destination)
    }

    private fun extract(archive: Path, destination: Path) {
        rejectDuplicateEntries(archive)
        val names = HashSet<String>()
        try {
            ZipFile(archive.toFile()).use { zip ->
                val entries = zip.entries().toList()
                require(entries.size <= 50_000) { "mod 文件数超限：$archive" }
                var expandedBytes = 0L
                for (entry in entries) {
                    val name = entry.name.replace('\\', '/')
                    require(name.isNotEmpty() && !name.startsWith('/') && !name.contains(':')) {
                        "mod 压缩包包含非法路径：${entry.name}"
                    }
                    val parts = name.split('/').filter { it.isNotEmpty() }
                    require(parts.isNotEmpty() && parts.none { it == "." || it == ".." }) {
                        "mod 压缩包包含越界路径：${entry.name}"
                    }
                    val normalized = parts.joinToString("/") + if (entry.isDirectory) "/" else ""
                    require(names.add(normalized)) { "mod 压缩包包含重复路径：$name" }
                    if (entry.isDirectory) continue
                    val target = destination.resolve(parts.joinToString("/")).normalize()
                    require(target.startsWith(destination)) { "mod 压缩包越出暂存目录：$archive" }
                    Files.createDirectories(target.parent)
                    expandedBytes += entry.size
                    require(entry.size >= 0 && expandedBytes <= 2L * 1024 * 1024 * 1024) {
                        "mod 解压内容超限：$archive"
                    }
                    zip.getInputStream(entry).use { input ->
                        Files.newOutputStream(target, CREATE_NEW, WRITE).use { raw ->
                            val output = LimitedOutput(raw, entry.size)
                            input.copyTo(output)
                            output.finish()
                        }
                    }
                }
            }
        } catch (error: java.util.zip.ZipException) {
            throw IllegalArgumentException("mod 压缩包不是有效 ZIP：$archive", error)
        }
        require(Files.isRegularFile(destination.resolve("mod-info.txt"), NOFOLLOW_LINKS)) {
            "mod 压缩包根目录必须包含 mod-info.txt：$archive"
        }
    }

    /** ZipFile 会规范化 `..`，因此重复项必须再从原始 ZIP 条目名称检查。 */
    private fun rejectDuplicateEntries(archive: Path) {
        val names = HashSet<String>()
        try {
            ZipInputStream(Files.newInputStream(archive)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(names.add(entry.name)) { "mod 压缩包包含重复路径：${entry.name}" }
                    zip.closeEntry()
                }
            }
        } catch (error: java.util.zip.ZipException) {
            throw IllegalArgumentException("mod 压缩包不是有效 ZIP：$archive", error)
        }
    }

    /** ZipFile 已验证 CRC；这里再限制每条记录声明的解压大小，避免异常条目无限写入。 */
    private class LimitedOutput(out: OutputStream, private val maximum: Long) : FilterOutputStream(out) {
        private var written = 0L
        override fun write(value: Int) {
            require(++written <= maximum) { "mod 压缩包条目大小与目录记录不符" }
            out.write(value)
        }
        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            written += length
            require(written <= maximum) { "mod 压缩包条目大小与目录记录不符" }
            out.write(buffer, offset, length)
        }
        fun finish() = require(written == maximum) { "mod 压缩包条目被截断" }
    }

    fun isValidId(id: String) = id.matches(Regex("[a-z][a-z0-9_-]{0,63}"))

    fun requireReal(path: Path) {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(!attributes.isSymbolicLink && !attributes.isOther && (attributes.isDirectory || attributes.isRegularFile)) {
            "mod 路径不能包含链接、junction 或特殊文件：$path"
        }
    }
}
