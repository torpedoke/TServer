package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

class Official115MapPathsTest {
    @Test
    fun `filesystem paths retain native separators and relative sources are refused`(@TempDir root: Path) {
        val source = root.resolve("中文目录/地图 空格.tmx").toAbsolutePath()
        assertEquals(source.toString(), Official115MapPaths.customFile(source))
        assertThrows(IllegalArgumentException::class.java) { Official115MapPaths.customFile(Path.of("relative.tmx")) }
    }

    @Test
    fun `official loader recognizes native custom files and reads exact UTF8 path bytes`(@TempDir root: Path) {
        val engine = listOfNotNull(System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of),
            System.getenv("TSERVER_GAME_DIR")?.let(Path::of), Path.of("dist/dev/tserver/engine/official115"),
            Path.of("../dist/dev/tserver/engine/official115")).map { it.toAbsolutePath().normalize() }
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(engine != null, "local official 1.15 runtime not supplied")
        val source = root.resolve("中文目录/地图 空格.tmx").toAbsolutePath()
        Files.createDirectories(source.parent)
        val expected = "<map orientation=\"orthogonal\"/>".toByteArray(Charsets.UTF_8)
        Files.write(source, expected)
        Official115ClassLoader.open(requireNotNull(engine), patchRegistrationChecksum = false).use { loader ->
            // Exercise the actual stock path resolver without booting or mutating a live game.
            val game = loader.loadClass("com.corrodinggames.rts.gameFramework.l")
            game.getField("aU").setBoolean(null, true)
            val type = loader.loadClass("com.corrodinggames.rts.gameFramework.e.c")
            val fileLoader = type.getConstructor().newInstance()
            val absolute = type.getMethod("c", String::class.java)
            val path = Official115MapPaths.customFile(source)
            assertEquals(true, absolute.invoke(fileLoader, path))
            assertEquals(path, type.getMethod("f", String::class.java).invoke(fileLoader, path))
            (type.getMethod("j", String::class.java).invoke(fileLoader, path) as InputStream).use {
                assertArrayEquals(expected, it.readBytes())
            }
            // Explicitly document the stock parser's platform-independent spelling rule.
            val windows = "D:\\地图\\地图 空格.tmx"
            assertEquals(true, absolute.invoke(fileLoader, windows))
            assertEquals(false, absolute.invoke(fileLoader, windows.replace('\\', '/')))
            assertEquals(true, absolute.invoke(fileLoader, "/srv/maps/地图 空格.tmx"))
            assertEquals(true, absolute.invoke(fileLoader, "\\\\server\\share\\地图.tmx"))
        }
    }
}
