package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.room.RoomCapabilityLookup
import tserver.api.room.StandardRoomCapabilityContracts

class CompositionProbePlugin : Plugin {
    override fun onEnable(context: PluginContext) {
        val file = context.dataDirectory.resolve("enabled.txt")
        check(!java.nio.file.Files.exists(file)) { "Plugin enabled twice" }
        java.nio.file.Files.writeString(file, "enabled")
        if (context.dataDirectory.fileName.toString() == "composed") {
            check(context.roomCapabilities.find(StandardRoomCapabilityContracts.AUTHORITATIVE_GAME) is RoomCapabilityLookup.Available)
        }
    }
}
