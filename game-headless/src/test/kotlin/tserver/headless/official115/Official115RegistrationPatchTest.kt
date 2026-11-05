package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.*
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Label
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarFile
import java.util.concurrent.ArrayBlockingQueue
import tserver.game.*
import tserver.room.ConnectionId

/** Executable isolated official-FQN fixture, plus optional real-JAR shape verification. */
class Official115RegistrationPatchTest {
    private val prefix = "com/corrodinggames/rts/gameFramework/j/"
    private val ad = prefix + "ad"
    private val au = prefix + "au"
    private val c = prefix + "c"
    private val ac = prefix + "ac"
    private val aq = prefix + "aq"
    private fun clazz(name: String, body: ClassWriter.() -> Unit): ByteArray {
        val w = ClassWriter(ClassWriter.COMPUTE_FRAMES or ClassWriter.COMPUTE_MAXS)
        w.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null)
        w.body(); w.visitEnd(); return w.toByteArray()
    }
    private fun ClassWriter.constructor() {
        visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
            visitCode(); visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
            visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
        }
    }
    private fun classes(): Map<String, ByteArray> = mapOf(
        c to clazz(c) {
            constructor()
            listOf("o" to "Ljava/lang/String;", "d" to "Ljava/net/Socket;", "a" to "Z", "z" to "Ljava/lang/Object;")
                .forEach { (n, d) -> visitField(Opcodes.ACC_PUBLIC, n, d, null, null).visitEnd() }
        },
        au to clazz(au) {
            visitField(Opcodes.ACC_PUBLIC, "a", "L$c;", null, null).visitEnd()
            visitField(Opcodes.ACC_PUBLIC, "b", "I", null, null).visitEnd()
            visitField(Opcodes.ACC_PUBLIC, "c", "[B", null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(I)V", null, null).apply {
                visitCode(); visitVarInsn(Opcodes.ALOAD, 0)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitVarInsn(Opcodes.ALOAD, 0); visitVarInsn(Opcodes.ILOAD, 1)
                visitFieldInsn(Opcodes.PUTFIELD, au, "b", "I")
                visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
            }
        },
        ac to clazz(ac) {
            constructor()
            visitMethod(Opcodes.ACC_PUBLIC, "a", "(L$c;Ljava/lang/String;)Ljava/lang/String;", null, null).apply {
                visitCode(); visitInsn(Opcodes.ACONST_NULL); visitInsn(Opcodes.ARETURN); visitMaxs(0, 0); visitEnd()
            }
        },
        aq to clazz(aq) {
            constructor()
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, "a", "(L$c;)V", null, null).apply {
                visitCode(); visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
            }
        },
        ad to clazz(ad) {
            constructor()
            visitField(Opcodes.ACC_PUBLIC, "d", "L$ac;", null, null).visitEnd()
            visitField(Opcodes.ACC_PUBLIC, "effects", "I", null, null).visitEnd()
            visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNCHRONIZED, "c", "(L$au;)V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 1); visitFieldInsn(Opcodes.GETFIELD, au, "a", "L$c;")
                visitVarInsn(Opcodes.ASTORE, 2)
                visitVarInsn(Opcodes.ALOAD, 0); visitFieldInsn(Opcodes.GETFIELD, ad, "d", "L$ac;")
                visitVarInsn(Opcodes.ALOAD, 2); visitLdcInsn("Alice")
                visitMethodInsn(Opcodes.INVOKEVIRTUAL, ac, "a", "(L$c;Ljava/lang/String;)Ljava/lang/String;", false)
                visitVarInsn(Opcodes.ASTORE, 3); visitVarInsn(Opcodes.ALOAD, 3)
                val success = Label(); val end = Label()
                visitJumpInsn(Opcodes.IFNULL, success); visitJumpInsn(Opcodes.GOTO, end)
                visitLabel(success)
                visitVarInsn(Opcodes.ALOAD, 2)
                visitMethodInsn(Opcodes.INVOKESTATIC, aq, "a", "(L$c;)V", false)
                visitVarInsn(Opcodes.ALOAD, 2); visitTypeInsn(Opcodes.NEW, "java/lang/Object"); visitInsn(Opcodes.DUP)
                visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitFieldInsn(Opcodes.PUTFIELD, c, "z", "Ljava/lang/Object;")
                visitVarInsn(Opcodes.ALOAD, 0); visitInsn(Opcodes.DUP)
                visitFieldInsn(Opcodes.GETFIELD, ad, "effects", "I"); visitInsn(Opcodes.ICONST_1); visitInsn(Opcodes.IADD)
                visitFieldInsn(Opcodes.PUTFIELD, ad, "effects", "I")
                visitLabel(end); visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "a", "(L$au;)V", null, null).apply {
                visitCode(); visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
            }
        },
    )
    private class Loader(val bytes: Map<String, ByteArray>, parent: ClassLoader) : ClassLoader(parent) {
        override fun findClass(name: String): Class<*> {
            val original = bytes[name.replace('.', '/')] ?: throw ClassNotFoundException(name)
            val data = if (name == Official115RegistrationPatch.TARGET) Official115RegistrationPatch.patch(original) else original
            return defineClass(name, data, 0, data.size)
        }
    }
    @Test fun `patched wrapper retains packet before native player binding and preserves original body`() {
        val bytes = classes()
        val patched = Official115RegistrationPatch.patch(bytes.getValue(ad))
        assertArrayEquals(patched, Official115RegistrationPatch.patch(patched))
        val loader = Loader(bytes, javaClass.classLoader)
        val netType = loader.loadClass(ad.replace('/', '.'))
        val packetType = loader.loadClass(au.replace('/', '.'))
        val connectionType = loader.loadClass(c.replace('/', '.'))
        val net = netType.getConstructor().newInstance()
        netType.getField("d").set(net, loader.loadClass(ac.replace('/', '.')).getConstructor().newInstance())
        val connection = connectionType.getConstructor().newInstance()
        val packet = packetType.getConstructor(Int::class.javaPrimitiveType).newInstance(110)
        packetType.getField("a").set(packet, connection)
        packetType.getField("c").set(packet, Official115DeferredRegistrationTest.registration())
        val queue = ArrayBlockingQueue<Runnable>(16)
        var allow = false
        var cancelled = false
        var rejections = 0
        lateinit var controller: Official115DeferredRegistrations
        val original = netType.getDeclaredMethod(Official115RegistrationPatch.ORIGINAL_SYSTEM, packetType).apply { check(trySetAccessible()) }
        controller = Official115DeferredRegistrations(net, Official115RegistrationCodec(packetType, connectionType),
            object : DeferredRegistrationAdmission {
                override fun enqueue(attempt: RegistrationAttempt) = object : DeferredRegistrationTicket {
                    override fun poll() = if (allow) DeferredRegistrationDecision.Allow else DeferredRegistrationDecision.Pending
                    override fun validateAllow() = allow && !cancelled
                    override fun cancel() { cancelled = true }
                }
                override fun beforeRegister(connection: ConnectionId, query: String?): String? = null
                override fun registered(connection: ConnectionId) = true
                override fun closed(connection: ConnectionId) {}
            }, { ConnectionId("fixture") }, { 0L }, queue::offer, { rejections++ }, {},
            { retained ->
                original.invoke(net, retained)
                assertTrue(controller.commitRegistration(connection) { assertTrue(controller.registered(connection)) })
            })
        Official115RegistrationBridge.install(net, controller)
        try {
            val register = netType.getMethod("c", packetType)
            register.invoke(net, packet)
            assertNull(connectionType.getField("z").get(connection))
            assertEquals(0, netType.getField("effects").getInt(net))
            // Even invoking the private native body without the issued running authority cannot bind.
            original.invoke(net, packet)
            assertEquals(0, netType.getField("effects").getInt(net))
            assertNull(connectionType.getField("z").get(connection))
            // The unauthorized native call queues a rejection before any resume task.
            assertTrue(cancelled)
            assertEquals(1, queue.size)
            queue.remove().run()
            assertEquals(1, rejections)
            assertTrue(queue.isEmpty())
            assertEquals(0, netType.getField("effects").getInt(net))
            assertNull(connectionType.getField("z").get(connection))
            // Re-establish the fixture only after the queued disconnect has converged.
            controller.left(connection)
            cancelled = false
            register.invoke(net, packet)
            allow = true
            assertEquals(1, controller.poll())
            assertNull(connectionType.getField("z").get(connection))
            assertEquals(1, queue.size)
            queue.remove().run()
            assertTrue(queue.isEmpty())
            assertEquals(1, rejections)
            assertEquals(1, netType.getField("effects").getInt(net))
            assertNotNull(connectionType.getField("z").get(connection))
            register.invoke(net, packet)
            assertEquals(1, netType.getField("effects").getInt(net))
        } finally { Official115RegistrationBridge.clear(net) }
        // No installed deferred capability: the existing synchronous original behavior remains.
        registerWithoutBridge(netType, packetType, net, packet)
        assertEquals(2, netType.getField("effects").getInt(net))
    }
    private fun registerWithoutBridge(netType: Class<*>, packetType: Class<*>, net: Any, packet: Any) {
        netType.getMethod("c", packetType).invoke(net, packet)
    }
    @Test fun `real local official jar patch shape and verifier pass without opening listener`() {
        val directory = Path.of("../dist/dev/tserver/engine/official115").toAbsolutePath().normalize()
        assumeTrue(Files.isRegularFile(directory.resolve("game-lib.jar")))
        JarFile(directory.resolve("game-lib.jar").toFile()).use { jar ->
            val bytes = jar.getInputStream(jar.getJarEntry("$ad.class")).use { it.readBytes() }
            val patched = Official115RegistrationPatch.patch(bytes)
            assertArrayEquals(patched, Official115RegistrationPatch.patch(patched))
        }
        Official115ClassLoader.open(directory, registrationSuspensionEnabled = true).use { loader ->
            val type = Class.forName(Official115RegistrationPatch.TARGET, false, loader)
            assertNotNull(type.getDeclaredMethod(Official115RegistrationPatch.ORIGINAL_SYSTEM,
                loader.loadClass(au.replace('/', '.'))))
        }
    }
    @Test fun `real official packet110 reader order and identity writes match bounded codec`() {
        val directory = Path.of("../dist/dev/tserver/engine/official115").toAbsolutePath().normalize()
        assumeTrue(Files.isRegularFile(directory.resolve("game-lib.jar")))
        JarFile(directory.resolve("game-lib.jar").toFile()).use { jar ->
            fun type(name: String): ClassNode = ClassNode().also { node ->
                jar.getInputStream(jar.getJarEntry("$name.class")).use {
                    ClassReader(it.readBytes()).accept(node, 0)
                }
            }
            val network = type(ad)
            val system = network.methods.single { it.name == "c" && it.desc == "(L$au;)V" }
            val dispatch = system.instructions.toArray().filterIsInstance<LookupSwitchInsnNode>().single()
            val registration = dispatch.labels[dispatch.keys.indexOf(110)]
            val reader = prefix + "k"
            val instructions = system.instructions.toArray().toList().dropWhile { it !== registration }
            val reads = instructions.filterIsInstance<MethodInsnNode>()
                .filter { it.owner == reader && it.name in setOf("f", "j", "l") }.take(11)
            assertEquals(listOf("l", "f", "f", "f", "l", "j", "l", "l", "f", "l", "l"), reads.map { it.name })
            fun nextCode(insn: AbstractInsnNode): AbstractInsnNode {
                var current = insn.next
                while (current != null && current.opcode < 0) current = current.next
                return requireNotNull(current)
            }
            fun previousCode(insn: AbstractInsnNode): AbstractInsnNode {
                var current = insn.previous
                while (current != null && current.opcode < 0) current = current.previous
                return requireNotNull(current)
            }
            // Reader values land in the actual native locals, not an inferred fixture layout.
            val stores = listOf(5, 6, 7, 8, 9, 10, null, 11, 12, 13, 14)
            reads.zip(stores).forEach { (call, local) ->
                val destination = nextCode(call)
                if (local == null) {
                    assertTrue(destination is FieldInsnNode && destination.opcode == Opcodes.PUTFIELD &&
                        destination.owner == c && destination.name == "L")
                } else {
                    assertTrue(destination is VarInsnNode && destination.`var` == local &&
                        destination.opcode in setOf(Opcodes.ASTORE, Opcodes.ISTORE))
                }
            }
            reads.drop(6).forEachIndexed { index, call ->
                val readerLoad = previousCode(call) as VarInsnNode
                assertEquals(Opcodes.ALOAD, readerLoad.opcode)
                assertEquals(3, readerLoad.`var`)
                // Schema 1 writes directly to connection.L, so the native body first
                // pushes the field receiver; later schemas store into local variables.
                val beforeReader = previousCode(readerLoad)
                val gate = if (index == 0) {
                    val receiver = beforeReader as VarInsnNode
                    assertEquals(Opcodes.ALOAD, receiver.opcode)
                    assertEquals(4, receiver.`var`)
                    previousCode(receiver)
                } else beforeReader
                val branch = gate as? JumpInsnNode ?: error("Missing schema gate")
                assertTrue(instructions.indexOf(branch.label) > instructions.indexOf(nextCode(call)),
                    "Schema gate must skip both the optional read and its destination")
                assertEquals(Opcodes.IF_ICMPLT, branch.opcode)
                assertEquals(Opcodes.ICONST_1 + index, previousCode(branch).opcode)
                val schema = previousCode(previousCode(branch)) as VarInsnNode
                assertEquals(Opcodes.ILOAD, schema.opcode)
                assertEquals(6, schema.`var`)
            }
            for ((field, local) in listOf("v" to 9, "O" to 11)) {
                val write = instructions.filterIsInstance<FieldInsnNode>().single {
                    it.opcode == Opcodes.PUTFIELD && it.owner == "com/corrodinggames/rts/game/e" && it.name == field
                }
                val value = previousCode(write) as VarInsnNode
                assertEquals(Opcodes.ALOAD, value.opcode)
                assertEquals(local, value.`var`)
            }
            val stream = type(reader)
            fun calls(name: String) = stream.methods.single { it.name == name && it.desc.startsWith("()") }
                .instructions.toArray().filterIsInstance<MethodInsnNode>()
            assertEquals(listOf("readInt"), calls("f").map { it.name })
            assertEquals(listOf("readUTF"), calls("l").map { it.name })
            assertEquals(listOf("e", "l"), calls("j").map { it.name })
            assertEquals(listOf("readBoolean"), calls("e").map { it.name })
            // Native pre-110 filter is role-gated and checks connection.p, with exactly this list.
            val filter = network.methods.single { it.name == "b" && it.desc == "(L$au;)Z" }.instructions.toArray()
            assertEquals(listOf(105, 110, 111, 108, 160), filter.filterIsInstance<IntInsnNode>().map { it.operand })
            assertTrue(filter.filterIsInstance<FieldInsnNode>().any { it.owner == ad && it.name == "C" })
            assertTrue(filter.filterIsInstance<FieldInsnNode>().any { it.owner == c && it.name == "p" })
        }
    }
    @Test fun `unsupported bytecode shape is rejected not silently omitted`() {
        val missing = clazz(ad) { constructor() }
        assertThrows(IllegalStateException::class.java) { Official115RegistrationPatch.patch(missing) }
    }
}
