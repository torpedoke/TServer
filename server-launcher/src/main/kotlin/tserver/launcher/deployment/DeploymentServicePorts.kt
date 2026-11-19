package tserver.launcher.deployment

import tserver.room.RoomRole
import tserver.launcher.modsync.ModSyncConfiguration

/** Conservative numeric port planning: worker HTTP may not overlap any game/control listener. */
internal fun deploymentModSyncPorts(rooms: List<DeployedRoom>, controlPort: Int): Map<String, Int> {
    val single = rooms.singleOrNull()?.takeIf { it.max == 1 && it.backend == "OFFICIAL" && it.role == RoomRole.GAME }
    val gamePorts = rooms.flatMap { r -> (0 until r.max).map { r.port + it } }.toSet()
    val result = linkedMapOf<String, Int>()
    rooms.forEach { r ->
        require(r.modSyncPort == null || r.modSyncPort in 0..65535) { "Invalid modSyncPort for ${r.id}" }
        require(r.modSyncPort == null || r.modSyncPort == 0 || r.backend == "OFFICIAL" && r.role == RoomRole.GAME) {
            "ModSync requires an OFFICIAL GAME room: ${r.id}"
        }
        val base = r.modSyncPort ?: if (r === single) ModSyncConfiguration.defaultPort(r.port) else 0
        if (base != 0) repeat(r.max) { slot ->
            val port = base + slot
            require(port in 1..65535 && port !in gamePorts && port != controlPort && port !in result.values) {
                "ModSync port conflict for ${r.id}-$slot: $port (game/control/HTTP)"
            }
            result["${r.id}-$slot"] = port
        }
    }
    return result
}
