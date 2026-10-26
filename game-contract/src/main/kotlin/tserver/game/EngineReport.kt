package tserver.game

enum class EnginePhase {
    ABSENT,
    READY,
    LOBBY,
    IN_MATCH,
    DESTROYED,
}

@JvmInline
value class SessionId(val value: String)

@JvmInline
value class MatchGeneration(val value: Long)

@JvmInline
value class PlayerId(val value: String)

data class EngineReport(
    val phase: EnginePhase,
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val tick: Long?,
    val epoch: SimulationEpoch = SimulationEpoch(0),
)
