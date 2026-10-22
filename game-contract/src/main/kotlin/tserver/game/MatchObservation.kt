package tserver.game

data class PlayerView(
    val id: PlayerId,
    val generation: MatchGeneration,
    val slot: Int,
)

data class MatchSnapshot(
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val tick: Long?,
    val players: List<PlayerView>,
)

interface MatchObservation {
    fun snapshot(): MatchSnapshot
}
