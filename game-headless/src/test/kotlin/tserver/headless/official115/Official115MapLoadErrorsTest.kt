package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.*
import org.objectweb.asm.tree.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.concurrent.Executors

class Official115MapLoadErrorsTest {
    @Test fun scopedCaptureRetainsOnlyFirstConcreteErrorAndNeverLeaksIntoAnotherAttemptOrThread() {
        val first = IllegalArgumentException("only orthogonal")
        Official115MapLoadErrors.record(Exception("outside"))
        assertEquals(7, Official115MapLoadErrors.capture { 7 })
        val thrown = assertThrows(IllegalArgumentException::class.java) {
            Official115MapLoadErrors.capture {
                Official115MapLoadErrors.record(first)
                Official115MapLoadErrors.record(IllegalStateException("cleanup"))
                1
            }
        }
        assertSame(first, thrown)
        assertEquals(8, Official115MapLoadErrors.capture { 8 })
        val worker = Executors.newSingleThreadExecutor()
        try {
            assertEquals(9, Official115MapLoadErrors.capture {
                worker.submit { Official115MapLoadErrors.record(Exception("other thread")) }.get()
                9
            })
        } finally { worker.shutdownNow() }
        assertThrows(IllegalStateException::class.java) {
            Official115MapLoadErrors.capture { Official115MapLoadErrors.capture { 1 } }
        }
        assertEquals(10, Official115MapLoadErrors.capture { 10 })
    }

    @Test fun actualStockBytecodeRetainsPrintHandlerAndInsertsExactlyOneCopyOnlyHook() {
        val game = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("../dist/dev/tserver/engine/official115"))
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) }
        assumeTrue(game != null, "official engine fixture unavailable")
        val original = JarFile(game!!.resolve("game-lib.jar").toFile()).use { jar ->
            jar.getInputStream(jar.getJarEntry("com/corrodinggames/rts/game/i.class")).use { it.readBytes() }
        }
        val patched = Official115MapLoadFailurePatch.patch(original)
        assertArrayEquals(patched, Official115MapLoadFailurePatch.patch(patched))
        val node = ClassNode().also { ClassReader(patched).accept(it, 0) }
        val method = node.methods.single { it.name == "a" && it.desc.startsWith("(ZZL") }
        assertEquals(1, method.tryCatchBlocks.count { it.type == "com/corrodinggames/rts/game/b/f" })
        val calls = method.instructions.toArray().filterIsInstance<MethodInsnNode>()
        val hook = calls.single { it.owner.endsWith("Official115MapLoadErrors") && it.name == "record" }
        assertEquals(Opcodes.INVOKESTATIC, hook.opcode)
        assertEquals(Opcodes.DUP, hook.previous.opcode)
        val print = hook.next as MethodInsnNode
        assertEquals("com/corrodinggames/rts/game/b/f", print.owner)
        assertEquals("printStackTrace", print.name)
        assertEquals("()V", print.desc)
        // Drift in the selected handler fails closed instead of silently losing the real error.
        print.name = "other"
        method.instructions.remove(hook)
        val changed = ClassWriter(ClassWriter.COMPUTE_MAXS).also(node::accept).toByteArray()
        assertThrows(IllegalStateException::class.java) { Official115MapLoadFailurePatch.patch(changed) }
    }
}
