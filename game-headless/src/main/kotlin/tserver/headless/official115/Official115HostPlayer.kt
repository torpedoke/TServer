package tserver.headless.official115

import java.lang.reflect.Modifier

/** PC 1.15 专用服的内部房主，不作为普通参赛玩家占用出生点。 */
internal class Official115HostPlayer(loader: ClassLoader, networkType: Class<*>) {
    private val playerType = Class.forName("com.corrodinggames.rts.game.n", false, loader)
    private val hostField = networkType.getField("z").apply {
        require(type == playerType && !Modifier.isStatic(modifiers))
    }
    private val playerAt = playerType.getMethod("k", Int::class.javaPrimitiveType).apply {
        require(Modifier.isStatic(modifiers) && returnType == playerType)
    }
    private val removeFromSlots = playerType.getMethod("I").apply {
        require(!Modifier.isStatic(modifiers) && returnType == Void.TYPE)
    }

    /** 仅在官方开房后、同一游戏线程内调用；不清空整张玩家表。 */
    fun detachDefaultHost(network: Any) {
        val original = hostField.get(network) ?: error("官方开房后没有本地房主")
        // k(-1) 返回已有的静态特殊对象，不创建玩家、不占正常槽位。
        val internalHost = playerAt.invoke(null, -1) ?: error("官方特殊房主对象缺失")
        if (original === internalHost) return
        // 官方 I() 只清除槽位表中指向 original 的引用，不影响其他玩家。
        removeFromSlots.invoke(original)
        hostField.set(network, internalHost)
    }
}
