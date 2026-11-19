package tserver.launcher.deployment

import tserver.launcher.bootstrap.ServerConfiguration

/** Deployment owns worker listeners; ordinary file configuration remains the source of other options. */
internal fun workerConfiguration(loaded: ServerConfiguration, environment: Map<String, String>): ServerConfiguration {
    val rawPort = environment["TSERVER_ROOM_PORT"] ?: return loaded
    val port = rawPort.toIntOrNull()?.takeIf { it in 1..65535 } ?: error("Invalid TSERVER_ROOM_PORT")
    val syncPort = environment["TSERVER_ROOM_MOD_SYNC_PORT"]?.toIntOrNull()
    require(environment["TSERVER_ROOM_MOD_SYNC_PORT"] == null || syncPort != null && syncPort in 0..65535) { "Invalid TSERVER_ROOM_MOD_SYNC_PORT" }
    val sync = loaded.modSync.copy(
        // The game-port Direct service needs no dedicated deployment port.
        enabled = loaded.modSync.enabled,
        httpEnabled = loaded.modSync.httpEnabled && syncPort != null && syncPort != 0,
        port = syncPort?.takeIf { it > 0 } ?: loaded.modSync.port,
        advertiseHost = loaded.modSync.advertiseHost.ifEmpty { environment["TSERVER_ROOM_PUBLIC_HOST"].orEmpty() },
        serverId = loaded.modSync.serverId.ifEmpty { environment["TSERVER_ROOM_SYNC_ID"].orEmpty() },
    )
    val isEntry = environment["TSERVER_ROOM_WORKER"]?.let { raw ->
        com.google.gson.JsonParser.parseString(raw).asJsonObject.get("role")?.asString == "ENTRY"
    } == true
    return loaded.copy(listenPort = port, autoOpen = true, modSync = sync,
        hostPolicy = if (isEntry) tserver.runtime.RoomHostPolicyMode.NONE else loaded.hostPolicy)
}

internal fun effectiveConfiguration(configuration: ServerConfiguration, root: java.nio.file.Path?, capacity: Int?): String =
    "[EffectiveConfiguration] source=" + (root?.resolve("config/server.properties")?.toAbsolutePath() ?: "defaults") +
        " gamePort=" + configuration.listenPort + " autoOpen=" + configuration.autoOpen +
        " configuredCapacity=" + (capacity ?: "engine-default") +
        " hostPolicy=" + configuration.hostPolicy + " controllerReturn=" + configuration.allowControllerReturn +
        " modSync=" + configuration.modSync.enabled + " modSyncHttp=" + configuration.modSync.httpEnabled +
        " modSyncPort=" + configuration.modSync.port +
        " modSyncHost=" + configuration.modSync.advertiseHost + " enabledMods=" + configuration.enabledMods.sorted().joinToString(",") +
        " disabledPlugins=" + configuration.disabledPlugins.sorted().joinToString(",")
