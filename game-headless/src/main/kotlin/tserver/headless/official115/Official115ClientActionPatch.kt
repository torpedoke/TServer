package tserver.headless.official115

import org.objectweb.asm.*

/** 只替换入站 packet 20 路径的官方命令校验，宿主 submit 与出站广播不走此接点。 */
internal object Official115ClientActionPatch {
    private const val NETWORK = "com/corrodinggames/rts/gameFramework/j/ad"
    private const val COMMAND = "com/corrodinggames/rts/gameFramework/e"
    private const val PACKET = "(Lcom/corrodinggames/rts/gameFramework/j/au;)V"
    private const val BRIDGE = "tserver/headless/official115/Official115ClientActions"

    fun patch(bytes: ByteArray, required: Boolean): ByteArray {
        val reader = ClassReader(bytes)
        check(reader.className == NETWORK)
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        var calls = 0
        var patched = 0
        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(access: Int, name: String, descriptor: String, signature: String?,
                                     exceptions: Array<out String>?): MethodVisitor {
                val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name != "a" || descriptor != PACKET) return delegate
                return object : MethodVisitor(Opcodes.ASM9, delegate) {
                    override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, itf: Boolean) {
                        if (owner == BRIDGE && name == "validate") patched++
                        if (opcode == Opcodes.INVOKEVIRTUAL && owner == COMMAND && name == "l" && descriptor == "()Z") {
                            calls++
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE, "validate", "(Ljava/lang/Object;)Z", false)
                        } else super.visitMethodInsn(opcode, owner, name, descriptor, itf)
                    }
                }
            }
        }, 0)
        if (patched == 1 && calls == 0) return bytes
        if (calls == 0 && !required) return bytes
        check(calls == 1 && patched == 0) { "客户端 action 校验接点不匹配，拒绝开放受保护房间" }
        return writer.toByteArray()
    }
}
