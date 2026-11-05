package tserver.game

/** A request may be accepted before the map and simulation have finished loading. */
enum class MatchStartState { LOADING, RUNNING, FAILED }

/** Immutable, instance-local fact. FAILED is terminal until the owning engine is destroyed. */
data class MatchStartAttempt(
    val attemptId: Long,
    val generation: MatchGeneration,
    val state: MatchStartState,
    val mapId: String? = null,
    val failureCode: OperationFailureCode? = null,
    /** Bounded one-line summary, never a stack trace or a mutable Throwable. */
    val failureReason: String? = null,
    val rebuildRequired: Boolean = state == MatchStartState.FAILED,
) {
    init {
        require(attemptId > 0 && generation.value >= 0)
        require(mapId == null || mapId.length <= 1024 && mapId.none(Char::isISOControl))
        require(failureReason == null || failureReason.length <= 512 && failureReason.none(Char::isISOControl))
        require((state == MatchStartState.FAILED) == rebuildRequired)
        require((state == MatchStartState.FAILED) == (failureCode != null))
        require(state == MatchStartState.FAILED || failureReason == null)
    }
}

/** This *new* operation was not started; the failed attempt may already have sent client packets. */
fun MatchStartAttempt.rebuildRejection(): OperationResult.Rejected = OperationResult.Rejected(
    RejectReason.LOAD_FAILED,
    OperationRejectionDetail(OperationFailureCode.START_FAILED_REBUILD_REQUIRED, "start-lifecycle", buildMap {
        put("attemptId", attemptId.toString())
        put("failedGeneration", generation.value.toString())
        put("rebuildRequired", "true")
        put(EXECUTION_NOT_STARTED, "true")
        failureCode?.let { put("failureCode", it.name) }
        failureReason?.let { put("reason", it) }
        mapId?.let { put("mapId", it) }
    }),
)
