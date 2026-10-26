package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class Official115RuntimeHomeTest {
    @Test
    fun `isolates writable assets and supports static copy fallback`(@TempDir dir: Path) {
        val game = Files.createDirectory(dir.resolve("game"))
        Files.createDirectories(game.resolve("assets/builtin_mods_enabled/foreign"))
        Files.writeString(game.resolve("assets/builtin_mods_enabled/foreign/mod-info.txt"), "foreign")
        Files.createDirectories(game.resolve("assets/units"))
        Files.writeString(game.resolve("assets/units/test.ini"), "测试")
        val home = Files.createDirectory(dir.resolve("home"))
        Official115RuntimeHome.prepare(game, home, linkStaticResources = false)
        val writable = home.resolve("assets/builtin_mods_enabled")
        assertFalse(Files.isSymbolicLink(writable))
        assertEquals(0L, Files.list(writable).use { it.count() })
        assertEquals("测试", Files.readString(home.resolve("assets/units/test.ini")))
        Files.writeString(writable.resolve("local"), "local")
        assertFalse(Files.exists(game.resolve("assets/builtin_mods_enabled/local")))
        assertTrue(Files.exists(game.resolve("assets/builtin_mods_enabled/foreign/mod-info.txt")))
    }

    @Test
    fun `rejects homes inside official installation`(@TempDir dir: Path) {
        Files.createDirectory(dir.resolve("assets"))
        val nested = Files.createDirectory(dir.resolve("home"))
        assertThrows(IllegalArgumentException::class.java) { Official115RuntimeHome.prepare(dir, nested) }
        assertThrows(IllegalArgumentException::class.java) { Official115RuntimeHome.prepare(dir, dir) }
    }

    @Test
    fun `rejects symlink writable roots and homes`(@TempDir dir: Path) {
        val outside = Files.createDirectory(dir.resolve("outside"))
        val home = Files.createDirectory(dir.resolve("home"))
        val link = home.resolve("enabled")
        val linked = runCatching { Files.createSymbolicLink(link, outside) }.isSuccess
        assumeTrue(linked, "当前环境不支持符号链接；junction 另行验证")
        assertThrows(IllegalArgumentException::class.java) { Official115RuntimeHome.verifyWritableRoot(link, home) }
        assertThrows(IllegalArgumentException::class.java) { Official115RuntimeHome.createRealDirectory(link) }
        assertTrue(Files.isDirectory(outside))
    }

    @Test
    fun `rejects Windows junction writable roots and home`(@TempDir dir: Path) {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val outside = Files.createDirectory(dir.resolve("outside"))
        val home = Files.createDirectory(dir.resolve("home"))
        val link = home.resolve("enabled")
        val process = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), outside.toString())
            .redirectErrorStream(true).start()
        val output = process.inputStream.readAllBytes()
        check(process.waitFor() == 0) { "创建测试 junction 失败：${String(output)}" }
        try {
            assertThrows(IllegalArgumentException::class.java) { Official115RuntimeHome.verifyWritableRoot(link, home) }
            assertThrows(IllegalArgumentException::class.java) { Official115RuntimeHome.createRealDirectory(link) }
            Files.createDirectory(outside.resolve("assets"))
            assertThrows(IllegalArgumentException::class.java) { Official115RuntimeHome.prepare(outside, link) }
        } finally { Files.delete(link) }
        assertTrue(Files.isDirectory(outside))
    }
}
