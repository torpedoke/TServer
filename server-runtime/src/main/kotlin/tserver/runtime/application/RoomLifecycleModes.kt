package tserver.runtime.application

/** Lifecycle action configuration remains string-based for existing room settings. */
internal object BuiltInEndModes {
    const val RETURN_TO_LOBBY = "return_to_lobby"
    const val CLOSE_ROOM = "close_room"
    const val RESTART_ROOM = "restart_room"

    /** 只有三个内置动作可写入配置；插件策略经 room.policies.automatic_end 显式选择。 */
    fun isBuiltIn(mode: String): Boolean = mode == RETURN_TO_LOBBY || mode == CLOSE_ROOM || mode == RESTART_ROOM

    fun action(mode: String): tserver.api.policy.AutomaticEndAction = when (mode) {
        CLOSE_ROOM -> tserver.api.policy.AutomaticEndAction.CLOSE_ROOM
        RESTART_ROOM -> tserver.api.policy.AutomaticEndAction.RESTART_ROOM
        RETURN_TO_LOBBY -> tserver.api.policy.AutomaticEndAction.RETURN_TO_LOBBY
        else -> error("未知的结束模式：$mode")
    }
}
