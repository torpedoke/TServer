package tserver.headless.official115

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.JumpInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.VarInsnNode

/**
 * 官方 1.15 `NetworkEngine.c(au)` 包 110 校验和分支的最小字节码接点。
 *
 * 原逻辑：`clientChecksum != engine.z()` 时踢人。补丁仅把这一处比较换成
 * `Official115ChecksumAdmission.allow(...)`，其余版本、密码、槽位、完整性检查完全不动。
 */
internal object Official115ChecksumAdmissionPatch {
    const val TARGET = "com.corrodinggames.rts.gameFramework.j.ad"
    private const val TARGET_INTERNAL = "com/corrodinggames/rts/gameFramework/j/ad"
    private const val METHOD_NAME = "c"
    private const val METHOD_DESCRIPTOR = "(Lcom/corrodinggames/rts/gameFramework/j/au;)V"
    private const val ENGINE_OWNER = "com/corrodinggames/rts/gameFramework/l"
    private const val CONNECTION_OWNER = "com/corrodinggames/rts/gameFramework/j/c"
    private const val HOOK_OWNER = "tserver/headless/official115/Official115ChecksumAdmission"
    private const val HOOK_NAME = "allow"
    private const val HOOK_DESCRIPTOR =
        "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;II)Z"

    fun patch(bytes: ByteArray): ByteArray = patch(bytes, TARGET_INTERNAL)

    internal fun patch(bytes: ByteArray, targetInternalName: String): ByteArray {
        val reader = ClassReader(bytes)
        require(reader.className == targetInternalName) {
            "字节码类名不匹配：${reader.className} != $targetInternalName"
        }
        val node = ClassNode()
        reader.accept(node, 0)
        val method = node.methods.firstOrNull {
            it.name == METHOD_NAME && it.desc == METHOD_DESCRIPTOR
        } ?: error("官方 NetworkEngine 缺少 $METHOD_NAME$METHOD_DESCRIPTOR")
        val instructions = method.instructions
        val snapshot = instructions.toArray().toList()

        val existingHooks = snapshot.count {
            it is MethodInsnNode && it.owner == HOOK_OWNER && it.name == HOOK_NAME &&
                it.desc == HOOK_DESCRIPTOR
        }
        if (existingHooks > 0) {
            check(existingHooks == 1) { "官方校验和接点重复：hook=$existingHooks" }
            return bytes
        }

        var matches = 0
        for (index in 2 until snapshot.size - 1) {
            val checksumCall = snapshot[index] as? MethodInsnNode ?: continue
            if (checksumCall.owner != ENGINE_OWNER || checksumCall.name != "z" ||
                checksumCall.desc != "()I"
            ) continue
            val branch = snapshot[index + 1] as? JumpInsnNode ?: continue
            if (branch.opcode != Opcodes.IF_ICMPEQ) continue
            val engineLoad = snapshot[index - 1] as? VarInsnNode ?: continue
            val checksumLoad = snapshot[index - 2] as? VarInsnNode ?: continue
            if (engineLoad.opcode != Opcodes.ALOAD || engineLoad.`var` != 2) continue
            if (checksumLoad.opcode != Opcodes.ILOAD || checksumLoad.`var` != 12) continue

            val replacement = InsnList().apply {
                // 局部变量 0 是当前 NetworkEngine 实例，也是运行时安装策略的 owner。
                add(VarInsnNode(Opcodes.ALOAD, 0))
                add(VarInsnNode(Opcodes.ALOAD, 4))
                add(VarInsnNode(Opcodes.ALOAD, 9))
                add(VarInsnNode(Opcodes.ALOAD, 4))
                add(MethodInsnNode(
                    Opcodes.INVOKEVIRTUAL,
                    CONNECTION_OWNER,
                    "f",
                    "()Ljava/lang/String;",
                    false,
                ))
                add(VarInsnNode(Opcodes.ILOAD, 12))
                add(VarInsnNode(Opcodes.ALOAD, 2))
                add(MethodInsnNode(
                    Opcodes.INVOKEVIRTUAL,
                    ENGINE_OWNER,
                    "z",
                    "()I",
                    false,
                ))
                add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOK_OWNER, HOOK_NAME, HOOK_DESCRIPTOR, false))
                add(JumpInsnNode(Opcodes.IFNE, branch.label))
            }
            instructions.insertBefore(checksumLoad, replacement)
            listOf<AbstractInsnNode>(checksumLoad, engineLoad, checksumCall, branch)
                .forEach(instructions::remove)
            matches += 1
        }
        check(matches == 1) {
            "官方校验和分支识别失败：期望 1 处，实际 $matches 处"
        }
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        node.accept(writer)
        return writer.toByteArray()
    }
}
