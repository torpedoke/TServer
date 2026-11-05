package tserver.headless.official115

import tserver.game.LobbyPosition
import tserver.game.LobbyTeam

/**
 * Pure translation of official 1.15 self commands. This type deliberately has no actor/slot lookup.
 * The adapter binds the authenticated connection and its current identity BEFORE enqueueing.
 *
 * Evidence: ad.b(c,n,String,String), bytecode offsets 963..2105. self_move's optional ally group
 * is written directly (1655..1661); self_team subtracts one (2038..2042). Spectating overrides
 * even a valid explicit ally group (1684..1692). Limits/locks/occupancy remain executor checks.
 */
internal object Official115SelfMemberCommands {
    enum class Failure { ARGUMENT_TOO_LONG, ARGUMENT_COUNT, INVALID_INTEGER, INVALID_POSITION, INVALID_TEAM }

    sealed interface Result {
        data object NotHandled : Result
        data class Rejected(val code: Failure) : Result
        sealed interface Parsed : Result {
            data class Move(val position: LobbyPosition, val team: LobbyTeam?) : Parsed
            data class SetTeam(val team: LobbyTeam) : Parsed
        }
    }

    /** A recognized but invalid command is always Rejected, never NotHandled / official fallthrough. */
    fun parse(name: String, arguments: String): Result {
        if (name != "self_move" && name != "self_team") return Result.NotHandled
        if (arguments.length > 1024) return Result.Rejected(Failure.ARGUMENT_TOO_LONG)
        val trimmed = arguments.trim()
        val args = if (trimmed.isEmpty()) emptyList() else trimmed.split(WHITESPACE)
        val allowed = if (name == "self_move") 1..2 else 1..1
        if (args.size !in allowed) return Result.Rejected(Failure.ARGUMENT_COUNT)
        val value = args[0].toIntOrNull() ?: return Result.Rejected(Failure.INVALID_INTEGER)
        if (name == "self_team") {
            val team = when (value) {
                -1 -> LobbyTeam.Auto
                in 1..99 -> LobbyTeam.Fixed(value - 1)
                else -> return Result.Rejected(Failure.INVALID_TEAM)
            }
            return Result.Parsed.SetTeam(team)
        }
        val position = when {
            value == -2 -> LobbyPosition.Spectator
            value >= 1 -> LobbyPosition.Slot(value - 1)
            else -> return Result.Rejected(Failure.INVALID_POSITION)
        }
        val team = if (args.size == 1) null else {
            when (val wire = args[1].toIntOrNull() ?: return Result.Rejected(Failure.INVALID_INTEGER)) {
                -1 -> LobbyTeam.Auto
                in 1..99 -> LobbyTeam.Fixed(wire)
                else -> return Result.Rejected(Failure.INVALID_TEAM)
            }
        }
        // Official 1.15 accepts -2 with an optional VALID group, then forces spectator state.
        // Normalize it rather than forwarding a fixed group the typed executor rightly rejects.
        return Result.Parsed.Move(position, if (position == LobbyPosition.Spectator) null else team)
    }

    private val WHITESPACE = Regex("\\s+")
}
