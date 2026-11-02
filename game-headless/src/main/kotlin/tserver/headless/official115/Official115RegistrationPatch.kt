package tserver.headless.official115

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.*

/**
 * Optional packet suspension seam. Original bodies (including synchronization and all official
 * checks) are preserved. No hook touches return, command, lifecycle or D2 queue behavior.
 */
internal object Official115RegistrationPatch {
    const val TARGET = "com.corrodinggames.rts.gameFramework.j.ad"
    const val ORIGINAL_SYSTEM = "tserver\$registrationSystemOriginal"
    private const val ORIGINAL_GAME = "tserver\$registrationGameOriginal"
    private const val PACKET = "com/corrodinggames/rts/gameFramework/j/au"
    private const val CONNECTION = "com/corrodinggames/rts/gameFramework/j/c"
    private const val CALLBACK = "com/corrodinggames/rts/gameFramework/j/ac"
    private const val HOOK = "tserver/headless/official115/Official115RegistrationBridge"
    private const val DESC = "(L$PACKET;)V"

    fun patch(bytes: ByteArray): ByteArray {
        val node = ClassNode()
        ClassReader(bytes).accept(node, 0)
        require(node.name == TARGET.replace('.', '/')) { "Registration class mismatch" }
        if (node.methods.any { it.name == ORIGINAL_SYSTEM }) {
            check(node.methods.count { it.name == ORIGINAL_SYSTEM } == 1 &&
                node.methods.count { it.name == ORIGINAL_GAME } == 1 &&
                node.methods.flatMap { it.instructions.toArray().toList() }.count {
                    it is MethodInsnNode && it.owner == HOOK && it.name == "validateFinal"
                } == 1) { "Incomplete registration patch" }
            return bytes
        }
        val system = node.methods.singleOrNull { it.name == "c" && it.desc == DESC }
            ?: error("Official registration method missing")
        check(system.access and Opcodes.ACC_SYNCHRONIZED != 0) { "Official registration lock missing" }
        val game = node.methods.singleOrNull { it.name == "a" && it.desc == DESC }
            ?: error("Official game packet method missing")
        // This is the last official name check inside the registration lock, before player binding.
        val calls = system.instructions.toArray().filterIsInstance<MethodInsnNode>().filter {
            it.owner == CALLBACK && it.name == "a" && it.desc == "(L$CONNECTION;Ljava/lang/String;)Ljava/lang/String;"
        }
        check(calls.size == 1) { "Official final registration seam mismatch" }
        val call = calls.single()
        fun nextCode(insn: AbstractInsnNode): AbstractInsnNode {
            var next = insn.next ?: error("Truncated registration method")
            while (next.opcode < 0) next = next.next ?: error("Truncated registration method")
            return next
        }
        val store = nextCode(call) as? VarInsnNode ?: error("Missing final result store")
        val load = nextCode(store) as? VarInsnNode ?: error("Missing final result load")
        val branch = nextCode(load) as? JumpInsnNode ?: error("Missing final result branch")
        check(store.opcode == Opcodes.ASTORE && load.opcode == Opcodes.ALOAD &&
            store.`var` == load.`var` && branch.opcode == Opcodes.IFNULL)
        var cursor: AbstractInsnNode = branch.next
        var exit: LabelNode? = null
        while (cursor !== branch.label) {
            if (cursor is JumpInsnNode && cursor.opcode == Opcodes.GOTO) exit = cursor.label
            cursor = cursor.next ?: error("Missing registration success label")
        }
        val exitLabel = requireNotNull(exit) { "Missing registration lock exit" }
        // The original success path starts ALOAD 4; INVOKESTATIC aq.a(connection).
        val connectionLoad = nextCode(branch.label) as? VarInsnNode ?: error("Missing connection load")
        check(connectionLoad.opcode == Opcodes.ALOAD)
        val nativeCheck = nextCode(connectionLoad) as? MethodInsnNode ?: error("Missing original registration check")
        check(nativeCheck.opcode == Opcodes.INVOKESTATIC &&
            nativeCheck.owner == "com/corrodinggames/rts/gameFramework/j/aq" && nativeCheck.name == "a" &&
            nativeCheck.desc == "(L$CONNECTION;)V") { "Original registration check mismatch" }
        val finalCheck = InsnList().apply {
            add(VarInsnNode(Opcodes.ALOAD, 0))
            add(VarInsnNode(Opcodes.ALOAD, connectionLoad.`var`))
            add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "validateFinal", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false))
            add(JumpInsnNode(Opcodes.IFEQ, exitLabel))
        }
        system.instructions.insertBefore(connectionLoad, finalCheck)
        wrap(node, system, ORIGINAL_SYSTEM)
        wrap(node, game, ORIGINAL_GAME)
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        node.accept(writer)
        return writer.toByteArray()
    }

    private fun wrap(node: ClassNode, original: MethodNode, renamed: String) {
        val name = original.name
        val access = original.access
        original.name = renamed
        // The isolated original is an internal seam, not a second public registration endpoint.
        original.access = (original.access and (Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED).inv()) or Opcodes.ACC_PRIVATE
        // Keep the original synchronized body; the wrapper never holds its monitor while enqueueing.
        val wrapper = MethodNode(Opcodes.ASM9, access and Opcodes.ACC_SYNCHRONIZED.inv(),
            name, original.desc, original.signature, original.exceptions.toTypedArray())
        val proceed = LabelNode()
        wrapper.instructions.apply {
            add(VarInsnNode(Opcodes.ALOAD, 0))
            add(VarInsnNode(Opcodes.ALOAD, 1))
            add(MethodInsnNode(Opcodes.INVOKESTATIC, HOOK, "intercept", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false))
            add(JumpInsnNode(Opcodes.IFEQ, proceed))
            add(InsnNode(Opcodes.RETURN))
            add(proceed)
            add(FrameNode(Opcodes.F_SAME, 0, null, 0, null))
            add(VarInsnNode(Opcodes.ALOAD, 0))
            add(VarInsnNode(Opcodes.ALOAD, 1))
            add(MethodInsnNode(Opcodes.INVOKESPECIAL, node.name, renamed, original.desc, false))
            add(InsnNode(Opcodes.RETURN))
        }
        node.methods.add(wrapper)
    }
}
