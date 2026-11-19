package tserver.plugins.entryflow

import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.io.CallbackTargetResult
import tserver.api.io.IoSubmission
import tserver.api.room.PluginRoomComponentRegistrar
import tserver.api.room.RoomComponentContributor

class EntryFlowPlugin : Plugin, RoomComponentContributor {
    private var flow: EntryFlowComponent? = null

    override fun registerRoomComponents(registrar: PluginRoomComponentRegistrar) {
        registrar.register(EntryFlowComponent.DEFINITION) {
            EntryFlowComponent().also { flow = it }
        }
    }

    override fun onEnable(context: PluginContext) {
        val component = flow ?: return
        val directory = context.dataDirectory
        val io = context.io
        val captured = io.targets.currentRoom()
        check(captured is CallbackTargetResult.Captured) { "Entry flow requires a room-scoped IO target" }
        val submitted = io.submit(sink = captured.target.sink(component::configurationLoaded)) {
            EntryFlowConfig.readFiles(directory)
        }
        check(submitted is IoSubmission.Accepted) { "Entry flow configuration read was rejected" }
    }
}
