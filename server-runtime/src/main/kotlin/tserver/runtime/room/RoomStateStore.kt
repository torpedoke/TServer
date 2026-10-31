package tserver.runtime.room

import tserver.room.*
import java.time.Duration

/** 单实例状态收敛；由宿主线程写入，读取时按本地单调时钟计算质量。 */
class RoomStateStore(
    private val ref: RoomRef,
    private val specId: RoomSpecId,
    private val role: RoomRole,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private var sequence: Long? = null
    private var receivedAt: Long = 0
    private var validNanos: Long = 0
    private var initialAgeNanos: Long = 0
    private var descriptor: RoomDescriptor? = null
    private var failure: String? = null
    private var process = RoomProcessState.STARTING

    fun process(state: RoomProcessState) { process = state }

    /** validity 是接收端计算的剩余预算；重复或乱序样本不能延长预算。 */
    fun sample(seq: Long, value: RoomDescriptor, validity: Duration, initialAge: Duration = Duration.ZERO): Boolean {
        require(!validity.isNegative && !initialAge.isNegative)
        if (value.ref != ref || value.spec.id != specId || value.spec.role != role || seq < 0 ||
            sequence?.let { seq <= it } == true) return false
        sequence = seq
        receivedAt = nanoTime()
        validNanos = validity.toNanos()
        initialAgeNanos = initialAge.toNanos()
        descriptor = value
        failure = null
        return true
    }

    fun failed(reason: String) { failure = reason }

    /** 剩余预算只在本进程使用；每次转发前重新计算，不能借心跳续期。 */
    fun remainingNanos(): Long = if (failure != null || sequence == null) 0 else
        (validNanos - (nanoTime() - receivedAt).coerceAtLeast(0)).coerceAtLeast(0)

    fun snapshot(): RoomRuntimeState {
        val age = if (sequence == null) null else (nanoTime() - receivedAt).coerceAtLeast(0)
        val quality = when {
            failure != null -> RoomSampleQuality.FAILED
            age == null -> RoomSampleQuality.NEVER_SAMPLED
            age >= validNanos -> RoomSampleQuality.STALE
            else -> RoomSampleQuality.FRESH
        }
        return RoomRuntimeState(ref, specId, role, process, quality, sequence,
            age?.let { Duration.ofNanos((it + initialAgeNanos).coerceAtLeast(0)).toMillis() }, descriptor,
            failure ?: if (quality == RoomSampleQuality.STALE) "SNAPSHOT_STALE" else null)
    }
}
