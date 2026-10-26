package tserver.runtime.command

/** 调试授权独立于房主身份。控制台由命令入口授予；玩家只能经显式测试开关放行。 */
data class DebugCommandPolicy(val allowRoomController: Boolean = false)
