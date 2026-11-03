package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import sun.misc.Unsafe

class Official115RegistrationCapacityTest {
    class Slots {
        companion object {
            @JvmField var c = 24
            @JvmField var f = 30
        }
    }
    class InvalidSlots { @JvmField var c = 24; @JvmField var f = 30 }
    @Test fun `ordinary slots exclude additional spectator slots and invalid samples are unknown`() {
        try {
            Slots.c = 24; Slots.f = 30
            assertEquals(24, readOrdinaryRegistrationCapacity(Slots::class.java))
            Slots.c = 48; Slots.f = 50
            assertEquals(48, readOrdinaryRegistrationCapacity(Slots::class.java))
            Slots.f = 40
            assertNull(readOrdinaryRegistrationCapacity(Slots::class.java))
            Slots.c = 0
            assertNull(readOrdinaryRegistrationCapacity(Slots::class.java))
            assertNull(readOrdinaryRegistrationCapacity(InvalidSlots::class.java))
            assertNull(readOrdinaryRegistrationCapacity(Any::class.java))
        } finally { Slots.c = 24; Slots.f = 30 }
    }
    @Test fun `real official allocation distinguishes ordinary from spectator range without starting game`() {
        val jarPath = Path.of("../dist/dev/tserver/engine/official115/game-lib.jar").toAbsolutePath().normalize()
        assumeTrue(Files.isRegularFile(jarPath))
        JarFile(jarPath.toFile()).use { jar ->
            val node = ClassNode()
            jar.getInputStream(jar.getJarEntry("com/corrodinggames/rts/game/n.class")).use {
                ClassReader(it.readBytes()).accept(node, 0)
            }
            fun bounds(method: String): Set<String> = node.methods.single { it.name == method && it.desc == "()I" }
                .instructions.toArray().filterIsInstance<FieldInsnNode>()
                .filter { it.opcode == Opcodes.GETSTATIC && it.owner == node.name && it.desc == "I" }
                .map { it.name }.toSet()
            assertEquals(setOf("c"), bounds("G"))
            assertEquals(setOf("c", "f"), bounds("H"))
        }
    }

    @Test
    fun `real official resize allocates ordinary slots 0 through 15 with mixed player types`() {
        val gameDir = findOfficialGameDir()
        assumeTrue(gameDir != null, "未提供可用的官方 1.15 game-lib.jar")
        Official115ClassLoader.open(requireNotNull(gameDir), patchRegistrationChecksum = false).use { loader ->
            bootstrapOfficialRuntime(loader)
            val playerType = Class.forName("com.corrodinggames.rts.game.n", true, loader)
            val humanType = Class.forName("com.corrodinggames.rts.game.e", true, loader)
            val aiType = Class.forName("com.corrodinggames.rts.game.a.a", true, loader)
            val resize = playerType.getMethod("b", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            val next = playerType.getMethod("G")
            val occupied = playerType.getDeclaredField("as").apply { isAccessible = true }
            val ordinaryField = playerType.getField("c")
            val totalField = playerType.getField("f")
            val humanCtor = humanType.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            val aiCtor = aiType.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)

            java.util.Arrays.fill(occupied.get(null) as Array<*>, null)
            resize.invoke(null, 16, true)
            assertEquals(16, ordinaryField.getInt(null))
            assertTrue(totalField.getInt(null) >= 16)

            val allocated = mutableListOf<Int>()
            for (slot in 0 until 16) {
                assertEquals(slot, next.invoke(null), "next ordinary allocation must not be capped at 10")
                val player = if (slot % 3 == 0) aiCtor.newInstance(slot, true)
                    else humanCtor.newInstance(slot, true)
                val table = occupied.get(null) as Array<*>
                assertSame(player, table[slot])
                allocated += slot
            }
            assertEquals((0 until 16).toList(), allocated)
            assertEquals(-1, next.invoke(null))
        }
    }

    @Test
    fun `real official resize supports 13 and preserves minimum physical slots below 10`() {
        val gameDir = findOfficialGameDir()
        assumeTrue(gameDir != null, "未提供可用的官方 1.15 game-lib.jar")
        Official115ClassLoader.open(requireNotNull(gameDir), patchRegistrationChecksum = false).use { loader ->
            bootstrapOfficialRuntime(loader)
            val playerType = Class.forName("com.corrodinggames.rts.game.n", true, loader)
            val humanType = Class.forName("com.corrodinggames.rts.game.e", true, loader)
            val resize = playerType.getMethod("b", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            val next = playerType.getMethod("G")
            val ordinaryField = playerType.getField("c")
            val humanCtor = humanType.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            val occupied = playerType.getDeclaredField("as").apply { isAccessible = true }

            java.util.Arrays.fill(occupied.get(null) as Array<*>, null)
            resize.invoke(null, 13, true)
            assertEquals(13, ordinaryField.getInt(null))
            repeat(13) { slot ->
                assertEquals(slot, next.invoke(null))
                humanCtor.newInstance(slot, true)
            }
            assertEquals(-1, next.invoke(null))

            // Official b(int, boolean) deliberately refuses to shrink; a fresh loader must stay at
            // its native minimum of 10 when the configured logical ceiling is lower.
        }
        Official115ClassLoader.open(requireNotNull(gameDir), patchRegistrationChecksum = false).use { loader ->
            bootstrapOfficialRuntime(loader)
            val playerType = Class.forName("com.corrodinggames.rts.game.n", true, loader)
            val resize = playerType.getMethod("b", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            val ordinaryField = playerType.getField("c")
            resize.invoke(null, 8, true)
            assertEquals(10, ordinaryField.getInt(null))
        }
    }

    private fun bootstrapOfficialRuntime(loader: Official115ClassLoader) {
        val bindings = Official115Bindings.inspect(loader)
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
            .get(null) as Unsafe
        val engineInstance = unsafe.allocateInstance(bindings.gameLogicClass)
        val singleton = bindings.engineClass.getDeclaredField("al").apply { isAccessible = true }
        singleton.set(null, engineInstance)
        bindings.engineClass.getField("by").setInt(engineInstance, 42)
        val networkType = Class.forName("com.corrodinggames.rts.gameFramework.j.ad", true, loader)
        val network = unsafe.allocateInstance(networkType)
        bindings.engineClass.getField("bX").set(engineInstance, network)
        val unitType = Class.forName("com.corrodinggames.rts.game.units.ar", true, loader)
        unitType.getField("ae").set(null, java.util.ArrayList<Any>())
    }

    private fun findOfficialGameDir(): Path? = listOfNotNull(
        System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of),
        System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
        Path.of("dist/dev/tserver/engine/official115"),
        Path.of("../dist/dev/tserver/engine/official115"),
    ).map { it.toAbsolutePath().normalize() }
        .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
}
