package tserver.launcher.modsync

import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class SyncSource(val name: String, val directory: Path, val verify: () -> Unit)
internal data class SyncArtifact(val name: String, val size: Long, val sha256: String, val file: Path) {
    fun descriptor(): Map<String, Any> = mapOf("name" to name, "size" to size, "sha256" to sha256)
}

/** 在 IO 工作者上从已验证副本生成与 TXJS `File.zipFolderToByte()` 同构的 ZIP。 */
internal object ModSyncArtifact {
    fun prepare(source: SyncSource, cache: Path, limit: Long): SyncArtifact {
        require(source.name.isNotBlank() && source.name.length <= 512 && source.name.none(Char::isISOControl)) {
            "非法 Mod 名称"
        }
        source.verify()
        val root = source.directory.toRealPath()
        require(Files.isDirectory(root, NOFOLLOW_LINKS) && !Files.isSymbolicLink(source.directory))
        Files.createDirectories(cache)
        val temporary = Files.createTempFile(cache, "prepare-", ".part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val counter = LimitedOutput(Files.newOutputStream(temporary), limit)
            ZipOutputStream(DigestOutputStream(counter, digest)).use { zip ->
                zip.setLevel(1)
                var rawBytes = 0L
                var entries = 0
                fun visit(directory: Path, depth: Int = 0) {
                    require(depth <= 64) { "Mod 目录深度超限" }
                    Files.list(directory).use { children ->
                        children.sorted(compareBy { it.fileName.toString() }).forEach { file ->
                            check(!Thread.currentThread().isInterrupted) { "Mod 打包已取消" }
                            require(!Files.isSymbolicLink(file) && file.toRealPath().startsWith(root)) {
                                "Mod 路径越界"
                            }
                            if (Files.isDirectory(file, NOFOLLOW_LINKS)) {
                                visit(file, depth + 1)
                            } else {
                                require(Files.isRegularFile(file, NOFOLLOW_LINKS)) { "Mod 不能包含特殊文件" }
                                require(++entries <= 50_000) { "Mod 文件数超限" }
                                val name = root.relativize(file).toString().replace('\\', '/')
                                zip.putNextEntry(ZipEntry(name).apply { time = 0L })
                                Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
                                    val buffer = ByteArray(64 * 1024)
                                    while (true) {
                                        check(!Thread.currentThread().isInterrupted) { "Mod 打包已取消" }
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        rawBytes += count
                                        require(rawBytes <= limit) { "Mod 解压内容超限" }
                                        zip.write(buffer, 0, count)
                                    }
                                }
                                zip.closeEntry()
                            }
                        }
                    }
                }
                visit(root)
            }
            source.verify()
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val target = cache.resolve("$hash.rwmod")
            if (Files.exists(target, NOFOLLOW_LINKS)) {
                require(Files.isRegularFile(target, NOFOLLOW_LINKS) && !Files.isSymbolicLink(target))
                require(Files.size(target) == Files.size(temporary)) { "缓存制品大小异常" }
                val existingDigest = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(target, NOFOLLOW_LINKS).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        check(!Thread.currentThread().isInterrupted) { "Mod 打包已取消" }
                        val count = input.read(buffer)
                        if (count < 0) break
                        existingDigest.update(buffer, 0, count)
                    }
                }
                require(existingDigest.digest().joinToString("") { "%02x".format(it) } == hash) {
                    "缓存制品校验失败"
                }
            } else {
                Files.move(temporary, target)
            }
            return SyncArtifact(source.name, Files.size(target), hash, target)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private class LimitedOutput(out: OutputStream, private val maximum: Long) : FilterOutputStream(out) {
        private var bytes = 0L
        override fun write(value: Int) {
            require(++bytes <= maximum) { "Mod 压缩包超限" }
            out.write(value)
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            bytes += length
            require(bytes <= maximum) { "Mod 压缩包超限" }
            out.write(buffer, offset, length)
        }
    }
}
