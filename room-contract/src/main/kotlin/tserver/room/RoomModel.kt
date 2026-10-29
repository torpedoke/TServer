package tserver.room

import java.time.Duration
import java.util.Collections

enum class RoomRole { GAME, ENTRY }
enum class EntryMode { REDIRECT, LOBBY }
enum class RoomLifecycle { STARTING, READY, DRAINING, CLOSING, CLOSED, FAILED, CLEANUP_FAILED }
enum class GamePhase { LOBBY, IN_MATCH, FINISHED }
enum class RoomCapability { AUTHORITATIVE_GAME, BATTLEROOM, ENTRY_QUESTION, DIRECT_MESSAGE, REDIRECT }
enum class AdmissionMode { OPEN, HANDOFF_ONLY, CLOSED }

/** 相同名字的 Mod 不证明兼容；content 应是所选资源集合的内容标识。 */
data class CompatibilityKey(val protocol: String, val content: String) {
    init { require(protocol.isNotBlank() && content.isNotBlank()) }
}

sealed interface RoomSpec {
    val id: RoomSpecId
    val compatibility: CompatibilityKey
    val role: RoomRole
}

data class GameRoomSpec(
    override val id: RoomSpecId,
    override val compatibility: CompatibilityKey,
) : RoomSpec { override val role: RoomRole get() = RoomRole.GAME }

data class EntryRoomSpec(
    override val id: RoomSpecId,
    override val compatibility: CompatibilityKey,
    val mode: EntryMode,
) : RoomSpec { override val role: RoomRole get() = RoomRole.ENTRY }

/** occupied 包含直接连接和 AI 等真实占用；pending 包含尚未完成接纳的预留。 */
data class RoomCapacity(val limit: Int, val occupied: Int, val pending: Int) {
    init { require(limit >= 0 && occupied >= 0 && pending >= 0) }
    val available: Int get() = (limit.toLong() - occupied - pending).coerceAtLeast(0).toInt()
}

/** 目录中的不可变事实，不持有 Room、引擎或 worker 对象。 */
class RoomDescriptor(
    val ref: RoomRef,
    val spec: RoomSpec,
    val lifecycle: RoomLifecycle,
    val gamePhase: GamePhase?,
    val admission: AdmissionMode,
    val capacity: RoomCapacity,
    val endpoint: RedirectEndpoint?,
    capabilities: Set<RoomCapability>,
    pools: Set<PoolId> = emptySet(),
) {
    val capabilities: Set<RoomCapability> = Collections.unmodifiableSet(HashSet(capabilities))
    val pools: Set<PoolId> = Collections.unmodifiableSet(HashSet(pools))

    init { require(spec.role == RoomRole.GAME || gamePhase == null) }

    /** 仅是候选提示，不能代替目标方的原子预留。 */
    val acceptsNewPlayers: Boolean get() = spec.role == RoomRole.GAME &&
        lifecycle == RoomLifecycle.READY && gamePhase == GamePhase.LOBBY &&
        admission != AdmissionMode.CLOSED && capacity.available > 0 && endpoint != null
}

/** 每一跳收到后转成本地单调时钟期限；重试不能延长同一请求的有效期。 */
data class RequestBudget(val duration: Duration) {
    init { require(!duration.isZero && !duration.isNegative && duration <= Duration.ofMinutes(5)) }
}

enum class RoomFailure {
    UNSUPPORTED, NOT_AUTHORIZED, NOT_READY, NOT_FOUND, STALE_ROOM, STALE_CONNECTION,
    INVALID_STATE, INVALID_ARGUMENT, INCOMPATIBLE, FULL, EXPIRED, KEY_CONFLICT,
    LIMIT_REACHED, UNAVAILABLE, FAILED, OUTCOME_UNKNOWN,
}

sealed interface RoomResult<out T> {
    data class Value<T>(val value: T) : RoomResult<T>
    data class Rejected(val reason: RoomFailure) : RoomResult<Nothing>
    /** 请求可能已经生效；必须查询原 ID，不能自动重发。 */
    data object Unknown : RoomResult<Nothing>
}

/** 宿主控制 SPI。poll 只读取已发布结果，不阻塞、不重发，也不执行插件闭包。 */
fun interface RoomCall<out T> {
    fun poll(): RoomResult<T>?

    companion object {
        fun <T> completed(result: RoomResult<T>): RoomCall<T> = RoomCall { result }
        fun <T> unsupported(): RoomCall<T> = completed(RoomResult.Rejected(RoomFailure.UNSUPPORTED))
    }
}
