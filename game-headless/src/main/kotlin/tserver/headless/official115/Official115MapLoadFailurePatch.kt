package tserver.headless.official115

import org.objectweb.asm.*
import org.objectweb.asm.tree.*

/** Only copy the caught map error before its stock printStackTrace; do not alter engine control flow. */
internal object Official115MapLoadFailurePatch {
    const val TARGET = "com.corrodinggames.rts.game.i"
    private const val INTERNAL = "com/corrodinggames/rts/game/i"
    private const val MAP_ERROR = "com/corrodinggames/rts/game/b/f"
    private const val BRIDGE = "tserver/headless/official115/Official115MapLoadErrors"
    private const val LOAD = "(ZZLcom/corrodinggames/rts/gameFramework/s;)V"

    /** Minimal test fixtures omit the real loader; the actual runtime calls requireSupported before initialization. */
    fun patch(bytes: ByteArray): ByteArray {
        val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
        require(node.name == INTERNAL)
        val method = node.methods.singleOrNull { it.name == "a" && it.desc == LOAD } ?: return bytes
        val calls = method.instructions.toArray().filterIsInstance<MethodInsnNode>()
        if (calls.count { it.owner == BRIDGE && it.name == "record" && it.desc == "(Ljava/lang/Throwable;)V" } == 1) return bytes
        val point = calls.singleOrNull { it.opcode == Opcodes.INVOKEVIRTUAL && it.owner == MAP_ERROR &&
            it.name == "printStackTrace" && it.desc == "()V" }
            ?: error("官方地图失败接点不匹配")
        check(method.tryCatchBlocks.any { it.type == MAP_ERROR }) { "官方地图异常处理结构不匹配" }
        val hook = InsnList().apply {
            add(InsnNode(Opcodes.DUP))
            add(MethodInsnNode(Opcodes.INVOKESTATIC, BRIDGE, "record", "(Ljava/lang/Throwable;)V", false))
        }
        method.instructions.insertBefore(point, hook)
        return ClassWriter(ClassWriter.COMPUTE_MAXS).also(node::accept).toByteArray()
    }

    fun requireSupported(loader: Official115ClassLoader) {
        val resource = requireNotNull(loader.findResource(INTERNAL + ".class")) { "官方游戏类缺失" }
        val bytes = resource.openConnection().apply { useCaches = false }.getInputStream().use { it.readBytes() }
        val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
        check(node.methods.any { it.name == "a" && it.desc == LOAD }) { "官方地图加载方法缺失" }
        patch(bytes) // Fail before engine initialization if this version cannot retain the concrete error.
    }
}
