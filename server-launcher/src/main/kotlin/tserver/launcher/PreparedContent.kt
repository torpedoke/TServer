package tserver.launcher

import com.google.gson.JsonParser
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import tserver.launcher.modsync.DirectContentArtifact
import tserver.launcher.modsync.SyncArtifact

/** A provider-produced immutable input. The host deliberately does not interpret its archive schema. */
internal class PreparedContent private constructor(
    val revision: String, val modsRoot: Path, val enabledMods: Set<String>,
    private val trees: Map<String, String>, val artifact: DirectContentArtifact,
) {
    fun verifyLoaded(sources: Map<String, Path>) {
        require(sources.keys == enabledMods) { "Loaded content source set differs from prepared input" }
        sources.forEach { (id, directory) -> require(portableTreeDigest(directory) == trees.getValue(id)) {
            "Loaded content source differs from prepared input: $id"
        } }
    }

    /** Keep the provider's original bytes stable across downloads and range requests. */
    fun snapshotArtifact(cache: Path): DirectContentArtifact {
        Files.createDirectories(cache)
        val copy = Files.createTempFile(cache, "content-", ".bin")
        val source = artifact.file
        try {
            val hash = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            Files.newInputStream(source.file, NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(copy).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        check(!Thread.currentThread().isInterrupted) { "Content preparation cancelled" }
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        require(copied <= source.size) { "Prepared artifact grew during snapshot" }
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            require(copied == source.size && hash.digest().hex() == source.sha256) { "Prepared artifact changed" }
            return artifact.copy(file = source.copy(file = copy))
        } catch (failure: Throwable) {
            try { Files.deleteIfExists(copy) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    companion object {
        fun supports(environment: Map<String, String>): Boolean =
            listOf("TSERVER_COORDINATOR", "TSERVER_DEPLOYMENT", "TSERVER_ROOM_WORKER").none(environment::containsKey)

        fun load(spec: Path): PreparedContent {
            require(Files.isRegularFile(spec, NOFOLLOW_LINKS) && Files.size(spec) <= 1024 * 1024)
            val root = spec.toAbsolutePath().normalize().parent.toRealPath()
            val json = Files.newBufferedReader(spec).use { JsonParser.parseReader(it).asJsonObject }
            require(json.get("schema").asInt == 1) { "Unsupported prepared content schema" }
            fun digest(value: String) = value.also { require(it.matches(Regex("[0-9a-f]{64}"))) }
            fun path(raw: String): Path {
                val candidate = root.resolve(raw).normalize()
                require(candidate.startsWith(root) && candidate != root) { "Prepared path escapes its root" }
                var cursor = root
                root.relativize(candidate).forEach { cursor = cursor.resolve(it); requireReal(cursor) }
                return candidate.toRealPath()
            }
            val revision = digest(json.get("contentRevision").asString)
            val modsRoot = path(json.get("modsRoot").asString)
            require(Files.isDirectory(modsRoot, NOFOLLOW_LINKS))
            val enabled = json.getAsJsonArray("enabledMods").map { it.asString }.toSet()
            require(enabled.size <= 64 && enabled.all { it.matches(Regex("[a-z][a-z0-9_-]{0,63}")) })
            val treeEntries = json.getAsJsonArray("mods").map { it.asJsonObject }.map { it.get("id").asString to digest(it.get("treeSha256").asString) }
            require(treeEntries.map { it.first }.toSet().size == treeEntries.size)
            val trees = treeEntries.toMap()
            require(trees.keys == enabled)
            require(Files.list(modsRoot).use { stream -> stream.map { it.fileName.toString() }.toList().toSet() } == enabled)
            enabled.forEach { require(portableTreeDigest(modsRoot.resolve(it)) == trees.getValue(it)) { "Prepared mod source changed: $it" } }
            val a = json.getAsJsonObject("artifact")
            val file = path(a.get("path").asString)
            val size = a.get("size").asLong
            val sha = digest(a.get("sha256").asString)
            require(size in 1..(1024L * 1024 * 1024) && Files.size(file) == size && fileDigest(file) == sha && sha == revision) { "Prepared artifact changed" }
            val name = a.get("name").asString
            val media = a.get("mediaType").asString
            val version = a.get("version").asString
            require(name.isNotBlank() && name.length <= 512 && name.none(Char::isISOControl))
            require(media.length in 1..256 && media.none(Char::isISOControl) && version.matches(Regex("[A-Za-z0-9][A-Za-z0-9._+\\-]{0,63}")))
            return PreparedContent(revision, modsRoot, enabled, trees,
                DirectContentArtifact(revision, name, media, version, SyncArtifact(name, size, sha, file)))
        }

        fun portableTreeDigest(root: Path): String {
            requireReal(root)
            require(Files.isDirectory(root, NOFOLLOW_LINKS))
            val hash = MessageDigest.getInstance("SHA-256")
            val entries = Files.walk(root).use { it.toList() }.sortedWith { a, b ->
                compareUtf8(root.relativize(a).toString().replace('\\', '/'), root.relativize(b).toString().replace('\\', '/'))
            }
            entries.forEach { path ->
                requireReal(path)
                val name = root.relativize(path).toString().replace('\\', '/').toByteArray(Charsets.UTF_8)
                hash.update(if (Files.isDirectory(path, NOFOLLOW_LINKS)) 0.toByte() else 1.toByte())
                hash.update(ByteBuffer.allocate(4).putInt(name.size).array()); hash.update(name)
                if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                    hash.update(ByteBuffer.allocate(8).putLong(Files.size(path)).array())
                    Files.newInputStream(path).use { input -> val bytes = ByteArray(65536); while (true) {
                        val count = input.read(bytes); if (count < 0) break; hash.update(bytes, 0, count)
                    } }
                }
            }
            return hash.digest().hex()
        }
        private fun compareUtf8(a: String, b: String): Int {
            val x = a.toByteArray(Charsets.UTF_8); val y = b.toByteArray(Charsets.UTF_8)
            for (i in 0 until minOf(x.size, y.size)) { val d = (x[i].toInt() and 255) - (y[i].toInt() and 255); if (d != 0) return d }
            return x.size - y.size
        }
        private fun requireReal(path: Path) {
            val a = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            require(!a.isSymbolicLink && !a.isOther && (a.isDirectory || a.isRegularFile)) { "Prepared paths must be ordinary files/directories" }
        }
        private fun fileDigest(file: Path): String {
            val hash = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input -> val bytes = ByteArray(65536); while (true) { val count = input.read(bytes); if (count < 0) break; hash.update(bytes, 0, count) } }
            return hash.digest().hex()
        }
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    }
}
