package tserver.launcher.entry

import tserver.launcher.bootstrap.ServerConfiguration
import tserver.launcher.bootstrap.resolveRoomSpec
import tserver.api.room.StandardRoomCapabilityContracts
import tserver.runtime.plugin.PluginCatalog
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

internal fun ServerConfiguration.resolveProtocolRoomSpec(catalog: PluginCatalog, specId: String, authenticated: Boolean): ResolvedRoomSpec {
    val spec = resolveRoomSpec(catalog, specId, type = StandardRoomTypes.ENTRY,
        components = setOf(StandardRoomComponents.ENTRY_SERVICES),
        builtinComponents = setOf(StandardRoomComponents.ENTRY_PROTOCOL, StandardRoomComponents.ENTRY_SERVICES),
        supportedTypes = setOf(StandardRoomTypes.ENTRY, StandardRoomTypes.ROOM), connectionAdmissionSupported = false,
        entryPreset = if (authenticated) EntryFlowPlacement.AUTHENTICATED else EntryFlowPlacement.ORDINARY)
    spec.requireProtocolPlacement()
    if (authenticated) {
        require(StandardRoomComponents.ENTRY_SERVICES in spec.components) { "Authenticated entry requires its host services" }
        require(spec.requiredPlugins.any { StandardRoomCapabilityContracts.AUTHENTICATION.id in spec.authorizations[it]?.consume.orEmpty() }) {
            "Authenticated entry requires an explicitly authorized required credential provider"
        }
    }
    return spec
}
