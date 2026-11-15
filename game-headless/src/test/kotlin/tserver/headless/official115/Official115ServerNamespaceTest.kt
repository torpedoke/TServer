package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.IntInsnNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import sun.misc.Unsafe
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile

class Official115ServerNamespaceTest {
    class Settings(@JvmField var networkServerId: String? = "previous")

    @Test fun `configured namespace is exact repeatable and optional without touching preferences`() {
        val settings = Settings()
        Official115ServerNamespace.apply(settings, null)
        assertEquals("previous", settings.networkServerId)
        Official115ServerNamespace.apply(Any(), null)
        val namespace = "841fa8b5-4c02-4d08-a542-8e53f97d750a"
        repeat(2) { Official115ServerNamespace.apply(settings, namespace) }
        assertEquals(namespace, settings.networkServerId)
        assertThrows(NoSuchFieldException::class.java) { Official115ServerNamespace.apply(Any(), namespace) }
    }

    @Test fun `invalid configured namespace is rejected before loading or listening`() {
        listOf("", " ", "id\n", "id\u0000", "x".repeat(129)).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { Official115Adapter(serverNamespace = value) }
        }
        Official115Adapter(serverNamespace = null)
        Official115Adapter(serverNamespace = "shared-server-namespace")
    }

    @Test fun `actual official jar packet161 and fingerprint derivation use the configured settings field`() {
        val dir = listOfNotNull(System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of),
            System.getenv("TSERVER_GAME_DIR")?.let(Path::of), Path.of("dist/dev/tserver/engine/official115"),
            Path.of("../dist/dev/tserver/engine/official115")).map { it.toAbsolutePath().normalize() }
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(dir != null, "local official 1.15 runtime not supplied")
        val gameDir = requireNotNull(dir)
        JarFile(gameDir.resolve("game-lib.jar").toFile()).use { jar ->
            fun read(name: String) = ClassNode().also { node ->
                jar.getInputStream(requireNotNull(jar.getJarEntry("$name.class"))).use {
                    ClassReader(it).accept(node, 0)
                }
            }
            val base = "com/corrodinggames/rts/gameFramework"
            val engine = read("$base/l")
            val settings = read("$base/SettingsEngine")
            val network = read("$base/j/ad")
            assertEquals("L$base/SettingsEngine;", engine.fields.single { it.name == "bQ" }.desc)
            assertEquals("Ljava/lang/String;", settings.fields.single { it.name == "networkServerId" }.desc)
            val host = network.methods.single { it.name == "b" && it.desc == "(Z)Z" }
            assertEquals(1, host.instructions.toArray().filterIsInstance<MethodInsnNode>().count {
                it.owner == "$base/j/ad" && it.name == "aa" && it.desc == "()V"
            }, "the stock hosting path resets the UUID even when settings already contain one")
            val bytes = jar.getInputStream(requireNotNull(jar.getJarEntry("$base/j/ad.class"))).use { it.readBytes() }
            val namespace = "841fa8b5-4c02-4d08-a542-8e53f97d750a"
            val patched = ClassNode().also { ClassReader(Official115ServerNamespacePatch.patch(bytes, namespace)).accept(it, 0) }
            val patchedHost = patched.methods.single { it.name == "b" && it.desc == "(Z)Z" }.instructions.toArray()
            assertFalse(patchedHost.filterIsInstance<MethodInsnNode>().any { it.owner == "$base/j/ad" && it.name == "aa" })
            val write = patchedHost.indexOfFirst { it is FieldInsnNode && it.opcode == Opcodes.PUTFIELD &&
                it.owner == "$base/SettingsEngine" && it.name == "networkServerId" }
            assertTrue(write > 0 && (patchedHost[write - 1] as LdcInsnNode).cst == namespace)
            val listener = patchedHost.indexOfFirst { it is MethodInsnNode && it.owner == "$base/j/ao" && it.name == "<init>" }
            assertTrue(listener > write, "namespace assignment must precede TCP/UDP acceptor construction")
            assertEquals(network.methods.single { it.name == "aa" && it.desc == "()V" }.instructions.size(),
                patched.methods.single { it.name == "aa" && it.desc == "()V" }.instructions.size(),
                "the standalone reset and unconfigured behavior remain stock")
            assertThrows(IllegalStateException::class.java) {
                Official115ServerNamespacePatch.patch(Official115ServerNamespacePatch.patch(bytes, namespace), namespace)
            }
            val uuid = network.methods.single { it.name == "ab" && it.desc == "()Ljava/lang/String;" }
            assertTrue(uuid.instructions.toArray().filterIsInstance<FieldInsnNode>().any {
                it.opcode == Opcodes.GETFIELD && it.owner == "$base/SettingsEngine" && it.name == "networkServerId"
            })
            val packet161 = network.methods.single { it.name == "g" && it.desc == "(L$base/j/c;)V" }.instructions.toArray()
            val readId = packet161.indexOfFirst { it is MethodInsnNode && it.owner == "$base/j/ad" && it.name == "ab" }
            val packetType = packet161.indexOfFirst { it is IntInsnNode && it.operand == 161 }
            assertTrue(readId >= 0 && packetType > readId, "packet 161 must serialize the server UUID returned by ab()")
            val hash = network.methods.single { it.name == "Z" && it.desc == "()Ljava/lang/String;" }.instructions.toArray()
            assertTrue(hash.filterIsInstance<FieldInsnNode>().any { it.owner == "$base/SettingsEngine" && it.name == "networkClientId" })
            assertTrue(hash.filterIsInstance<FieldInsnNode>().any { it.owner == "$base/j/ad" && it.name == "S" })
            assertTrue(hash.filterIsInstance<MethodInsnNode>().any { it.owner == "$base/f" && it.name == "e" &&
                it.desc == "(Ljava/lang/String;)Ljava/lang/String;" })
        }
        val configuredNamespace = "8fbe8f71-e1eb-4895-8e0b-b4c0845b1d2b"
        Official115ClassLoader.open(gameDir, patchRegistrationChecksum = false, serverNamespace = configuredNamespace).use { loader ->
            assertEquals(configuredNamespace, loader.serverNamespace)
            loader.loadClass("com.corrodinggames.rts.gameFramework.j.ad").getMethod("b", Boolean::class.javaPrimitiveType)
            val type = loader.loadClass("com.corrodinggames.rts.gameFramework.SettingsEngine")
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            val settings = unsafe.allocateInstance(type)
            val namespace = "8fbe8f71-e1eb-4895-8e0b-b4c0845b1d2b"
            Official115ServerNamespace.apply(settings, namespace)
            assertEquals(namespace, type.getField("networkServerId").get(settings))
        }
    }
}
