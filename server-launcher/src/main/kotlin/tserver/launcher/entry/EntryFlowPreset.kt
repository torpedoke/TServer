package tserver.launcher.entry

import tserver.room.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties

/** Release composition and compatibility with the original deployment.json keys. */
internal const val ENTRY_FLOW_PLUGIN = "tserver-entry-flow"
internal val ENTRY_FLOW_COMPONENT = RoomComponentId("$ENTRY_FLOW_PLUGIN.flow")
internal enum class LegacyEntryStrategy { AUTO_REDIRECT, ANSWER_THEN_RECHECK }

internal enum class EntryFlowPlacement {
    ORDINARY, AUTHENTICATED, OTHER;

    fun defaultConsume(owner: String, grants: Set<RoomCapabilityId>): Set<RoomCapabilityId> =
        if (this == ORDINARY && owner == ENTRY_FLOW_PLUGIN) grants + StandardRoomCapabilities.ENTRY_ROUTING else grants

    /** Collections have already been normalized, including pinned recommendations and explicit empty lists. */
    fun apply(values: MutableMap<String, String>, usesDefault: (String) -> Boolean, installed: Boolean) {
        fun ids(key: String) = values[key].orEmpty().split(',').filter(String::isNotEmpty).toMutableSet()
        fun save(key: String, ids: Set<String>) { values[key] = ids.sorted().joinToString(",") }
        val flow = ENTRY_FLOW_COMPONENT.value
        val legacy = StandardRoomComponents.ENTRY_FLOW.value
        val components = ids("components")
        val excluded = ids("excluded_defaults")
        val enabled = ids("plugins.enabled")
        if (this != OTHER) {
            if (components.remove(legacy)) components.add(flow)
            // The former core ID remains valid even in a listener-only installation.
            val excludedFlow = flow in excluded || legacy in excluded
            require(!excludedFlow || flow !in components) { "A selected entry flow cannot also be excluded" }
            excluded.remove(legacy)
            excluded.remove(flow) // A deployment preset is resolved here, before room-type defaults are applied.
            if (this == ORDINARY && usesDefault("components") && installed && !excludedFlow &&
                ENTRY_FLOW_PLUGIN in enabled && ENTRY_FLOW_PLUGIN !in ids("plugins.disabled")) components.add(flow)
            if (this == ORDINARY && flow in components) components.add(StandardRoomComponents.ENTRY_SERVICES.value)
            require(this != AUTHENTICATED || flow !in components) {
                "Authenticated entry requires a selected credential provider and authenticated routing"
            }
            save("components", components)
            save("excluded_defaults", excluded)
        }
        if (flow !in components) {
            if (usesDefault("plugins.enabled")) {
                enabled.remove(ENTRY_FLOW_PLUGIN)
                save("plugins.enabled", enabled)
            }
            val key = "grants.$ENTRY_FLOW_PLUGIN.consume"
            if (key in values && usesDefault(key)) {
                val consume = ids(key)
                val routing = StandardRoomCapabilities.ENTRY_ROUTING
                consume.remove("${routing.value}@${routing.version}")
                save(key, consume)
            }
        }
    }
}

/** Publish only generated fallback values. Plugin-owned entry-flow.properties takes precedence. */
internal fun writeEntryFlowDeploymentDefaults(pluginRoot: Path, routePool: String?, strategy: LegacyEntryStrategy) {
    val directory = Files.createDirectories(pluginRoot.resolve(ENTRY_FLOW_PLUGIN))
    val target = directory.resolve("deployment-defaults.properties")
    val temp = Files.createTempFile(directory, ".deployment-defaults-", ".tmp")
    try {
        val properties = Properties().apply {
            if (routePool != null) setProperty("routePool", routePool)
            setProperty("entryStrategy", strategy.name)
        }
        Files.newBufferedWriter(temp, Charsets.UTF_8).use { properties.store(it, null) }
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(temp)
    }
}
