package tserver.runtime.plugin

import tserver.room.ClusterId
import tserver.room.ServerId
import tserver.room.ServerRef
import tserver.room.RoomResult
import tserver.room.StandardRoomTypes
import tserver.runtime.command.SessionCommands
import tserver.runtime.notification.SessionNotifications
import tserver.runtime.room.RoomCompositionBuilder
import java.nio.file.Files
import java.nio.file.Path

/** Compatibility entry only. All ROOM plugin loading, invocation and cleanup belong to one engine. */
class PluginHost(
    private val directory: Path,
    private val commands: SessionCommands,
    private val disabled: Set<String> = emptySet(),
    private val notifications: SessionNotifications? = null,
    private val catalog: PluginCatalog? = null,
    private val requiredPlugins: Set<String> = emptySet(),
    private val nativeServices: tserver.runtime.io.PluginNativeServices? = null,
    private val returnAnnouncementsChanged: (Boolean) -> Unit = {},
    private val policyRuntime: tserver.runtime.policy.RoomPolicyRuntime? = null,
    private val connectionAdmission: tserver.runtime.room.ConnectionAdmissionRuntime? = null,
) : AutoCloseable {
    private var engine: RoomCompositionPluginHost? = null
    private var started = false

    fun enabledPluginIds(): Set<String> = engine?.enabledPluginIds().orEmpty()

    fun start() {
        check(!started) { "插件宿主已经启动" }
        started = true
        Files.createDirectories(directory)
        val shared = catalog ?: PluginCatalog.scan(directory, disabled)
        val delegate = RoomCompositionPluginHost(
            directory, shared, RoomCompositionBuilder(),
            // Legacy callers receive an ordinary ROOM assembly with the same lifecycle engine.
            ServerRef(ClusterId("local"), ServerId("session-compatibility")), StandardRoomTypes.ROOM,
            grants = shared.forLifecycle(PluginLifecycle.ROOM).associate { it.id to defaultRoomPluginGrants(it) },
            requiredPlugins = requiredPlugins,
            pluginFilter = { it.id !in disabled }, nativeServices = nativeServices,
            policyRuntime = policyRuntime, connectionAdmission = connectionAdmission,
            sessionServices = { RoomPluginSessionServices(commands, notifications, returnAnnouncementsChanged) },
            availableHostCapabilities = roomPluginHostCapabilities(true, notifications != null, nativeServices != null,
                policyRuntime != null, connectionAdmission?.supported == true),
        )
        engine = delegate // Retain before startup, including failed or draining rollback.
        check(delegate.open() is RoomResult.Value) { "Room plugin startup failed: " + delegate.lastFailure }
    }

    override fun close() { engine?.close() }
}
