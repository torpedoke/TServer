package tserver.launcher.deployment

import java.nio.file.Files
import java.nio.file.Path

/** Root settings seed a room once. Existing room settings are authoritative on every later start. */
internal fun prepareRoomConfiguration(root: Path, room: Path): Path {
    val file = room.resolve("config/server.properties")
    Files.createDirectories(file.parent)
    if (!Files.exists(file)) {
        val base = root.resolve("config/server.properties")
        if (Files.exists(base)) Files.copy(base, file) else Files.writeString(file, "", Charsets.UTF_8)
    }
    return file
}
