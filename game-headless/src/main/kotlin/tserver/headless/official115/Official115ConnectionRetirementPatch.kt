package tserver.headless.official115

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.*

/** PC 1.15 only. Move complete retirement bodies, not only the slot deletion, to one game-thread lane.
 * Wrappers never acquire the connection monitor or call the original as a fallback. */
internal object Official115ConnectionRetirementPatch {
    const val TARGET = "com.corrodinggames.rts.gameFramework.j.c"
    const val SEND_WORKER = "com.corrodinggames.rts.gameFramework.j.e"
    const val ORIGINAL_REMOTE = "tserverRetireRemote"
    const val ORIGINAL_LOCAL = "tserverRetireLocal"
    private const val NETWORK = "com/corrodinggames/rts/gameFramework/j/ad"
    private const val HUMAN = "com/corrodinggames/rts/game/e"
    private const val HOOK = "tserver/headless/official115/Official115ConnectionRetirementBridge"
    private const val REMOTE = "(ZZLjava/lang/String;)V"

    fun patch(bytes: ByteArray): ByteArray {
        val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
        require(node.name == TARGET.replace('.', '/')) { "Unexpected retirement patch target" }
        val already = node.methods.any { it.name == ORIGINAL_REMOTE || it.name == ORIGINAL_LOCAL }
        if (already) {
            check(node.methods.count { it.name == ORIGINAL_REMOTE && it.desc == REMOTE } == 1 &&
                node.methods.count { it.name == ORIGINAL_LOCAL && it.desc == "()V" } == 1) { "Partial retirement patch" }
            checkWrapper(node, "a", REMOTE, "remote")
            checkWrapper(node, "j", "()V", "local")
            return bytes
        }
        val owner = node.fields.singleOrNull { it.name == "W" && it.desc == "L$NETWORK;" }
        check(owner != null && owner.access and Opcodes.ACC_STATIC == 0 && owner.access and Opcodes.ACC_FINAL != 0)
        val remote = node.methods.singleOrNull { it.name == "a" && it.desc == REMOTE }
            ?: error("Official remote retirement missing")
        val local = node.methods.singleOrNull { it.name == "j" && it.desc == "()V" }
            ?: error("Official local retirement missing")
        val detach = node.methods.singleOrNull { it.name == "i" && it.desc == "()V" }
            ?: error("Official member detach missing")
        check(remote.access and Opcodes.ACC_SYNCHRONIZED != 0 && remote.access and Opcodes.ACC_PUBLIC != 0)
        check(local.access and Opcodes.ACC_SYNCHRONIZED != 0 && local.access and Opcodes.ACC_PRIVATE != 0)
        check(detach.access and Opcodes.ACC_PRIVATE != 0 && detach.access and Opcodes.ACC_STATIC == 0)
        // These exact callers are the proof that there is no remaining off-thread entry to i()/j().
        val detachCalls = node.methods.flatMap { method -> method.instructions.toArray().filterIsInstance<MethodInsnNode>()
            .filter { it.owner == node.name && it.name == "i" && it.desc == "()V" }.map { method } }
        check(detachCalls.size == 1 && detachCalls.single() === remote) { "Uncovered member detach caller" }
        val localCalls = node.methods.flatMap { method -> method.instructions.toArray().filterIsInstance<MethodInsnNode>()
            .filter { it.owner == node.name && it.name == "j" && it.desc == "()V" }.map { method } }
        check(localCalls.size == 1 && localCalls.single().name == "a" && localCalls.single().desc == "(Ljava/lang/String;)V") {
            "Unexpected local retirement caller"
        }
        fun calls(method: MethodNode, ownerName: String, name: String, desc: String) =
            method.instructions.toArray().filterIsInstance<MethodInsnNode>().count {
                it.owner == ownerName && it.name == name && it.desc == desc
            }
        check(calls(detach, HUMAN, "I", "()V") == 1)
        check(calls(detach, NETWORK, "b", "(L${node.name};)V") == 1)
        check(calls(local, NETWORK, "b", "(L${node.name};)V") == 1)
        check(calls(remote, "com/corrodinggames/rts/gameFramework/j/ac", "b", "(L${node.name};Ljava/lang/String;)V") == 1)
        for (method in node.methods.filter { it.name != "<init>" && it !== detach }) {
            check(method.instructions.toArray().filterIsInstance<FieldInsnNode>().none {
                it.opcode == Opcodes.PUTFIELD && it.owner == node.name && it.name in setOf("a", "p", "z")
            }) { "Uncovered connection/member retirement writer" }
        }
        wrap(node, remote, ORIGINAL_REMOTE, "remote")
        wrap(node, local, ORIGINAL_LOCAL, "local")
        return ClassWriter(ClassWriter.COMPUTE_MAXS).also { node.accept(it) }.toByteArray()
    }

    /** Stock SendWorker exits this branch unconditionally, then calls c.a(c,false,true).
     * Suppress only its premature c.a=true: the queued remote body must still execute i()/ac.b once.
     * The flag is not its exit condition here; preserve the GOTO and the final accessor exactly. */
    fun patchSendWorker(bytes: ByteArray): ByteArray {
        val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
        check(node.name == SEND_WORKER.replace('.', '/'))
        val connection = TARGET.replace('.', '/')
        val run = node.methods.singleOrNull { it.name == "run" && it.desc == "()V" }
            ?: error("Official send worker run missing")
        val writes = node.methods.flatMap { method -> method.instructions.toArray().filterIsInstance<FieldInsnNode>()
            .filter { it.opcode == Opcodes.PUTFIELD && it.owner == connection && it.name in setOf("a", "p", "z") }
            .map { method to it } }
        check(writes.size == 1 && writes.single().first === run && writes.single().second.name == "a" &&
            writes.single().second.desc == "Z") { "Unexpected send-worker retirement writer" }
        val write = writes.single().second
        fun previousReal(node: AbstractInsnNode?): AbstractInsnNode? =
            if (node != null && node.opcode < 0) previousReal(node.previous) else node
        fun nextReal(node: AbstractInsnNode?): AbstractInsnNode? =
            if (node != null && node.opcode < 0) nextReal(node.next) else node
        check(previousReal(write.previous)?.opcode == Opcodes.ICONST_1)
        val exit = nextReal(write.next) as? JumpInsnNode ?: error("Send worker does not exit after retirement flag")
        check(exit.opcode == Opcodes.GOTO)
        check(run.instructions.toArray().filterIsInstance<MethodInsnNode>().count {
            it.opcode == Opcodes.INVOKESTATIC && it.owner == connection && it.name == "a" &&
                it.desc == "(L$connection;ZZ)V"
        } == 1) { "Send worker final disconnect accessor missing" }
        // Consume the exact (connection, true) operand pair; no off-thread member write remains.
        run.instructions.set(write, InsnNode(Opcodes.POP2))
        return ClassWriter(ClassWriter.COMPUTE_MAXS).also { node.accept(it) }.toByteArray()
    }

    private fun checkWrapper(node: ClassNode, name: String, desc: String, hook: String) {
        val wrapper = node.methods.singleOrNull { it.name == name && it.desc == desc } ?: error("Missing retirement wrapper")
        check(wrapper.access and Opcodes.ACC_SYNCHRONIZED == 0)
        val calls = wrapper.instructions.toArray().filterIsInstance<MethodInsnNode>()
        check(calls.size == 1 && calls.single().opcode == Opcodes.INVOKESTATIC &&
            calls.single().owner == HOOK && calls.single().name == hook) { "Retirement wrapper has a fallback" }
    }

    private fun wrap(node: ClassNode, original: MethodNode, renamed: String, hook: String) {
        val name = original.name
        val access = original.access
        original.name = renamed
        original.access = (access and (Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED).inv()) or Opcodes.ACC_PRIVATE
        val wrapper = MethodNode(Opcodes.ASM9, access and Opcodes.ACC_SYNCHRONIZED.inv(), name,
            original.desc, original.signature, original.exceptions.toTypedArray())
        wrapper.instructions.apply {
            add(VarInsnNode(Opcodes.ALOAD, 0))
            add(FieldInsnNode(Opcodes.GETFIELD, node.name, "W", "L$NETWORK;"))
            add(VarInsnNode(Opcodes.ALOAD, 0))
            if (hook == "remote") {
                add(VarInsnNode(Opcodes.ILOAD, 1)); add(VarInsnNode(Opcodes.ILOAD, 2)); add(VarInsnNode(Opcodes.ALOAD, 3))
            }
            val desc = if (hook == "remote") "(Ljava/lang/Object;Ljava/lang/Object;ZZLjava/lang/String;)V"
                else "(Ljava/lang/Object;Ljava/lang/Object;)V"
            add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, hook, desc, false))
            add(InsnNode(Opcodes.RETURN))
        }
        node.methods.add(wrapper)
    }
}
