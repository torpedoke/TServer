package tserver.plugins.extraction.listing

import tserver.api.HostCapability
import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.io.CallbackTargetResult

/**
 * Independent room plugin that keeps the platform's 24-hour room list entry alive. It publishes no PluginService,
 * registers no command, sends no room message and writes no file, so neither identity readiness nor match gating
 * can depend on it.
 */
class ListingPlugin : Plugin {
    private var runtime: ListingRuntime? = null

    override fun onEnable(context: PluginContext) {
        check(runtime == null) { "Listing already enabled" }
        val required = setOf(HostCapability.IO, HostCapability.SCHEDULER, HostCapability.ROOM_VIEW)
        check(required.all(context::supports)) { "RWJS room listing requires $required" }
        val captured = context.io.targets.currentRoom() as? CallbackTargetResult.Captured
            ?: error("RWJS room listing requires a current room callback target")
        val started = ListingRuntime(context, captured.target)
        try {
            runtime = started
            started.start()
        } catch (failure: Exception) {
            runtime = null
            started.close()
            throw failure
        }
        context.logger.info("the-extraction listing: room-list reporter enabled; lease requires a successful heartbeat")
    }

    override fun onDisable() {
        runtime?.close(); runtime = null
    }
}
