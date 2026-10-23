package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.EnginePhase
import tserver.game.LockstepCommand
import tserver.game.MatchGeneration
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.game.Submission
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarOutputStream
import java.util.jar.JarEntry

class Official115AdapterTest {
    @Test
    fun `unloaded adapter rejects operations and returns an empty snapshot`() {
        val adapter = Official115Adapter()

        assertEquals(EnginePhase.ABSENT, adapter.report().phase)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION), adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), adapter.openLobby())
        assertTrue(adapter.snapshot().players.isEmpty())
        assertEquals(adapter.report().generation, adapter.snapshot().generation)
        assertEquals(
            Submission.Rejected(RejectReason.UNSUPPORTED),
            adapter.submit(LockstepCommand(MatchGeneration(0), "spawn", emptyMap(), null)),
        )
    }

    @Test
    fun `load checks entry and delegates startup to internal runtime`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val adapter = testAdapter(dir)

        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.load())
        // 使用测试运行对象，官方签名替身本身不会被初始化。
        assertEquals(EnginePhase.READY, adapter.report().phase)
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        assertEquals(EnginePhase.LOBBY, adapter.report().phase)
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.load())
    }

    @Test
    fun `load rejects a directory missing game-lib jar or assets`(@TempDir dir: Path) {
        val adapter = testAdapter(dir)

        assertEquals(OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION), adapter.load())
        assertEquals(EnginePhase.ABSENT, adapter.report().phase)

        // 只有 game-lib.jar，缺 assets/ 也拒绝。
        Files.write(dir.resolve("game-lib.jar"), byteArrayOf(1))
        val adapterWithoutAssets = testAdapter(dir)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION), adapterWithoutAssets.load())
        assertEquals(EnginePhase.ABSENT, adapterWithoutAssets.report().phase)
    }

    @Test
    fun `load rejects missing libs`(@TempDir dir: Path) {
        Files.createDirectory(dir.resolve("assets"))
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { }
        val adapter = testAdapter(dir)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_CONFIGURATION), adapter.load())
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test
    fun `damaged jar is rejected and a corrected directory can be retried`(@TempDir dir: Path) {
        prepareDirectory(dir)
        Files.write(dir.resolve("game-lib.jar"), byteArrayOf(1))
        val adapter = testAdapter(dir)
        assertEquals(OperationResult.Rejected(RejectReason.LOAD_FAILED), adapter.load())
        assertEquals(EnginePhase.ABSENT, adapter.report().phase)
        writeEngineJar(dir)
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    private fun prepareDirectory(dir: Path) {
        Files.createDirectory(dir.resolve("assets"))
        Files.createDirectory(dir.resolve("libs"))
        writeEngineJar(dir)
    }

    @Test
    fun `rejected hosting never publishes lobby and can be retried`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var calls = 0
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                private var active = false
                override val lobbyOpen: Boolean get() = active
                override fun start() { }
                override fun openLobby(): Boolean {
                    active = calls++ > 0
                    return active
                }
                override fun close() { active = false }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.OPEN_FAILED), adapter.openLobby())
        assertEquals(EnginePhase.READY, adapter.report().phase)
        assertEquals(OperationResult.Accepted, adapter.openLobby())
        assertEquals(EnginePhase.LOBBY, adapter.report().phase)
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test
    fun `uncertain hosting failure closes session instead of retrying`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var closed = false
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                override fun start() { }
                override fun openLobby(): Boolean = throw java.util.concurrent.TimeoutException()
                override fun close() { closed = true }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.OPEN_FAILED), adapter.openLobby())
        assertTrue(closed)
        assertEquals(EnginePhase.DESTROYED, adapter.report().phase)
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.openLobby())
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    @Test
    fun `failed stop preserves resources for destroy retry`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var stops = 0
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                override fun start() { }
                override fun close() {
                    if (stops++ == 0) throw java.io.IOException("模拟停止失败")
                }
            }
        }
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.RELEASE_FAILED), adapter.destroy())
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.load())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(2, stops)
    }

    @Test
    fun `empty jar and missing dependency fail inspection but allow retry`(@TempDir dir: Path) {
        prepareDirectory(dir)
        val adapter = testAdapter(dir)
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { }
        assertEquals(OperationResult.Rejected(RejectReason.LOAD_FAILED), adapter.load())
        writeEngineJar(dir, omitCallback = true)
        assertEquals(OperationResult.Rejected(RejectReason.LOAD_FAILED), adapter.load())
        assertEquals(EnginePhase.ABSENT, adapter.report().phase)
        writeEngineJar(dir)
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.destroy())
    }

    private fun writeEngineJar(dir: Path, omitCallback: Boolean = false) {
        val entries = listOf(
            "android/content/Context.class",
            "com/corrodinggames/rts/gameFramework/l.class",
            "com/corrodinggames/rts/game/i.class",
        ) + if (omitCallback) emptyList() else listOf("com/corrodinggames/rts/gameFramework/n.class")
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { jar ->
            for (entry in entries) {
                jar.putNextEntry(JarEntry(entry))
                requireNotNull(javaClass.classLoader.getResourceAsStream(entry)).use { it.copyTo(jar) }
                jar.closeEntry()
            }
        }
    }

    // 最小入口替身不包含完整无头类，使用内部准备入口隔离测试职责。
    private fun testAdapter(dir: Path) = Official115Adapter(dir) { _, _ ->
        object : Official115Engine {
            private var hosting = false
            override val lobbyOpen: Boolean get() = hosting
            override fun openLobby(): Boolean {
                hosting = true
                return true
            }
            override fun start() {
                assertTrue(Thread.currentThread().name.startsWith("tserver-official115-init"))
            }
            override fun close() { hosting = false }
        }
    }

    @Test
    fun `preparation failure releases worker and permits retry`(@TempDir dir: Path) {
        prepareDirectory(dir)
        var attempts = 0
        val threads = mutableListOf<Thread>()
        val adapter = Official115Adapter(dir) { _, _ ->
            object : Official115Engine {
                override fun start() {
                    threads += Thread.currentThread()
                    if (attempts++ == 0) error("模拟无头准备失败")
                }
                override fun close() { }
            }
        }
        assertEquals(OperationResult.Rejected(RejectReason.LOAD_FAILED), adapter.load())
        assertTrue(!threads.first().isAlive)
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(OperationResult.Accepted, adapter.load())
        assertEquals(2, attempts)
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertTrue(threads.none { it.isAlive })
    }

    @Test
    fun `destroy is repeatable and closes later operations`() {
        val adapter = Official115Adapter()

        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(OperationResult.Accepted, adapter.destroy())
        assertEquals(EnginePhase.DESTROYED, adapter.report().phase)
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.load())
        assertEquals(OperationResult.Rejected(RejectReason.DESTROYED), adapter.sendChat("x"))
        assertEquals(
            Submission.Rejected(RejectReason.DESTROYED),
            adapter.submit(LockstepCommand(MatchGeneration(0), "spawn", emptyMap(), null)),
        )
    }
}
