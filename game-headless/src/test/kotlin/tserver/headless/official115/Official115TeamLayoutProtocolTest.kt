package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

/** Locks down the actual PC 1.15 UI boundary; a relay host screenshot is not a remote API. */
class Official115TeamLayoutProtocolTest {
    @Test fun stockSetTeamsIsServerLocalWithFourPresetsAndNoProxyCommand() {
        val gameDir = listOfNotNull(System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
            Path.of("dist/dev/tserver/engine/official115"), Path.of("../dist/dev/tserver/engine/official115"))
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) }
        assumeTrue(gameDir != null, "未提供官方引擎 JAR，跳过字节码契约核对")
        JarFile(gameDir!!.resolve("game-lib.jar").toFile()).use { jar ->
            fun bytes(type: String) = jar.getInputStream(requireNotNull(jar.getJarEntry(type + ".class"))).use { it.readBytes() }
            val net = "com/corrodinggames/rts/gameFramework/j/ad"
            val layout = "com/corrodinggames/rts/gameFramework/j/am"
            val fields = mutableListOf<String>()
            val calls = mutableListOf<Triple<String, String, String>>()
            val strings = mutableListOf<String>()
            ClassReader(bytes("com/corrodinggames/librocket/scripts/Multiplayer")).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                    if (name != "teamsSet_apply" || descriptor != "()V") return null
                    return object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
                            fields += owner + "." + name + ":" + descriptor
                        }
                        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
                            calls += Triple(owner, name, descriptor)
                        }
                        override fun visitLdcInsn(value: Any?) { if (value is String) strings += value }
                    }
                }
            }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            assertTrue(net + ".C:Z" in fields, "Only the real host applies layouts")
            assertFalse(net + ".H:Z" in fields, "Proxy-controller status does not authorize this UI path")
            assertTrue(strings.containsAll(listOf("2t", "3t", "FFA", "spectators")))
            assertFalse(strings.any { it.startsWith("-team", true) || it.startsWith("-qc", true) })
            assertEquals(4, calls.count { it == Triple(net, "a", "(L" + layout + ";)V") })
            assertFalse(calls.any { it.first == net && "Ljava/lang/String;" in it.third }, "No remote text layout request is sent")
            val presets = mutableListOf<String>()
            ClassReader(bytes(layout)).accept(object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?, exceptions: Array<out String>?): MethodVisitor? =
                    if (name == "<clinit>") object : MethodVisitor(Opcodes.ASM9) {
                        override fun visitLdcInsn(value: Any?) { if (value is String) presets += value }
                    } else null
            }, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
            assertEquals(setOf("layout_2sides", "layout_3sides", "layout_ffa", "layout_spectators"), presets.toSet())
        }
    }
}
