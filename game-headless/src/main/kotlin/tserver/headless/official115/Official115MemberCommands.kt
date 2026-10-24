package tserver.headless.official115

import tserver.game.LobbyPosition
import tserver.game.LobbyTeam

/** 仅翻译原版房主管理请求；self_* 继续由官方处理。 */
internal object Official115MemberCommands {
    data class Parsed(val sourceSlot: Int, val position: LobbyPosition? = null, val team: LobbyTeam? = null)

    fun parse(name: String, arguments: String): Parsed? {
        if (arguments.length > 1024) return null
        val args = arguments.trim().split(Regex("\\s+"))
        if (name !in setOf("move", "team")) return null
        if (args.size !in (if (name == "move") 2..3 else 2..2)) return null
        val source = args[0].toIntOrNull()?.takeIf { it >= 1 }?.minus(1) ?: return null
        val value = args[1].toIntOrNull() ?: return null
        if (name == "team") {
            val team = when (value) {
                -1 -> LobbyTeam.Auto
                in 1..99 -> LobbyTeam.Fixed(value - 1)
                else -> return null
            }
            return Parsed(source, team = team)
        }
        val position = when {
            value == -2 -> LobbyPosition.Spectator
            value >= 1 -> LobbyPosition.Slot(value - 1)
            else -> return null
        }
        val team = if (args.size == 2) null else when (val wire = args[2].toIntOrNull() ?: return null) {
            -1 -> LobbyTeam.Auto
            // 官方 self_move 直接写这个附带值；与独立 self_team 的减一转换不同。
            in 1..99 -> LobbyTeam.Fixed(wire)
            else -> return null
        }
        // 原版观战请求可以附带 -1；最终队伍仍由观战语义决定。
        if (position == LobbyPosition.Spectator && team is LobbyTeam.Fixed) return null
        return Parsed(source, position, team)
    }
}
