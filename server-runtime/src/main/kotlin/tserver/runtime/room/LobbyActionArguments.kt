package tserver.runtime.room

import tserver.game.LobbyAction
import tserver.game.LobbyMemberReference
import tserver.game.LobbyPosition
import tserver.game.LobbySettingsPatch
import tserver.game.LobbyTeam
import tserver.game.StartingCredits

/** Shared contract-shape validation only. Backend-specific IDs, catalogues and authorization stay at their own boundary. */
internal object LobbyActionArguments {
    fun valid(action: LobbyAction): Boolean = when (action) {
        is LobbyAction.UpdateSettings -> with(action.patch) {
            val selectedMap = map
            val units = startingUnits
            val credits = startingCredits
            val income = incomeMultiplier
            this != LobbySettingsPatch() &&
                (selectedMap == null || selectedMap.id.value.isNotBlank()) &&
                (units == null || units.value.isNotBlank()) &&
                (credits !is StartingCredits.Preset || credits.index in 0..8) &&
                (income == null || income.isFinite() && income > 0f) &&
                (unitCap?.let { it in 1..1_000_000 } ?: true)
        }
        is LobbyAction.MovePlayer -> (action.expectedSlot?.let { it >= 0 } ?: true) &&
            (action.expectedJoinSequence?.let { it >= 0 } ?: true) &&
            (action.team?.let(::validLobbyTeam) ?: true) && when (val position = action.position) {
            is LobbyPosition.Slot -> position.index >= 0
            LobbyPosition.Spectator -> true
        }
        is LobbyAction.SetTeam -> (action.expectedSlot?.let { it >= 0 } ?: true) &&
            (action.expectedJoinSequence?.let { it >= 0 } ?: true) && validLobbyTeam(action.team)
        is LobbyAction.RemoveAi -> validMemberReference(action.target)
        is LobbyAction.SwapPlayers -> action.first.player != action.second.player &&
            action.first.slot != action.second.slot && validMemberReference(action.first) && validMemberReference(action.second)
        LobbyAction.AddAi, is LobbyAction.RemovePlayer -> true
    }

    private fun validMemberReference(ref: LobbyMemberReference): Boolean =
        ref.player.value.isNotBlank() && ref.joinSequence >= 0 && ref.slot >= 0

    private fun validLobbyTeam(team: LobbyTeam): Boolean = when (team) {
        is LobbyTeam.Fixed -> team.index in 0..99
        LobbyTeam.Auto -> true
    }

}
