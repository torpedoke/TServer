package tserver.headless.official115

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.*

/** Stock ad.b(Z)Z unconditionally calls aa() before constructing TCP/UDP acceptors.
 * When configured, replace only that reset with the deployment namespace, without preferences.save().
 * Patching after hosting returned would race the first packet 161. The on-disk jar is never changed. */
internal object Official115ServerNamespacePatch {
    private const val NETWORK = "com/corrodinggames/rts/gameFramework/j/ad"
    private const val ENGINE = "com/corrodinggames/rts/gameFramework/l"
    private const val SETTINGS = "com/corrodinggames/rts/gameFramework/SettingsEngine"

    fun patch(bytes: ByteArray, namespace: String): ByteArray {
        Official115ServerNamespace.requireValid(namespace)
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        require(node.name == NETWORK) { "Server namespace patch target mismatch" }
        val host = node.methods.singleOrNull { it.name == "b" && it.desc == "(Z)Z" }
            ?: error("Official hosting b(Z)Z is missing or ambiguous")
        val resets = host.instructions.toArray().filterIsInstance<MethodInsnNode>().filter {
            it.opcode == Opcodes.INVOKEVIRTUAL && it.owner == NETWORK && it.name == "aa" && it.desc == "()V"
        }
        check(resets.size == 1) { "Official hosting UUID reset aa()V count must be 1, was " + resets.size }
        val reset = resets.single()
        val instructions = host.instructions.toArray()
        val firstAcceptor = instructions.indexOfFirst { it is MethodInsnNode &&
            it.owner == "com/corrodinggames/rts/gameFramework/j/ao" && it.name == "<init>" }
        check(firstAcceptor > instructions.indexOf(reset)) { "Official UUID reset must precede listener construction" }
        host.instructions.insertBefore(reset, InsnList().apply {
            add(InsnNode(Opcodes.POP)) // consume the original aa() receiver
            add(MethodInsnNode(Opcodes.INVOKESTATIC, ENGINE, "B", "()L$ENGINE;", false))
            add(FieldInsnNode(Opcodes.GETFIELD, ENGINE, "bQ", "L$SETTINGS;"))
            add(LdcInsnNode(namespace))
            add(FieldInsnNode(Opcodes.PUTFIELD, SETTINGS, "networkServerId", "Ljava/lang/String;"))
        })
        host.instructions.remove(reset)
        return ClassWriter(ClassWriter.COMPUTE_MAXS).also(node::accept).toByteArray()
    }
}
