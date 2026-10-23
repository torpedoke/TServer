package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipException

class Official115ClassLoaderTest {
    private val probeName = "com.corrodinggames.fixture.LoaderProbe"
    private val hostLoader = javaClass.classLoader

    @Test
    fun `official class has its own identity and is not initialized`(@TempDir dir: Path) {
        prepare(dir, withProbe = true)
        Official115ClassLoader.open(dir).use { loader ->
            val childClass = Class.forName(probeName, false, loader)
            assertSame(loader, childClass.classLoader)
            assertNotSame(Class.forName(probeName, false, hostLoader), childClass)
            assertSame(childClass, loader.loadClass(probeName))
            assertSame(GameSessionMarker::class.java, loader.loadClass(GameSessionMarker::class.java.name))
        }
    }

    @Test
    fun `official class missing from jars is not borrowed from host`(@TempDir dir: Path) {
        prepare(dir, withProbe = false)
        Official115ClassLoader.open(dir).use { loader ->
            assertThrows(ClassNotFoundException::class.java) { loader.loadClass(probeName) }
        }
    }

    @Test
    fun `dependencies in libs are available`(@TempDir dir: Path) {
        prepare(dir, withProbe = false)
        writeJar(dir.resolve("libs/dependency.jar"), withProbe = true)
        Official115ClassLoader.open(dir).use { loader ->
            assertSame(loader, loader.loadClass(probeName).classLoader)
        }
    }

    @Test
    fun `missing directory or damaged jar fails early`(@TempDir dir: Path) {
        assertThrows(IllegalArgumentException::class.java) { Official115ClassLoader.open(dir) }
        Files.createDirectory(dir.resolve("libs"))
        Files.write(dir.resolve("game-lib.jar"), byteArrayOf(1))
        assertThrows(ZipException::class.java) { Official115ClassLoader.open(dir) }
    }

    private fun prepare(dir: Path, withProbe: Boolean) {
        Files.createDirectory(dir.resolve("libs"))
        writeJar(dir.resolve("game-lib.jar"), withProbe)
    }

    private fun writeJar(path: Path, withProbe: Boolean) {
        JarOutputStream(Files.newOutputStream(path)).use { jar ->
            if (withProbe) {
                val entry = probeName.replace('.', '/') + ".class"
                jar.putNextEntry(JarEntry(entry))
                requireNotNull(hostLoader.getResourceAsStream(entry)).use { it.copyTo(jar) }
                jar.closeEntry()
            }
        }
    }
}

private class GameSessionMarker
