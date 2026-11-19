package tserver.launcher.bootstrap

import tserver.launcher.entry.ENTRY_FLOW_PLUGIN
import tserver.launcher.entry.EntryFlowPlacement
import tserver.room.*
import tserver.runtime.plugin.*
import tserver.runtime.room.*

/** One resolution boundary for standalone rooms, official workers and in-process entry rooms. */
internal fun ServerConfiguration.resolveRoomSpec(
    catalog: PluginCatalog,
    specId: String = "default",
    type: RoomTypeId = StandardRoomTypes.GAME,
    components: Set<RoomComponentId> = emptySet(),
    builtinComponents: Set<RoomComponentId> = setOf(StandardRoomComponents.OFFICIAL_GAME),
    supportedTypes: Set<RoomTypeId> = setOf(StandardRoomTypes.GAME, StandardRoomTypes.ROOM),
    connectionAdmissionSupported: Boolean = true,
    entryPreset: EntryFlowPlacement = EntryFlowPlacement.OTHER,
    // Protocol placements cannot promise an official native request guard. This is not runtime proof.
    nativeLobbyGateSupported: Boolean = builtinComponents.any {
        it == StandardRoomComponents.OFFICIAL_GAME || it == StandardRoomComponents.OFFICIAL_LOBBY
    },
): ResolvedRoomSpec {
    val available = catalog.descriptors.mapTo(linkedSetOf()) { it.id }
    require((requiredPlugins - available).isEmpty()) {
        "Required plugins are missing, disabled or invalid: " + (requiredPlugins - available).sorted().joinToString(",")
    }
    val roomDescriptors = catalog.forLifecycle(PluginLifecycle.ROOM)
    val defaults = RoomSpecDefaults(
        specId = specId, roomType = type, components = components,
        disabledPlugins = disabledPlugins,
        requiredPlugins = requiredPlugins.intersect(roomDescriptors.mapTo(linkedSetOf()) { it.id }),
        authorizations = roomDescriptors.associate { descriptor ->
            val grants = defaultRoomPluginGrants(descriptor)
            descriptor.id to RoomPluginAuthorization(consume = entryPreset.defaultConsume(descriptor.id, grants.consume), provide = grants.provide)
        },
        policySelection = policySelection, connectionAdmissionSelection = connectionAdmissionSelection,
        builtinComponents = builtinComponents, supportedTypes = supportedTypes,
        connectionAdmissionSupported = connectionAdmissionSupported,
        nativeLobbyGateSupported = nativeLobbyGateSupported,
    )
    return RoomSpecConfiguration.resolvePlacement(roomSpecInput, catalog, defaults) { values, usesDefault ->
        entryPreset.apply(values, usesDefault, roomDescriptors.any { it.id == ENTRY_FLOW_PLUGIN })
    }
}
