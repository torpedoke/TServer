package tserver.headless.official115

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode

/** Redact only the official preregistration query log; connection.o retains the full credential. */
internal object Official115QueryLogPatch {
    fun patch(bytes: ByteArray): ByteArray {
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        var patched = 0
        node.methods.forEach { method ->
            var query = false
            method.instructions.toArray().forEach { instruction ->
                if (instruction is LdcInsnNode && (instruction.cst as? String)?.trimEnd() == "Using query string:") query = true
                if (query && instruction is MethodInsnNode && instruction.owner == "com/corrodinggames/rts/gameFramework/j/c" &&
                    instruction.name == "c" && instruction.desc == "(Ljava/lang/String;)V") {
                    method.instructions.insertBefore(instruction, MethodInsnNode(Opcodes.INVOKESTATIC,
                        "tserver/headless/official115/Official115QueryLogs", "redact", "(Ljava/lang/String;)Ljava/lang/String;", false))
                    patched++
                    query = false
                }
            }
        }
        check(patched == 1) { "Official query log hook mismatch" }
        return ClassWriter(ClassWriter.COMPUTE_MAXS).also { node.accept(it) }.toByteArray()
    }
}

internal object Official115QueryLogs {
    @JvmStatic fun redact(message: String): String {
        if (!message.startsWith("Using query string:")) return message
        val query = message.substringAfter(':').trimStart()
        // An unprefixed query can itself be a room handoff credential.
        val prefix = listOf("txjsmd2_", "txjsmd3r_", "txjsmd4_", "txjsmd4r_").firstOrNull { query.startsWith(it) }.orEmpty()
        return "Using query string:${prefix}<redacted>"
    }
}
