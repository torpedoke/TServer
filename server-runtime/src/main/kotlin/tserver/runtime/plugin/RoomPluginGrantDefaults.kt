package tserver.runtime.plugin

import tserver.room.StandardRoomCapabilities

fun defaultRoomPluginGrants(descriptor: PluginDescriptor): RoomPluginGrants = RoomPluginGrants(
    consume = (descriptor.requiredRoomCapabilities + descriptor.optionalRoomCapabilities).intersect(setOf(
        StandardRoomCapabilities.AUTHORITATIVE_GAME, StandardRoomCapabilities.ROSTER,
        StandardRoomCapabilities.CONNECTION, StandardRoomCapabilities.QUESTION,
    )),
)
