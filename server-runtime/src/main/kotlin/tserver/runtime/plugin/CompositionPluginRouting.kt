package tserver.runtime.plugin

import tserver.room.StandardRoomCapabilities

fun PluginDescriptor.requiresCompositionHost(): Boolean =
    contributesRoomComponents || requiredRoomCapabilities.isNotEmpty()

fun defaultRoomPluginGrants(descriptor: PluginDescriptor): RoomPluginGrants = RoomPluginGrants(
    consume = (descriptor.requiredRoomCapabilities + descriptor.optionalRoomCapabilities).intersect(setOf(
        StandardRoomCapabilities.AUTHORITATIVE_GAME, StandardRoomCapabilities.ROSTER,
        StandardRoomCapabilities.CONNECTION, StandardRoomCapabilities.QUESTION,
    )),
)
