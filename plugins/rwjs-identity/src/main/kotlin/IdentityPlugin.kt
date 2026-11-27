package tserver.plugins.extraction.identity

import tserver.api.HostCapability
import tserver.api.Plugin
import tserver.api.PluginContext
import tserver.api.Registration
import tserver.plugins.extraction.contracts.IdentityContract

class IdentityPlugin : Plugin {
    private var service: RoomIdentityService? = null
    private var registration: Registration? = null
    private var runtime: IdentityRuntime? = null

    override fun onEnable(context: PluginContext) {
        check(service == null) { "Identity already enabled" }
        val required = setOf(HostCapability.SERVICES, HostCapability.COMMANDS, HostCapability.MESSAGES,
            HostCapability.ROOM_VIEW, HostCapability.IO, HostCapability.SCHEDULER)
        check(required.all(context::supports)) { "RWJS identity requires $required" }
        val captured = context.io.targets.currentRoom() as? tserver.api.io.CallbackTargetResult.Captured
            ?: error("RWJS identity requires a current room callback target")
        val created = RoomIdentityService(
            describe = { runtime?.description() ?: IdentityContract.description(false, "NOT_READY") },
            resolve = { connection -> runtime?.resolve(connection) ?: IdentityContract.unavailable() },
        )
        val started: IdentityRuntime
        try {
            val published = context.services.publish(IdentityContract.ROOM_IDENTITY, created)
            registration = published; service = created
            started = IdentityRuntime(context, captured.target)
            runtime = started
            started.start()
        } catch (failure: Exception) {
            registration?.close(); registration = null
            service?.close(); service = null
            runtime?.close(); runtime = null
            throw failure
        }
        context.logger.info("the-extraction identity: API 29 RWJS proof bridge enabled; awaiting configuration and heartbeat")
    }

    override fun onDisable() {
        runtime?.close(); runtime = null
        registration?.close(); registration = null
        service?.close(); service = null
    }
}
