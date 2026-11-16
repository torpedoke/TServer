package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.VarInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** 验证生成的官方 ac 子类确实覆盖两个连接生命周期重载，而非仅有 sink 方法。 */
class Official115NetworkCallbacksTest {
    @Test fun `actual official callback signature forwards sixth argument`() {
        val dir = listOfNotNull(System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of),
            System.getenv("TSERVER_GAME_DIR")?.let(Path::of), Path.of("../dist/dev/tserver/engine/official115"))
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(dir != null, "official engine fixture unavailable")
        java.util.jar.JarFile(requireNotNull(dir).resolve("game-lib.jar").toFile()).use { jar ->
            val node = ClassNode()
            jar.getInputStream(jar.getJarEntry("com/corrodinggames/rts/gameFramework/j/ad.class")).use {
                ClassReader(it).accept(node, 0)
            }
            val desc = "(Lcom/corrodinggames/rts/gameFramework/j/c;Ljava/lang/String;IILjava/lang/String;Lcom/corrodinggames/rts/game/e;)Ljava/lang/String;"
            val method = node.methods.single { m -> m.instructions.toArray().any { it is MethodInsnNode && it.owner == "com/corrodinggames/rts/gameFramework/j/ac" && it.name == "a" && it.desc == desc } }
            val instructions = method.instructions.toArray().filter { it.opcode >= 0 }
            val index = instructions.indexOfFirst { it is MethodInsnNode && it.owner == "com/corrodinggames/rts/gameFramework/j/ac" && it.name == "a" && it.desc == desc }
            val argument = instructions[index - 1] as VarInsnNode
            assertEquals(Opcodes.ALOAD, argument.opcode)
            assertEquals(15, argument.`var`)
            assertEquals(true, instructions.drop(index + 1).any { it is FieldInsnNode && it.opcode == Opcodes.PUTFIELD && it.owner == "com/corrodinggames/rts/gameFramework/j/c" && it.name == "z" })
        }
        Official115ClassLoader.open(requireNotNull(dir), patchRegistrationChecksum = false).use { loader ->
            val callbackType = loader.loadClass("com.corrodinggames.rts.gameFramework.j.ac")
            val connectionType = loader.loadClass("com.corrodinggames.rts.gameFramework.j.c")
            val humanType = loader.loadClass("com.corrodinggames.rts.game.e")
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            val bindings = Official115Bindings.inspect(loader)
            val engine = unsafe.allocateInstance(bindings.gameLogicClass)
            bindings.engineClass.getDeclaredField("al").apply { isAccessible = true }.set(null, engine)
            bindings.engineClass.getField("by").setInt(engine, 42)
            val network = loader.loadClass("com.corrodinggames.rts.gameFramework.j.ad")
            bindings.engineClass.getField("bX").set(engine, unsafe.allocateInstance(network))
            loader.loadClass("com.corrodinggames.rts.game.units.ar").getField("ae").set(null, java.util.ArrayList<Any>())
            val connection = unsafe.allocateInstance(connectionType)
            val player = unsafe.allocateInstance(humanType)
            connectionType.getField("o").set(connection, "resume-query")
            var actual: Any? = null
            val sink = object : Official115CallbackSink {
                override fun beforeRegistrationExisting(connection: Any?, query: String?, existingPlayer: Any?): String? {
                    assertEquals("resume-query", query); actual = existingPlayer; return "blocked"
                }
                override fun controller(connection: Any?) = false
                override fun chat(connection: Any?, first: String?, second: String?) = false
                override fun startSucceeded() {}
            }
            val callback = Official115NetworkCallbacks.create(loader, callbackType, sink)
            val method = callbackType.getMethod("a", connectionType, String::class.java, Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, String::class.java, humanType)
            assertEquals("blocked", method.invoke(callback, connection, "name", 176, 176, "label", player))
            assertSame(player, actual)
        }
    }
    @Test
    fun `generated official callback dispatches registration and close`(@TempDir dir: Path) {
        Files.createDirectory(dir.resolve("libs"))
        val connectionName = "com/corrodinggames/rts/gameFramework/j/c"
        val callbackName = "com/corrodinggames/rts/gameFramework/j/ac"
        val playerName = "com/corrodinggames/rts/game/e"
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { jar ->
            jar.writeClass("$connectionName.class", emptyClass(connectionName))
            jar.writeClass("$playerName.class", emptyClass(playerName))
            jar.writeClass("$callbackName.class", callbacksClass(callbackName, connectionName))
        }
        Official115ClassLoader.open(dir).use { loader ->
            val callbackType = loader.loadClass(callbackName.replace('/', '.'))
            val connection = loader.loadClass(connectionName.replace('/', '.')).getConstructor().newInstance()
            val player = loader.loadClass(playerName.replace('/', '.')).getConstructor().newInstance()
            val facts = mutableListOf<List<Any?>>()
            val sink = object : Official115CallbackSink {
                override fun beforeRegistration(connection: Any?, query: String?): String? = "denied:$query"
                override fun beforeRegistrationExisting(connection: Any?, query: String?, existingPlayer: Any?): String? {
                    facts += listOf("before", connection, query, existingPlayer)
                    return beforeRegistration(connection, query)
                }
                override fun controller(connection: Any?): Boolean = false
                override fun chat(connection: Any?, first: String?, second: String?): Boolean = true
                override fun startSucceeded() {}
                override fun playerRegistered(connection: Any?, name: String?, previousName: String?) {
                    facts += listOf("registered", connection, name, previousName)
                }
                override fun connectionClosed(connection: Any?, name: String?) {
                    facts += listOf("closed", connection, name)
                }
            }
            val callback = Official115NetworkCallbacks.create(loader, callbackType, sink)
            connection.javaClass.getField("o").set(connection, "token")
            assertEquals("denied:token", callbackType.getMethod("a", connection.javaClass, String::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, player.javaClass)
                .invoke(callback, connection, "Alice", 176, 176, "label", player))
            assertSame(callbackType, callback.javaClass.superclass)
            callbackType.getMethod("c", connection.javaClass, String::class.java, String::class.java)
                .invoke(callback, connection, "Alice", "old")
            callbackType.getMethod("b", connection.javaClass, String::class.java)
                .invoke(callback, connection, "Alice")
            assertEquals(listOf(
                listOf("before", connection, "token", player),
                listOf("registered", connection, "Alice", "old"),
                listOf("closed", connection, "Alice"),
            ), facts)
        }
    }

    private fun emptyClass(name: String) = ClassWriter(ClassWriter.COMPUTE_MAXS).run {
        visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
        visitField(Opcodes.ACC_PUBLIC, "o", "Ljava/lang/String;", null, null).visitEnd()
        visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode(); visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
        visitEnd(); toByteArray()
    }

    private fun callbacksClass(name: String, connection: String) = ClassWriter(ClassWriter.COMPUTE_MAXS).run {
        visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
        visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode(); visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
        fun stub(method: String, descriptor: String, result: (org.objectweb.asm.MethodVisitor.() -> Unit)? = null) {
            visitMethod(Opcodes.ACC_PUBLIC, method, descriptor, null, null).apply {
                visitCode()
                if (result == null) visitInsn(Opcodes.RETURN) else result()
                visitMaxs(0, 0); visitEnd()
            }
        }
        stub("a", "(L$connection;)Z") { visitInsn(Opcodes.ICONST_0); visitInsn(Opcodes.IRETURN) }
        stub("b", "(L$connection;)Z") { visitInsn(Opcodes.ICONST_0); visitInsn(Opcodes.IRETURN) }
        stub("a", "(L$connection;Ljava/lang/String;Ljava/lang/String;)Z") {
            visitInsn(Opcodes.ICONST_1); visitInsn(Opcodes.IRETURN)
        }
        stub("b", "()V")
        stub("a", "(L$connection;Ljava/lang/String;IILjava/lang/String;Lcom/corrodinggames/rts/game/e;)Ljava/lang/String;") {
            visitInsn(Opcodes.ACONST_NULL); visitInsn(Opcodes.ARETURN)
        }
        stub("b", "(L$connection;Ljava/lang/String;)V")
        stub("c", "(L$connection;Ljava/lang/String;Ljava/lang/String;)V")
        visitEnd(); toByteArray()
    }

    private fun JarOutputStream.writeClass(entry: String, bytes: ByteArray) {
        putNextEntry(JarEntry(entry)); write(bytes); closeEntry()
    }
}
