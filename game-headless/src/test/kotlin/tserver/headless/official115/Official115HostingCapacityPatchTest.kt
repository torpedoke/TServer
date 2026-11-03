package tserver.headless.official115

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.tree.*

class Official115HostingCapacityPatchTest {
    private val target = "com/corrodinggames/rts/gameFramework/j/ad"
    private val player = "com/corrodinggames/rts/game/n"
    private val listener = "com/corrodinggames/rts/gameFramework/j/ao"

    @Test
    fun `fixture resizes immediately after reset before host allocation and both listeners`() {
        for (capacity in listOf(13, 16)) {
            val original = fixture()
            val patched = Official115HostingCapacityPatch.patch(original, capacity)
            val before = read(original)
            val after = read(patched)
            assertHook(host(after), capacity)
            val entry = host(after)
            val reset = entry.instructions.toArray().single { isReset(it) }
            repeat(3) { entry.instructions.remove(reset.next) }
            assertEquals(executable(host(before)), executable(entry), "all native executable instructions must remain unchanged")
            assertFalse(original.contentEquals(patched))
        }
    }

    @Test
    fun `executable fixture sees requested capacity after native reset at host and socket boundaries`() {
        for (capacity in listOf(8, 13, 16, 100)) {
            val patched = Official115HostingCapacityPatch.patch(fixture(), capacity)
            val classes = mapOf(target.replace('/', '.') to patched, player.replace('/', '.') to playerFixture())
            val loader = object : ClassLoader(null) {
                override fun findClass(name: String): Class<*> {
                    val bytes = classes[name] ?: throw ClassNotFoundException(name)
                    return defineClass(name, bytes, 0, bytes.size)
                }
            }
            val type = loader.loadClass(target.replace('/', '.'))
            val instance = type.getConstructor().newInstance()
            val entry = type.declaredMethods.single {
                it.name == "b" && it.returnType == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes.toList() == listOf(Boolean::class.javaPrimitiveType)
            }
            assertEquals(true, entry.invoke(instance, false))
            val physical = maxOf(10, capacity)
            for (field in listOf("hostCapacity", "tcpCapacity", "udpCapacity")) {
                assertEquals(physical, type.getField(field).getInt(instance), field)
            }
        }
    }

    @Test
    fun `only exact class method and reset invocation are patched`() {
        val bytes = fixture("fixture/Network")
        assertThrows(IllegalArgumentException::class.java) { Official115HostingCapacityPatch.patch(bytes, 13) }
        val patched = read(Official115HostingCapacityPatch.patch(bytes, 13, "fixture/Network"))
        assertHook(host(patched), 13, "fixture/Network")
        val before = read(bytes)
        for (method in before.methods.filterNot { it.name == "b" && it.desc == "(Z)Z" }) {
            val unchanged = patched.methods.single { it.name == method.name && it.desc == method.desc }
            assertEquals(executable(method), executable(unchanged), "${method.name}${method.desc}")
        }
    }

    @Test
    fun `reset lookalikes do not satisfy exact invokevirtual owner name and descriptor`() {
        val mutations: List<(MethodInsnNode) -> Unit> = listOf(
            { it.owner = "fixture/Other" },
            { it.name = "r" },
            { it.desc = "(Z)V" },
            { it.setOpcode(INVOKESTATIC) },
            { it.setOpcode(INVOKESPECIAL) },
        )
        for (mutate in mutations) {
            val node = read(fixture())
            val reset = host(node).instructions.toArray().filterIsInstance<MethodInsnNode>().single { isReset(it) }
            mutate(reset)
            assertThrows(IllegalStateException::class.java) { Official115HostingCapacityPatch.patch(write(node), 13) }
        }
    }

    @Test
    fun `invalid requested capacities fail closed`() {
        val bytes = fixture()
        for (capacity in listOf(Int.MIN_VALUE, -1, 0, 101, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { Official115HostingCapacityPatch.patch(bytes, capacity) }
        }
    }

    @Test
    fun `physical minimum is ten and maximum one hundred is supported`() {
        for (capacity in listOf(1, 8, 10, 100)) {
            assertHook(host(read(Official115HostingCapacityPatch.patch(fixture(), capacity))), maxOf(10, capacity))
        }
    }

    @Test
    fun `missing or ambiguous host entry fails closed despite matching overloads`() {
        for (count in listOf(0, 2)) {
            val node = read(fixture())
            val entry = host(node)
            if (count == 0) node.methods.remove(entry) else node.methods.add(host(read(fixture())))
            assertThrows(IllegalStateException::class.java) { Official115HostingCapacityPatch.patch(write(node), 13) }
        }
    }

    @Test
    fun `missing or multiple native resets fail closed`() {
        for (count in listOf(0, 2)) {
            val node = read(fixture())
            val entry = host(node)
            val reset = entry.instructions.toArray().filterIsInstance<MethodInsnNode>().single { isReset(it) }
            if (count == 0) entry.instructions.remove(reset) else entry.instructions.insert(reset, InsnList().apply {
                add(VarInsnNode(ALOAD, 0))
                add(MethodInsnNode(INVOKEVIRTUAL, target, "q", "()V", false))
            })
            assertThrows(IllegalStateException::class.java) { Official115HostingCapacityPatch.patch(write(node), 13) }
        }
    }

    @Test
    fun `same physical capacity is byte identical on repeat and different capacity fails closed`() {
        val thirteen = Official115HostingCapacityPatch.patch(fixture(), 13)
        assertArrayEquals(thirteen, Official115HostingCapacityPatch.patch(thirteen, 13))
        assertThrows(IllegalStateException::class.java) { Official115HostingCapacityPatch.patch(thirteen, 16) }
        val minimum = Official115HostingCapacityPatch.patch(fixture(), 8)
        assertArrayEquals(minimum, Official115HostingCapacityPatch.patch(minimum, 1))
        assertArrayEquals(minimum, Official115HostingCapacityPatch.patch(minimum, 10))
    }

    @Test
    fun `idempotence ignores line labels between reset and existing hook`() {
        val node = read(Official115HostingCapacityPatch.patch(fixture(), 13))
        val entry = host(node)
        val reset = entry.instructions.toArray().single { isReset(it) }
        entry.instructions.insert(reset, InsnList().apply {
            val label = LabelNode()
            add(label)
            add(LineNumberNode(11, label))
        })
        val bytes = write(node)
        assertArrayEquals(bytes, Official115HostingCapacityPatch.patch(bytes, 13))
    }
    @Test
    fun `existing hook with false resize flag fails closed`() {
        val node = read(Official115HostingCapacityPatch.patch(fixture(), 13))
        val resize = host(node).instructions.toArray().single { isResize(it) }
        host(node).instructions.set(resize.previous, InsnNode(ICONST_0))
        assertThrows(IllegalStateException::class.java) { Official115HostingCapacityPatch.patch(write(node), 13) }
    }

    @Test
    fun `real jar resizes after q before native host player and TCP UDP socket creation`() {
        val directory = findOfficialGameDir()
        assumeTrue(directory != null, "未提供本地官方 game-lib.jar，无法验证真实 hosting 字节码")
        JarFile(requireNotNull(directory).resolve("game-lib.jar").toFile()).use { jar ->
            fun jarClass(name: String): ByteArray = jar.getInputStream(requireNotNull(jar.getJarEntry("$name.class"))).use { it.readBytes() }
            val original = jarClass(target)
            val native = read(original)
            // c(Z)V is the host allocation boundary, including the real G() and human constructor.
            val allocation = native.methods.single { it.name == "c" && it.desc == "(Z)V" }
            assertTrue(allocation.instructions.toArray().any { it is MethodInsnNode && it.owner == player && it.name == "G" && it.desc == "()I" })
            assertTrue(allocation.instructions.toArray().any { it is MethodInsnNode && it.owner == "com/corrodinggames/rts/game/e" && it.name == "<init>" })
            // ao.a(Z)V performs the actual socket constructors; fixture listeners never open ports.
            val socketEntry = read(jarClass(listener)).methods.single { it.name == "a" && it.desc == "(Z)V" }
            val constructors = socketEntry.instructions.toArray().filterIsInstance<MethodInsnNode>().filter { it.name == "<init>" }
            assertTrue(constructors.any { it.owner == "java/net/ServerSocket" })
            assertTrue(constructors.any { it.owner == "a/a/b" && it.desc == "(IILjava/net/InetAddress;Z)V" })
            for (capacity in listOf(8, 13, 16)) {
                val patched = Official115HostingCapacityPatch.patch(original, capacity)
                val entry = host(read(patched))
                assertHook(entry, maxOf(10, capacity))
                val instructions = entry.instructions.toArray().filter { it.opcode >= 0 }
                val resize = instructions.indexOfFirst { isResize(it) }
                val allocationIndex = instructions.indexOfFirst { it is MethodInsnNode && it.owner == target && it.name == "c" && it.desc == "(Z)V" }
                assertTrue(allocationIndex > resize, "capacity must be installed before native host allocation")
                val sockets = instructions.withIndex().filter { (_, insn) -> insn is MethodInsnNode && insn.owner == listener && insn.name == "a" && insn.desc == "(Z)V" }
                assertEquals(2, sockets.size, "both TCP and UDP listener setup must be present")
                assertEquals(listOf(ICONST_0, ICONST_1), sockets.map { instructions[it.index - 1].opcode })
                assertTrue(sockets.all { it.index > resize })
                val starts = instructions.withIndex().filter { (_, insn) -> insn is MethodInsnNode && insn.owner == "java/lang/Thread" && insn.name == "start" }
                assertTrue(starts.isNotEmpty())
                assertTrue(starts.all { it.index > resize })
                assertArrayEquals(patched, Official115HostingCapacityPatch.patch(patched, capacity))
                // The production loader applies NetworkEnginePatch first; preserve that composition.
                val composed = Official115HostingCapacityPatch.patch(Official115NetworkEnginePatch.patch(original), capacity)
                assertHook(host(read(composed)), maxOf(10, capacity))
            }
        }
    }

    private fun assertHook(method: MethodNode, capacity: Int, owner: String = target) {
        val instructions = method.instructions.toArray().filter { it.opcode >= 0 }
        val reset = instructions.indexOfFirst { isReset(it, owner) }
        assertTrue(reset >= 0)
        val value = instructions[reset + 1]
        assertTrue(value is LdcInsnNode)
        assertEquals(capacity, (value as LdcInsnNode).cst)
        assertEquals(ICONST_1, instructions[reset + 2].opcode)
        assertTrue(isResize(instructions[reset + 3]))
        assertEquals(1, instructions.count { isResize(it) })
    }

    private fun isReset(insn: AbstractInsnNode, owner: String = target): Boolean =
        insn is MethodInsnNode && insn.opcode == INVOKEVIRTUAL && insn.owner == owner && insn.name == "q" && insn.desc == "()V"

    private fun isResize(insn: AbstractInsnNode): Boolean =
        insn is MethodInsnNode && insn.opcode == INVOKESTATIC && insn.owner == player && insn.name == "b" && insn.desc == "(IZ)V"

    private fun host(node: ClassNode): MethodNode = node.methods.single { it.name == "b" && it.desc == "(Z)Z" }
    private fun read(bytes: ByteArray): ClassNode = ClassNode().also { ClassReader(bytes).accept(it, 0) }
    private fun write(node: ClassNode): ByteArray = ClassWriter(ClassWriter.COMPUTE_MAXS).also(node::accept).toByteArray()

    private fun executable(method: MethodNode): List<String> = method.instructions.toArray().filter { it.opcode >= 0 }.map {
        when (it) {
            is MethodInsnNode -> "${it.opcode}:${it.owner}.${it.name}${it.desc}"
            is FieldInsnNode -> "${it.opcode}:${it.owner}.${it.name}:${it.desc}"
            is VarInsnNode -> "${it.opcode}:${it.`var`}"
            is LdcInsnNode -> "${it.opcode}:${it.cst}"
            else -> it.opcode.toString()
        }
    }

    private fun fixture(owner: String = target): ByteArray {
        val node = ClassNode().apply { version = V17; access = ACC_PUBLIC; name = owner; superName = "java/lang/Object" }
        for (field in listOf("hostCapacity", "tcpCapacity", "udpCapacity")) node.fields.add(FieldNode(ACC_PUBLIC, field, "I", null, null))
        node.methods.add(MethodNode(ACC_PUBLIC, "<init>", "()V", null, null).apply {
            instructions.add(VarInsnNode(ALOAD, 0))
            instructions.add(MethodInsnNode(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false))
            instructions.add(InsnNode(RETURN))
        })
        node.methods.add(MethodNode(ACC_PUBLIC, "q", "()V", null, null).apply {
            instructions.add(LdcInsnNode(10))
            instructions.add(InsnNode(ICONST_1))
            instructions.add(MethodInsnNode(INVOKESTATIC, player, "b", "(IZ)V", false))
            instructions.add(InsnNode(RETURN))
        })
        node.methods.add(MethodNode(ACC_PUBLIC, "b", "(Z)Z", null, null).apply {
            instructions.add(VarInsnNode(ALOAD, 0))
            instructions.add(MethodInsnNode(INVOKEVIRTUAL, owner, "q", "()V", false))
            // Pseudo instructions exercise idempotence across labels, frames and line metadata.
            val label = LabelNode()
            instructions.add(label)
            instructions.add(LineNumberNode(12, label))
            instructions.add(FrameNode(F_SAME, 0, null, 0, null))
            for (field in listOf("hostCapacity", "tcpCapacity", "udpCapacity")) {
                instructions.add(VarInsnNode(ALOAD, 0))
                instructions.add(FieldInsnNode(GETSTATIC, player, "capacity", "I"))
                instructions.add(FieldInsnNode(PUTFIELD, owner, field, "I"))
            }
            instructions.add(InsnNode(ICONST_1))
            instructions.add(InsnNode(IRETURN))
        })
        for ((name, descriptor) in listOf("a" to "(Z)Z", "b" to "(I)Z", "b" to "(Z)V")) {
            node.methods.add(MethodNode(ACC_PUBLIC, name, descriptor, null, null).apply {
                instructions.add(VarInsnNode(ALOAD, 0))
                instructions.add(MethodInsnNode(INVOKEVIRTUAL, owner, "q", "()V", false))
                if (descriptor.endsWith("Z")) instructions.add(InsnNode(ICONST_1))
                instructions.add(InsnNode(if (descriptor.endsWith("Z")) IRETURN else RETURN))
            })
        }
        return write(node)
    }

    private fun playerFixture(): ByteArray {
        val node = ClassNode().apply { version = V17; access = ACC_PUBLIC; name = player; superName = "java/lang/Object" }
        node.fields.add(FieldNode(ACC_PUBLIC or ACC_STATIC, "capacity", "I", null, null))
        node.methods.add(MethodNode(ACC_PUBLIC or ACC_STATIC, "b", "(IZ)V", null, null).apply {
            instructions.add(VarInsnNode(ILOAD, 0))
            instructions.add(FieldInsnNode(PUTSTATIC, player, "capacity", "I"))
            instructions.add(InsnNode(RETURN))
        })
        return write(node)
    }

    private fun findOfficialGameDir(): Path? = listOfNotNull(
        System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of),
        System.getenv("TSERVER_GAME_DIR")?.let(Path::of),
        Path.of("dist/dev/tserver/engine/official115"),
        Path.of("../dist/dev/tserver/engine/official115"),
    ).map { it.toAbsolutePath().normalize() }
        .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) }
}