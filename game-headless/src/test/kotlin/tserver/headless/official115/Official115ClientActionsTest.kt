package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

class Official115ClientActionsTest {
    class Action(@JvmField val value: String) { fun a() = value }
    class Command(@JvmField var k: Action? = null, @JvmField var allow: Boolean = true) {
        @JvmField var j: Any? = null
        var validations = 0
        fun l(): Boolean { validations++; return allow }
    }

    @Test fun `protected action is denied while normal commands retain official validation`() {
        val loader = javaClass.classLoader
        Official115ClientActions.register(loader, setOf("deployment/csw3"))
        try {
            val blocked = Command(Action("csw3"))
            assertFalse(Official115ClientActions.validate(blocked))
            assertEquals(0, blocked.validations)
            val normal = Command(Action("normal"))
            assertTrue(Official115ClientActions.validate(normal))
            assertEquals(1, normal.validations)
            val rejected = Command(null, false)
            assertFalse(Official115ClientActions.validate(rejected))
            assertEquals(1, rejected.validations)
            assertEquals(1L, Official115ClientActions.rejected(loader))
            assertFalse(Official115ClientActions.validate(Any()), "绑定失败必须拒绝")
        } finally { Official115ClientActions.unregister(loader) }
        assertTrue(Official115ClientActions.validate(Command(Action("csw3"))))
    }

    @Test fun `patch intercepts only inbound validation and is idempotent`() {
        val bytes = fixture()
        val patched = Official115ClientActionPatch.patch(bytes, true)
        assertArrayEquals(patched, Official115ClientActionPatch.patch(patched, true))
        var bridges = 0
        var hostValidation = 0
        ClassReader(patched).accept(object : ClassVisitor(Opcodes.ASM9) {
            override fun visitMethod(a: Int, name: String, desc: String, sig: String?, ex: Array<out String>?): MethodVisitor =
                object : MethodVisitor(Opcodes.ASM9) {
                    override fun visitMethodInsn(o: Int, owner: String, n: String, d: String, itf: Boolean) {
                        if (owner.endsWith("/Official115ClientActions")) bridges++
                        if (name == "host" && n == "l") hostValidation++
                    }
                }
        }, 0)
        assertEquals(1, bridges)
        assertEquals(1, hostValidation)
        assertThrows(IllegalStateException::class.java) { Official115ClientActionPatch.patch(fixture(false), true) }
    }

    @Test fun `actual official jar has exactly the validated inbound hook`() {
        val home = System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of)
        assumeTrue(home != null && Files.isRegularFile(home.resolve("game-lib.jar")), "需要 TSERVER_TEST_ENGINE_DIR")
        JarFile(home!!.resolve("game-lib.jar").toFile()).use { jar ->
            val bytes = jar.getInputStream(jar.getJarEntry("com/corrodinggames/rts/gameFramework/j/ad.class")).use { it.readAllBytes() }
            val patched = Official115ClientActionPatch.patch(bytes, true)
            assertFalse(bytes.contentEquals(patched))
            assertArrayEquals(patched, Official115ClientActionPatch.patch(patched, true))
        }
        Official115ClassLoader.open(home, serverOnlyActions = setOf("deployment/csw3")).use { loader ->
            Class.forName(Official115NetworkEnginePatch.TARGET, false, loader)
            val commandType = loader.loadClass("com.corrodinggames.rts.gameFramework.e")
            val controllerType = loader.loadClass("com.corrodinggames.rts.gameFramework.c")
            val command = commandType.getConstructor(controllerType).newInstance(null)
            val actionType = loader.loadClass("com.corrodinggames.rts.game.units.a.c")
            commandType.getField("k").set(command, actionType.getMethod("a", String::class.java).invoke(null, "csw3"))
            assertFalse(Official115ClientActions.validate(command))
            assertEquals(1L, Official115ClientActions.rejected(loader))
        }
    }

    private fun fixture(withInbound: Boolean = true): ByteArray {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, "com/corrodinggames/rts/gameFramework/j/ad", null, "java/lang/Object", null)
        fun method(name: String, desc: String) {
            val mv = writer.visitMethod(Opcodes.ACC_PUBLIC, name, desc, null, null)
            mv.visitCode(); mv.visitInsn(Opcodes.ACONST_NULL)
            mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "com/corrodinggames/rts/gameFramework/e", "l", "()Z", false)
            mv.visitInsn(Opcodes.POP); mv.visitInsn(Opcodes.RETURN); mv.visitMaxs(1, 2); mv.visitEnd()
        }
        if (withInbound) method("a", "(Lcom/corrodinggames/rts/gameFramework/j/au;)V")
        method("host", "()V")
        writer.visitEnd()
        return writer.toByteArray()
    }
}
