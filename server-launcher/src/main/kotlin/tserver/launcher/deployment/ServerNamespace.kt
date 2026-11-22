package tserver.launcher.deployment

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

private val serverNamespaceLock = Any()

/** Deployment protocol namespace, independent of authentication and shared by all room generations. */
internal fun deploymentServerNamespace(root: Path): String = synchronized(serverNamespaceLock) {
    val data = root.resolve("data")
    Files.createDirectories(data)
    require(Files.isDirectory(data, NOFOLLOW_LINKS)) { "Invalid server namespace directory" }
    val legacy = data.resolve("test-auth-namespace.txt")
    val current = data.resolve("server-namespace.txt")

    // Never migrate or rewrite an existing namespace: it participates in client fingerprints.
    val legacyValue = if (Files.exists(legacy, NOFOLLOW_LINKS)) readServerNamespace(legacy) else null
    if (legacyValue != null) {
        if (Files.exists(current, NOFOLLOW_LINKS)) {
            require(readServerNamespace(current) == legacyValue) { "Conflicting server namespace files" }
        }
        return@synchronized legacyValue
    }
    if (!Files.exists(current, NOFOLLOW_LINKS)) {
        try {
            Files.writeString(current, UUID.randomUUID().toString(), Charsets.UTF_8, StandardOpenOption.CREATE_NEW)
        } catch (_: java.nio.file.FileAlreadyExistsException) {
            // Another process won creation; validate and use its value, never overwrite it.
        }
    }
    readServerNamespace(current)
}

private fun readServerNamespace(path: Path): String {
    require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Invalid server namespace file" }
    val value = Files.readString(path, Charsets.UTF_8)
    require(value.length == 36 && UUID.fromString(value).toString() == value) { "Invalid server namespace file" }
    return value
}
