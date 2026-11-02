package tserver.runtime.plugin

import tserver.api.*
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.PluginUnitOperations
import tserver.api.room.PluginRoomView
import tserver.runtime.gameplay.PluginUnitAvailabilityAdapter
import tserver.runtime.io.PluginIoRuntime
import tserver.runtime.notification.ReturnAnnouncementRegistry
import tserver.runtime.notification.SessionNotifications
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger

/** Session adapters have no loading lifecycle; they belong to the engine's existing plugin lease. */
internal class RoomPluginSessionContext(
    private val directory: Path,
    private val descriptor: PluginDescriptor,
    private val session: RoomPluginSessionServices,
    private val announcements: ReturnAnnouncementRegistry,
    private val ioOwner: PluginIoRuntime.Owner?,
    private val checkActive: () -> Unit,
    private val active: () -> Boolean,
) : AutoCloseable {
    private var pluginServices: SessionNotifications.PluginServices? = null
    private var automationResource: AutoCloseable? = null

    fun create(): PluginContext {
        pluginServices = session.notifications?.pluginServices(descriptor.id, descriptor.messageAccess, active)
        val automation = session.commands.pluginRoomAutomation(descriptor.id, active)
        automationResource = automation as AutoCloseable
        val services = pluginServices
        val gameplay = session.commands.pluginGameplay(descriptor.id, active)
        val unitOperations = PluginUnitAvailabilityAdapter(gameplay, gameplay as PluginUnitOperations, ioOwner)
        return object : PluginContext {
            override val dataDirectory: Path = directory.resolve(descriptor.id).also { Files.createDirectories(it) }
            override val logger: Logger = Logger.getLogger("tserver.plugin.${descriptor.id}")
            override val commands: PluginCommands = session.commands.pluginCommands(descriptor.id, active)
            override val messages: PluginMessages get() = services?.messages ?: PluginMessages.Unsupported
            override val events: PluginEvents get() = services?.events ?: PluginEvents.Unsupported
            override val roomView: PluginRoomView get() = services?.roomView ?: PluginRoomView.Unsupported
            override val roomAutomation: PluginRoomAutomation = automation
            override val gameplay: PluginGameplay = gameplay
            override val unitOperations: PluginUnitOperations = unitOperations
            override val announcements: PluginAnnouncements = if (session.notifications != null && descriptor.messageAccess.broadcast) {
                PluginAnnouncements {
                    checkActive()
                    this@RoomPluginSessionContext.announcements.claim()
                }
            } else PluginAnnouncements.Unsupported
        }
    }

    override fun close() {
        var failure: Throwable? = null
        try { automationResource?.close(); automationResource = null } catch (error: Throwable) { failure = error }
        try { pluginServices?.close(); pluginServices = null } catch (error: Throwable) {
            val previous = failure
            if (previous == null) failure = error
            else if (isFatalPluginError(pluginFailureCause(error)) && !isFatalPluginError(pluginFailureCause(previous))) {
                error.addSuppressed(previous); failure = error
            } else if (error !== previous) previous.addSuppressed(error)
        }
        failure?.let { throw it }
    }
}

/** A registration refused by a scope has not transferred ownership and must be rolled back. */
internal fun ownRegistration(scope: RoomPluginResourceScope, resource: AutoCloseable): Registration = try {
    scope.own(resource)
} catch (error: Throwable) {
    try { resource.close() } catch (cleanup: Throwable) {
        val cause = pluginFailureCause(cleanup)
        if (isFatalPluginError(cause) && !isFatalPluginError(pluginFailureCause(error))) {
            if (cause !== error) cause.addSuppressed(error)
            throw cause
        }
        if (cleanup !== error) error.addSuppressed(cleanup)
    }
    throw error
}
