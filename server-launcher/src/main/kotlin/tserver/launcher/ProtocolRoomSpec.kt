package tserver.launcher

import tserver.room.ComposedRoomState
import tserver.room.StandardRoomComponents
import tserver.room.StandardRoomTypes
import tserver.runtime.room.ResolvedRoomSpec

/** This launcher still owns a concrete protocol listener/transport, not a replaceable endpoint port. */
internal fun ResolvedRoomSpec.requireProtocolPlacement() {
    require(roomType == StandardRoomTypes.ENTRY || roomType == StandardRoomTypes.ROOM) { "Unsupported PROTOCOL room type" }
    val defaults = if (includeDefaults && roomType == StandardRoomTypes.ENTRY)
        setOf(StandardRoomComponents.ENTRY_PROTOCOL) - excludedDefaults else emptySet()
    require(StandardRoomComponents.ENTRY_PROTOCOL in components + defaults) {
        "PROTOCOL placement requires core.entry.protocol; replacement listener/endpoint contracts are not implemented"
    }
    require(selectedPolicyProviders.isEmpty()) {
        "PROTOCOL has no game policy backend; selected policies are unsupported"
    }
}

internal fun entryRoomConfigurationState(stopping: Boolean, hasResources: Boolean, closePending: Boolean,
    failure: String?, componentState: ComposedRoomState?): String = when {
    stopping && hasResources -> if (closePending) "CLEANUP_PENDING" else "STOPPING"
    !hasResources -> "CLOSED"
    failure != null -> failure
    else -> componentState?.name ?: "AWAITING_HOST_VALIDATION"
}
