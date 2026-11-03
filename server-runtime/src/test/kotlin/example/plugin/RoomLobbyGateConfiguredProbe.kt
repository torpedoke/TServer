package example.plugin

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.policy.GateDecision
import tserver.api.policy.LobbyActionGatePolicy
import java.nio.file.Files

/** Packaged into its own JAR: only public API and JDK are referenced by the loaded class. */
class RoomLobbyGateConfiguredProbe : Plugin {
    override fun onEnable(context: PluginContext) {
        Files.writeString(context.dataDirectory.resolve("entered-enable.txt"), "1")
        context.policies.registerLobbyActionGate("guard", LobbyActionGatePolicy { GateDecision.Allow })
        Files.writeString(context.dataDirectory.resolve("registered-gate.txt"), "1")
    }
}
