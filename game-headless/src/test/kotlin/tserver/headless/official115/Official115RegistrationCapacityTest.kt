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
}
