package tserver.runtime

import tserver.api.RoomStartAttempt
import tserver.api.RoomStartState
import tserver.game.MatchStartAttempt

internal fun MatchStartAttempt.toPublicStartAttempt() = RoomStartAttempt(
    attemptId, generation.value, RoomStartState.valueOf(state.name), mapId,
    failureCode?.name, failureReason, rebuildRequired,
)
