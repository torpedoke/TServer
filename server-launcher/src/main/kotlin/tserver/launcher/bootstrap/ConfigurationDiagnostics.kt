package tserver.launcher.bootstrap

import java.util.Properties

/** Only names are reported: values might contain secrets. RoomSpec validates its own delegated keys. */
internal fun unknownServerConfigurationKeys(properties: Properties): List<String> {
    val known = setOf(
        "content.prepared_spec",
        "debug.allow_room_controller",
        "gameplay.server_only_actions",
        "gameplay.spawn_units",
        "gameplay.spawn_whitelist_enabled",
        "gameplay.unit_actions",
        "maps.official_enabled",
        "mods.enabled",
        "mods.sync.advertise_host",
        "mods.sync.bind",
        "mods.sync.connect_port",
        "mods.sync.enabled",
        "mods.sync.http.enabled",
        "mods.sync.max_mod_bytes",
        "mods.sync.max_total_bytes",
        "mods.sync.port",
        "mods.sync.public_list",
        "mods.sync.room_name",
        "mods.sync.server_id",
        "plugins.disabled",
        "plugins.required",
        "room.allow_controller_return",
        "room.auto_open",
        "room.end.mode",
        "room.host_policy",
        "room.return.delay_seconds",
        "room.return.empty_grace_seconds",
        "room.return.result_policy",
        "server.port",
        "server.capacity",
    )
    return properties.stringPropertyNames().filter {
        it !in known && !it.startsWith("room.spec.") && !it.startsWith("room.policies.") && !it.startsWith("room.policy.")
    }.sorted()
}
