package tserver.api

/** Development baseline: hosts load only plugins rebuilt for this exact public API generation. */
object PluginApiLevel {
    const val CURRENT: Int = 21
    const val MINIMUM: Int = CURRENT
}

/** Stable host capability identifiers describe optional host integration, not authorization. */
enum class HostCapability(val id: String) {
    ROOM_CONTEXT("core.room.context"),
    APPLICATION_CONTEXT("core.application.context"),
    ROOM_CAPABILITIES("core.room.capabilities"),
    ROOM_VIEW("core.room.view"),
    ROOM_AUTOMATION("core.room.automation"),
    POLICIES("core.room.policies"),
    AUTOMATIC_END_PROTECTION("core.room.automatic-end-protection"),
    COMMANDS("core.commands"),
    MESSAGES("core.messages"),
    EVENTS("core.events"),
    RESOURCES("core.resources"),
    ANNOUNCEMENTS("core.announcements"),
    IO("core.io"),
    STORAGE("core.storage"),
    SCHEDULER("core.scheduler"),
    TASKS("core.tasks"),
    GAMEPLAY("core.gameplay"),
    UNIT_OPERATIONS("core.gameplay.unit-operations"),
    WEB("core.web"),
    SERVER("core.server"),
    SERVICES("core.services"),
    AUTOMATIC_END_INTENTS("core.room.automatic-end-intents"),
    CONNECTION_ADMISSION("core.room.connection-admission"),
    PRESENTATION("core.room.presentation"),
}

class UnsupportedCapabilityException(val capability: HostCapability) :
    UnsupportedOperationException("Host capability is unsupported: ${capability.id}") {
    val capabilityId: String get() = capability.id
}
