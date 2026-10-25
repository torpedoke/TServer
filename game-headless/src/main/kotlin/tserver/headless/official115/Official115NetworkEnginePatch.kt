package tserver.headless.official115

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/**
 * 官方 1.15 {@code NetworkEngine.d(float)} 的最小字节码接点。
 *
 * 该方法只设置返厅计时字段并调用一次 {@code j(String)} 广播通知。ASM 仅把这一次
 * {@code invokevirtual j(String)} 换成 {@code invokestatic dispatch(Object, String)}，
 * 计时字段、其它系统消息和返厅包/清理逻辑全部保持原样。JAR 文件不会被修改。
 */
internal object Official115NetworkEnginePatch {
    const val TARGET = "com.corrodinggames.rts.gameFramework.j.ad"
    private const val TARGET_INTERNAL = "com/corrodinggames/rts/gameFramework/j/ad"
    private const val HOOK_OWNER = "tserver/headless/official115/Official115ReturnAnnouncements"
    private const val HOOK_NAME = "dispatch"
    private const val HOOK_DESCRIPTOR = "(Ljava/lang/Object;Ljava/lang/String;)V"
    private const val METHOD_NAME = "d"
    private const val METHOD_DESCRIPTOR = "(F)V"
    private const val NOTIFICATION_NAME = "j"
    private const val NOTIFICATION_DESCRIPTOR = "(Ljava/lang/String;)V"

    fun patch(bytes: ByteArray): ByteArray = patch(bytes, TARGET_INTERNAL)

    internal fun patch(bytes: ByteArray, targetInternalName: String): ByteArray {
        val reader = ClassReader(bytes)
        require(reader.className == targetInternalName) {
            "字节码类名不匹配：${reader.className} != $targetInternalName"
        }
        val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
        var methodSeen = false
        var notificationCalls = 0
        var hookCalls = 0
        reader.accept(
            object : ClassVisitor(Opcodes.ASM9, writer) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<out String>?,
                ): MethodVisitor {
                    val delegate = super.visitMethod(access, name, descriptor, signature, exceptions)
                    if (name != METHOD_NAME || descriptor != METHOD_DESCRIPTOR) return delegate
                    methodSeen = true
                    return object : MethodVisitor(Opcodes.ASM9, delegate) {
                        override fun visitMethodInsn(
                            opcode: Int,
                            owner: String,
                            name: String,
                            descriptor: String,
                            isInterface: Boolean,
                        ) {
                            if (owner == HOOK_OWNER && name == HOOK_NAME && descriptor == HOOK_DESCRIPTOR) {
                                hookCalls += 1
                            }
                            if (
                                opcode == Opcodes.INVOKEVIRTUAL &&
                                owner == targetInternalName &&
                                name == NOTIFICATION_NAME &&
                                descriptor == NOTIFICATION_DESCRIPTOR
                            ) {
                                notificationCalls += 1
                                // 原 invokevirtual 的栈已经是 [engine, text]，静态桥接直接消费二者。
                                super.visitMethodInsn(
                                    Opcodes.INVOKESTATIC,
                                    HOOK_OWNER,
                                    HOOK_NAME,
                                    HOOK_DESCRIPTOR,
                                    false,
                                )
                                return
                            }
                            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface)
                        }
                    }
                }
            },
            0,
        )
        check(methodSeen) { "官方 NetworkEngine 缺少 $METHOD_NAME$METHOD_DESCRIPTOR：$targetInternalName" }
        // 已经改过就直接返回，便于重复调用时不重复注入。
        if (hookCalls > 0) {
            check(hookCalls == 1 && notificationCalls == 0) {
                "官方返厅通知包含不完整或重复接点：hook=$hookCalls, original=$notificationCalls"
            }
            return bytes
        }
        check(notificationCalls == 1) {
            "官方 NetworkEngine.$METHOD_NAME$METHOD_DESCRIPTOR 的 $NOTIFICATION_NAME$NOTIFICATION_DESCRIPTOR " +
                "调用数应为 1，实际为 $notificationCalls"
        }
        return writer.toByteArray()
    }
}
