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
    /**
     * 返回一次不可变采样。玩家标识只在 [MatchSnapshot.generation] 内有效。
     * 快照不得持有活的引擎对象。
     */
    fun snapshot(): MatchSnapshot
}
