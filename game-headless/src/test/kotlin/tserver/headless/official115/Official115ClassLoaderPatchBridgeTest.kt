package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/**
 * 类加载桥的可执行证据：临时 jar 里的类使用真实 FQN，必须经过
 * [Official115ClassLoader.findClass] 的补丁路径，再由父加载器解析宿主的接点类。
 *
 * 与 [Official115NetworkEnginePatchTest] 的区别：那里直接给字节码打补丁再用自带
 * ClassLoader 定义；这里走生产加载器与真实反射调用 [Official115ReturnAnnouncements.dispatch]。
 */
class Official115ClassLoaderPatchBridgeTest {
    private val fqn = Official115NetworkEnginePatch.TARGET

    @Test
    fun `patched official class announces only outside the managed synchronous scope`(@TempDir dir: Path) {
        verifyAnnouncementBridge(dir)
        // 不依赖 GC 或尽力清理：加载器关闭后必须能立刻删除官方 JAR。
        Files.delete(dir.resolve("game-lib.jar"))
    }

    @Test
    fun `direct ingress query logs capacity deferred registration and retirement patches coexist`() {
        val home = listOfNotNull(
            System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("../dist/dev/tserver/engine/official115"),
        ).firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) }
        assumeTrue(home != null, "Official engine fixture unavailable")
        // Use the full production patch combination, without initializing the engine or listening.
        Official115ClassLoader.open(requireNotNull(home), registrationSuspensionEnabled = true,
            requestedCapacity = 16, retirementSerializationEnabled = true).use { loader ->
            assertTrue(loader.registrationSuspensionEnabled)
            assertTrue(loader.retirementSerializationEnabled)
            val network = Class.forName(Official115RegistrationPatch.TARGET, false, loader)
            assertSame(loader, network.classLoader)
            val packet = loader.loadClass("com.corrodinggames.rts.gameFramework.j.au")
            assertNotNull(network.getDeclaredMethod(Official115RegistrationPatch.ORIGINAL_SYSTEM, packet))
            assertNotNull(loader.loadClass(Official115DirectModSyncPatch.TARGET).getMethod("run"))
            val connection = loader.loadClass(Official115ConnectionRetirementPatch.TARGET)
            assertNotNull(connection.getDeclaredMethod(Official115ConnectionRetirementPatch.ORIGINAL_REMOTE,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, String::class.java))
            assertNotNull(connection.getDeclaredMethod(Official115ConnectionRetirementPatch.ORIGINAL_LOCAL))
            assertNotNull(loader.loadClass(Official115ConnectionRetirementPatch.SEND_WORKER).getMethod("run"))
        }
    }

    private fun verifyAnnouncementBridge(dir: Path) {
        writeGameJar(dir)
        // 宿主自己没有这个官方类；能执行说明补丁与接点都来自隔离加载器加父委派。
        assertThrows(ClassNotFoundException::class.java) {
            Class.forName(fqn, false, this@Official115ClassLoaderPatchBridgeTest.javaClass.classLoader)
        }

        // 这个夹具只模拟返厅调用点；不包含真实包 110 或 query 日志，关闭相应补丁。
        Official115ClassLoader.open(dir, patchRegistrationChecksum = false, patchQueryLogs = false).use { loader ->
            val type = Class.forName(fqn, true, loader)
            assertSame(loader, type.classLoader)
            val engine = type.getConstructor().newInstance()
            @Suppress("UNCHECKED_CAST")
            val sent = type.getField("sent").get(engine) as MutableList<String>
            val schedule = type.getMethod("d", Float::class.javaPrimitiveType)
            val five = Official115ReturnAnnouncementPolicy.officialText(5)

            // 默认 mode：同步范围外调用照常广播（走接点透传到官方 j(String)）。
            schedule.invoke(engine, 5f)
            assertEquals(listOf(five), sent)

            // mode=false 且在同步范围内：也不得吞掉官方通知。
            Official115ReturnAnnouncements.begin(engine, managed = false, expected = five).use {
                schedule.invoke(engine, 5f)
            }
            assertEquals(listOf(five, five), sent)

            // managed 且同步范围内：只有接点真的被注入才可能不广播。
            Official115ReturnAnnouncements.begin(engine, managed = true, expected = five).use {
                schedule.invoke(engine, 5f)
            }
            assertEquals(listOf(five, five), sent)

            // 作用域关闭后恢复透传。
            schedule.invoke(engine, 5f)
            assertEquals(listOf(five, five, five), sent)
        }
    }

    private fun writeGameJar(dir: Path) {
        Files.createDirectory(dir.resolve("libs"))
        val internalName = fqn.replace('.', '/')
        JarOutputStream(Files.newOutputStream(dir.resolve("game-lib.jar"))).use { jar ->
            jar.putNextEntry(JarEntry("$internalName.class"))
            jar.write(adBytes(internalName))
            jar.closeEntry()
        }
    }

    /**
     * 最小官方替身：{@code j(String)} 记一条，{@code d(float)} 内只有这一处调用。
     * 文本分段与真实 jar 不同（这里把空格放在前缀），拼接结果与官方逐字相同。
     */
    private fun adBytes(internalName: String): ByteArray {
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC or Opcodes.ACC_SUPER, internalName, null,
            "java/lang/Object", null)
        writer.visitField(Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, "sent", "Ljava/util/List;", null, null)
            .visitEnd()

        writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitTypeInsn(Opcodes.NEW, "java/util/ArrayList")
            visitInsn(Opcodes.DUP)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/ArrayList", "<init>", "()V", false)
            visitFieldInsn(Opcodes.PUTFIELD, internalName, "sent", "Ljava/util/List;")
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        writer.visitMethod(Opcodes.ACC_PUBLIC, "j", "(Ljava/lang/String;)V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitFieldInsn(Opcodes.GETFIELD, internalName, "sent", "Ljava/util/List;")
            visitVarInsn(Opcodes.ALOAD, 1)
            visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/List", "add", "(Ljava/lang/Object;)Z", true)
            visitInsn(Opcodes.POP)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        writer.visitMethod(Opcodes.ACC_PUBLIC, "d", "(F)V", null, null).apply {
            visitCode()
            visitVarInsn(Opcodes.ALOAD, 0)
            visitTypeInsn(Opcodes.NEW, "java/lang/StringBuilder")
            visitInsn(Opcodes.DUP)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/StringBuilder", "<init>", "()V", false)
            visitLdcInsn("Game ended by host. Returning to battleroom in ")
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
            visitVarInsn(Opcodes.FLOAD, 1)
            visitInsn(Opcodes.F2I)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(I)Ljava/lang/StringBuilder;", false)
            visitLdcInsn(" seconds...")
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "append",
                "(Ljava/lang/String;)Ljava/lang/StringBuilder;", false)
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/StringBuilder", "toString",
                "()Ljava/lang/String;", false)
            // 唯一一次 j(String)：接点替换的就是这一条。
            visitMethodInsn(Opcodes.INVOKEVIRTUAL, internalName, "j", "(Ljava/lang/String;)V", false)
            visitInsn(Opcodes.RETURN)
            visitMaxs(0, 0)
            visitEnd()
        }

        writer.visitEnd()
        return writer.toByteArray()
    }
}
