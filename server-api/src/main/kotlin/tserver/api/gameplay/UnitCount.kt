package tserver.api.gameplay

import tserver.api.Registration
import tserver.api.io.CallbackTarget
import java.util.Collections

/** ownerSlots=null 查询所有归属，空集合查询不到任何归属；默认不计死亡单位。 */
class UnitCountQuery(typeKeys: Set<String>, ownerSlots: Set<Int>? = null, val includeDead: Boolean = false) {
    val typeKeys: Set<String> = Collections.unmodifiableSet(LinkedHashSet(typeKeys))
    val ownerSlots: Set<Int>? = ownerSlots?.let { Collections.unmodifiableSet(LinkedHashSet(it)) }

    fun valid(): Boolean = typeKeys.size in 1..64 && typeKeys.all { it.isNotBlank() && it.length <= 128 } &&
        (ownerSlots == null || ownerSlots.size <= 256 && ownerSlots.all { it >= 0 })
}

data class UnitCount(val ownerSlot: Int?, val typeKey: String, val count: Long)
class UnitCountSnapshot(val context: GameplayContext, val tick: Long, counts: List<UnitCount>) {
    val counts: List<UnitCount> = Collections.unmodifiableList(ArrayList(counts))
}
sealed interface UnitCountResult {
    data class Available(val snapshot: UnitCountSnapshot) : UnitCountResult
    data class Rejected(val reason: UnitGameplayFailure) : UnitCountResult
}

data class UnitAvailabilitySpec(
    val context: GameplayContext,
    val query: UnitQuery,
    val notBeforeTick: Long = 0,
    val timeoutMillis: Long,
)
sealed interface UnitAvailabilityResult {
    data class Available(val snapshot: UnitSnapshot) : UnitAvailabilityResult
    data object TimedOut : UnitAvailabilityResult
    data class Rejected(val reason: UnitGameplayFailure) : UnitAvailabilityResult
}
enum class AvailabilityFailure { UNSUPPORTED, WRONG_THREAD, OWNER_CLOSED, STALE_TARGET, INVALID_ARGUMENT, QUEUE_FULL }
enum class AvailabilityState { PENDING, AVAILABLE, TIMED_OUT, REJECTED, CANCELLED, CONTEXT_EXPIRED, UNKNOWN }
fun interface UnitAvailabilityListener { fun onResult(result: UnitAvailabilityResult) }
interface UnitAvailabilityTicket : Registration { fun state(): AvailabilityState }
sealed interface AvailabilitySubmission {
    data class Accepted(val ticket: UnitAvailabilityTicket) : AvailabilitySubmission
    data class Rejected(val reason: AvailabilityFailure) : AvailabilitySubmission
}

/** 高层只读能力；宿主不支持时明确拒绝，不能当作数量为零。 */
interface PluginUnitOperations {
    fun count(query: UnitCountQuery): UnitCountResult
    /** 回调绑定对局目标；该单位满足条件不证明它由某次生成命令创建。 */
    fun whenAvailable(target: CallbackTarget, spec: UnitAvailabilitySpec,
                      listener: UnitAvailabilityListener): AvailabilitySubmission =
        AvailabilitySubmission.Rejected(AvailabilityFailure.UNSUPPORTED)
    object Unsupported : PluginUnitOperations {
        override fun count(query: UnitCountQuery) =
            throw tserver.api.UnsupportedCapabilityException(tserver.api.HostCapability.UNIT_OPERATIONS)
    }
}
