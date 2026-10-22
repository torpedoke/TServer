package tserver.game

data class LobbyAssignment(
    val player: PlayerId,
    val generation: MatchGeneration,
    val team: Int,
)

interface RoomControl {
    fun sendChat(text: String): OperationResult

    fun disconnect(player: PlayerId, generation: MatchGeneration): OperationResult

    fun assignLobbyTeam(assignment: LobbyAssignment): OperationResult
}
