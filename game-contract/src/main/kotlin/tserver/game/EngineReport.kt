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

/**
 * 真实模拟开始的内部事实；matchId 不等同于 generation 或 epoch。
 * startedAtNanos 与宿主同 JVM 的 System.nanoTime 同源，不是跨进程时戳。
 * 未知开始时间的引擎不得根据请求受理或首次查询补造原点。
 */
data class MatchTimeOrigin(
    val matchId: String,
    val startedAt: java.time.Instant,
    val startedAtNanos: Long,
)

data class EngineReport(
    val phase: EnginePhase,
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val tick: Long?,
    val epoch: SimulationEpoch = SimulationEpoch(0),
    val matchTimeOrigin: MatchTimeOrigin? = null,
    /** Null means no observed attempt / unsupported, never a successful start. */
    val startAttempt: MatchStartAttempt? = null,
)
