package tserver.room

/** 采样质量与房间生命周期相互独立；缺少事实不表示空房。 */
enum class RoomSampleQuality { NEVER_SAMPLED, FRESH, STALE, FAILED }
enum class RoomProcessState { STARTING, ALIVE, STOPPING, EXITED, UNKNOWN }

/** 已发布的实例事实；descriptor 为 null 时不得推断人数或容量。 */
data class RoomRuntimeState(
    val ref: RoomRef,
    val specId: RoomSpecId,
    val role: RoomRole,
    val process: RoomProcessState,
    val quality: RoomSampleQuality,
    val sampleSequence: Long?,
    val sampleAgeMillis: Long?,
    val descriptor: RoomDescriptor?,
    val reason: String?,
) {
    val schedulable: Boolean get() = quality == RoomSampleQuality.FRESH &&
        process == RoomProcessState.ALIVE && descriptor?.acceptsNewPlayers == true
}
