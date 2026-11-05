package tserver.launcher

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
            descriptor.id to RoomPluginAuthorization(consume = grants.consume, provide = grants.provide)
        },
        policySelection = policySelection, connectionAdmissionSelection = connectionAdmissionSelection,
        builtinComponents = builtinComponents, supportedTypes = supportedTypes,
        connectionAdmissionSupported = connectionAdmissionSupported,
    )
    return RoomSpecConfiguration.resolve(roomSpecInput, catalog, defaults)
}
