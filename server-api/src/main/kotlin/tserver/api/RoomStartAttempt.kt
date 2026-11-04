package tserver.api

/** Acceptance and successful loading are different facts. */
enum class RoomStartState { LOADING, RUNNING, FAILED }

/** Bounded immutable current-attempt fact, scoped to the enclosing room instance. */
data class RoomStartAttempt(
    val attemptId: Long,
    val generation: Long,
    val state: RoomStartState,
    val mapId: String? = null,
    val failureCode: String? = null,
    val failureReason: String? = null,
    val rebuildRequired: Boolean = state == RoomStartState.FAILED,
) {
    init {
        require(attemptId > 0 && generation >= 0)
        require(mapId == null || mapId.length <= 1024 && mapId.none(Char::isISOControl))
        require(failureCode == null || failureCode.matches(Regex("[A-Z_]{1,64}")))
        require(failureReason == null || failureReason.length <= 512 && failureReason.none(Char::isISOControl))
        require((state == RoomStartState.FAILED) == rebuildRequired)
        require((state == RoomStartState.FAILED) == (failureCode != null))
        require(state == RoomStartState.FAILED || failureReason == null)
    }
}
