package tserver.runtime.plugin

import tserver.runtime.command.SessionCommands
import tserver.runtime.notification.SessionNotifications

/** Borrowed after component startup; the room remains the owner of the session services. */
class RoomPluginSessionServices(
    val commands: SessionCommands,
    val notifications: SessionNotifications? = null,
    val returnAnnouncementsChanged: (Boolean) -> Unit = {},
)
