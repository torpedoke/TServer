package tserver.headless.official115

import java.lang.reflect.InvocationTargetException
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes

class Official115ChecksumAdmissionPatchBehaviorTest {
    @Test
    fun `patched registration branch calls policy with connection name and ip`() {
        val names = listOf(
            "com.corrodinggames.rts.gameFramework.l",
            "com.corrodinggames.rts.gameFramework.j.c",
            "com.corrodinggames.rts.gameFramework.j.au",
            "com.corrodinggames.rts.gameFramework.j.ad",
        )
        val classes = mapOf(
            names[0] to engineBytes(),
            names[1] to connectionBytes(),
            names[2] to packetBytes(),
            names[3] to registrationBytes(),
        )
        val loader = ByteLoader(classes, javaClass.classLoader)
        val adType = loader.loadClass(names[3])
        val auType = loader.loadClass(names[2])
        val connectionType = loader.loadClass(names[1])
        val ad = adType.getConstructor().newInstance()
        val au = auType.getConstructor().newInstance()
        val connection = connectionType.getConstructor().newInstance()
        auType.getField("a").set(au, connection)
        val register = adType.getMethod("c", auType)

        try {
            Official115ChecksumAdmission.install(
                ad,
                Official115ChecksumAdmissionPolicy { actual, name, ip ->
                    actual === connection && name == "Alice" && ip == "1.2.3.4"
                },
            )
            assertDoesNotThrow { register.invoke(ad, au) }
            Official115ChecksumAdmission.install(
                ad,
                Official115ChecksumAdmissionPolicy { _, _, _ -> false },
            )
            val failure = assertThrows(InvocationTargetException::class.java) {
                register.invoke(ad, au)
            }
            assertEquals(RuntimeException::class.java, failure.cause?.javaClass)
        } finally {
            Official115ChecksumAdmission.clear(ad)
        }
    }

    private fun engineBytes(): ByteArray {
        val name = "com/corrodinggames/rts/gameFramework/l"
        return classWriter(name) { writer ->
            constructor(writer, "java/lang/Object")
            writer.visitMethod(Opcodes.ACC_PUBLIC, "z", "()I", null, null).apply {
                visitCode()
                visitIntInsn(Opcodes.BIPUSH, 9)
                visitInsn(Opcodes.IRETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
    }

    private fun connectionBytes(): ByteArray {
        val name = "com/corrodinggames/rts/gameFramework/j/c"
        return classWriter(name) { writer ->
            constructor(writer, "java/lang/Object")
            writer.visitMethod(Opcodes.ACC_PUBLIC, "f", "()Ljava/lang/String;", null, null).apply {
                visitCode()
                visitLdcInsn("1.2.3.4")
                visitInsn(Opcodes.ARETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }
    }

    private fun packetBytes(): ByteArray {
        val name = "com/corrodinggames/rts/gameFramework/j/au"
        val connection = "Lcom/corrodinggames/rts/gameFramework/j/c;"
        return classWriter(name) { writer ->
            writer.visitField(Opcodes.ACC_PUBLIC, "a", connection, null, null).visitEnd()
            constructor(writer, "java/lang/Object")
        }
    }

    private fun registrationBytes(): ByteArray {
        val name = "com/corrodinggames/rts/gameFramework/j/ad"
        val patchedOwner = "com/corrodinggames/rts/gameFramework/j/ad"
        val packet = "Lcom/corrodinggames/rts/gameFramework/j/au;"
        val connection = "com/corrodinggames/rts/gameFramework/j/c"
        val engine = "com/corrodinggames/rts/gameFramework/l"
        return classWriter(name) { writer ->
            constructor(writer, "java/lang/Object")
            writer.visitMethod(Opcodes.ACC_PUBLIC, "c", "($packet)V", null, null).apply {
                visitCode()
                // 局部变量编号对齐真实 1.15 ad.c(au)：2=engine、4=connection、9=name、12=checksum。
                visitTypeInsn(Opcodes.NEW, engine)
                visitInsn(Opcodes.DUP)
                visitMethodInsn(Opcodes.INVOKESPECIAL, engine, "<init>", "()V", false)
                visitVarInsn(Opcodes.ASTORE, 2)
                visitVarInsn(Opcodes.ALOAD, 1)
                visitFieldInsn(Opcodes.GETFIELD, patchedOwner.replace("/ad", "/au"), "a",
                    "L$connection;")
                visitVarInsn(Opcodes.ASTORE, 4)
                visitLdcInsn("Alice")
                visitVarInsn(Opcodes.ASTORE, 9)
                visitIntInsn(Opcodes.BIPUSH, 123)
                visitVarInsn(Opcodes.ISTORE, 12)
                visitVarInsn(Opcodes.ILOAD, 12)
                visitVarInsn(Opcodes.ALOAD, 2)
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, engine, "z", "()I", false)
                val success = org.objectweb.asm.Label()
                visitJumpInsn(Opcodes.IF_ICMPEQ, success)
                visitTypeInsn(Opcodes.NEW, "java/lang/RuntimeException")
                visitInsn(Opcodes.DUP)
                visitLdcInsn("kicked")
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/RuntimeException", "<init>",
                    "(Ljava/lang/String;)V", false)
                visitInsn(Opcodes.ATHROW)
                visitLabel(success)
                visitInsn(Opcodes.RETURN)
                visitMaxs(0, 0)
                visitEnd()
            }
        }.let { original ->
            // 补丁要求原方法中存在真实的 l.z() 调用；上面的字节码已经满足。
            Official115ChecksumAdmissionPatch.patch(original)
        }
    }

    private fun constructor(writer: ClassWriter, superName: String) {
        writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, superName, "<init>", "()V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }
    }

    private fun classWriter(name: String, body: (ClassWriter) -> Unit): ByteArray {
        val writer = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, name, null,
            "java/lang/Object", null)
        body(writer)
        writer.visitEnd()
        return writer.toByteArray()
    }

    private class ByteLoader(
        private val classes: Map<String, ByteArray>,
        parent: ClassLoader,
    ) : ClassLoader(parent) {
        override fun findClass(name: String): Class<*> {
            val bytes = classes[name] ?: throw ClassNotFoundException(name)
            return defineClass(name, bytes, 0, bytes.size)
        }

        override fun loadClass(name: String, resolve: Boolean): Class<*> =
            synchronized(getClassLoadingLock(name)) {
                val loaded = findLoadedClass(name) ?: if (name in classes) findClass(name)
                else super.loadClass(name, false)
                if (resolve) resolveClass(loaded)
                loaded
            }
    }
}
