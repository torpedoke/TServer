package tserver.headless.official115

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.*

/** Apply capacity after the native hosting reset, before host allocation and socket creation. */
internal object Official115HostingCapacityPatch {
    private const val TARGET = "com/corrodinggames/rts/gameFramework/j/ad"
    private const val PLAYER = "com/corrodinggames/rts/game/n"

    fun patch(bytes: ByteArray, requestedCapacity: Int, targetInternalName: String = TARGET): ByteArray {
        require(requestedCapacity in 1..100) { "Official capacity must be in 1..100" }
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        require(node.name == targetInternalName) { "Hosting capacity target class mismatch" }
        val host = node.methods.singleOrNull { it.name == "b" && it.desc == "(Z)Z" }
            ?: error("Official hosting method b(Z)Z is missing or ambiguous")
        val resets = host.instructions.toArray().filterIsInstance<MethodInsnNode>().filter {
            it.opcode == Opcodes.INVOKEVIRTUAL && it.owner == targetInternalName && it.name == "q" && it.desc == "()V"
        }
        check(resets.size == 1) { "Official hosting reset q()V count must be 1, was " + resets.size }
        val reset = resets.single()
        val physical = maxOf(10, requestedCapacity)
        fun realNext(insn: AbstractInsnNode?): AbstractInsnNode? {
            var next = insn?.next
            while (next != null && next.opcode < 0) next = next.next
            return next
        }
        val value = realNext(reset)
        val flag = realNext(value)
        val resize = realNext(flag)
        if (resize is MethodInsnNode && resize.opcode == Opcodes.INVOKESTATIC &&
            resize.owner == PLAYER && resize.name == "b" && resize.desc == "(IZ)V") {
            check(value is LdcInsnNode && value.cst == physical && flag?.opcode == Opcodes.ICONST_1) {
                "Hosting capacity hook already has a different or invalid capacity"
            }
            return bytes
        }
        host.instructions.insert(reset, InsnList().apply {
            add(LdcInsnNode(physical))
            add(InsnNode(Opcodes.ICONST_1))
            add(MethodInsnNode(Opcodes.INVOKESTATIC, PLAYER, "b", "(IZ)V", false))
        })
        return ClassWriter(ClassWriter.COMPUTE_MAXS).also(node::accept).toByteArray()
    }
}
