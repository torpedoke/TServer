package tserver.headless.official115

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test

class Official115ChecksumAdmissionPatchTest {
    @Test
    fun `real official 115 registration checksum branch is patched once`() {
        val gameDir = listOfNotNull(
            System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("dist/dev/tserver/engine/official115"),
            Path.of("../dist/dev/tserver/engine/official115"),
        ).firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) }
        assumeTrue(gameDir != null, "本机未提供官方引擎目录，跳过可选真实字节码验证")
        val bytes = JarFile(gameDir!!.resolve("game-lib.jar").toFile()).use { jar ->
            val entry = requireNotNull(jar.getJarEntry("com/corrodinggames/rts/gameFramework/j/ad.class"))
            jar.getInputStream(entry).use { it.readBytes() }
        }
        val announcements = Official115ClientActionPatch.patch(Official115NetworkEnginePatch.patch(bytes), true)
        val patched = Official115ChecksumAdmissionPatch.patch(announcements)
        assertFalse(bytes.contentEquals(patched))
        assertArrayEquals(patched, Official115ChecksumAdmissionPatch.patch(patched))
        assertArrayEquals(patched, Official115ClientActionPatch.patch(patched, true))
    }
}
