package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** 验证生成的官方 ac 子类确实覆盖两个连接生命周期重载，而非仅有 sink 方法。 */
class Official115NetworkCallbacksTest {
    @Test
    fun `generated official callback dispatches registration and close`(@TempDir dir: Path) {
        Files.createDirectory(dir.resolve("libs"))
        val connectionName = "com/corrodinggames/rts/gameFramework/j/c"
        val callbackName = "com/corrodinggames/rts/gameFramework/j/ac"
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { jar ->
            jar.writeClass("$connectionName.class", emptyClass(connectionName))
            jar.writeClass("$callbackName.class", callbacksClass(callbackName, connectionName))
        }
        Official115ClassLoader.open(dir).use { loader ->
            val callbackType = loader.loadClass(callbackName.replace('/', '.'))
            val connection = loader.loadClass(connectionName.replace('/', '.')).getConstructor().newInstance()
            val facts = mutableListOf<List<Any?>>()
            val sink = object : Official115CallbackSink {
                override fun beforeRegistration(connection: Any?, query: String?): String? = "denied:$query"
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
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java, Any::class.java)
                .invoke(callback, connection, "Alice", 176, 176, "label", null))
            assertSame(callbackType, callback.javaClass.superclass)
            callbackType.getMethod("c", connection.javaClass, String::class.java, String::class.java)
                .invoke(callback, connection, "Alice", "old")
            callbackType.getMethod("b", connection.javaClass, String::class.java)
                .invoke(callback, connection, "Alice")
            assertEquals(listOf(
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
        stub("a", "(L$connection;Ljava/lang/String;IILjava/lang/String;Ljava/lang/Object;)Ljava/lang/String;") {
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
