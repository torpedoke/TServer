package tserver.headless.official115

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.VarInsnNode

/** Replace only the verified accept call, retaining the official TCP/UDP bind and connection code. */
internal object Official115DirectModSyncPatch {
    const val TARGET = "com.corrodinggames.rts.gameFramework.j.ao"
    fun patch(original: ByteArray): ByteArray {
        val node = ClassNode()
        ClassReader(original).accept(node, 0)
        val method = node.methods.single { it.name == "run" && it.desc == "()V" }
        val call = method.instructions.toArray().filterIsInstance<MethodInsnNode>().single {
            it.opcode == Opcodes.INVOKEVIRTUAL && it.owner == "java/net/ServerSocket" &&
                it.name == "accept" && it.desc == "()Ljava/net/Socket;"
        }
        val owner = TARGET.replace('.', '/')
        check(node.fields.any { it.name == "r" && it.desc == "Lcom/corrodinggames/rts/gameFramework/j/ad;" })
        check(node.fields.any { it.name == "f" && it.desc == "Z" })
        method.instructions.insertBefore(call, InsnList().apply {
            add(VarInsnNode(Opcodes.ALOAD, 0))
            add(FieldInsnNode(Opcodes.GETFIELD, owner, "r", "Lcom/corrodinggames/rts/gameFramework/j/ad;"))
            add(VarInsnNode(Opcodes.ALOAD, 0))
            add(FieldInsnNode(Opcodes.GETFIELD, owner, "f", "Z"))
        })
        method.instructions.set(call, MethodInsnNode(Opcodes.INVOKESTATIC,
            "tserver/headless/official115/Official115DirectModSync", "accept",
            "(Ljava/net/ServerSocket;Ljava/lang/Object;Z)Ljava/net/Socket;", false))
        return ClassWriter(ClassWriter.COMPUTE_MAXS).also { node.accept(it) }.toByteArray()
    }
}
