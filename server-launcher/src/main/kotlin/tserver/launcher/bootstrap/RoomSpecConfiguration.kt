package tserver.launcher.bootstrap

import tserver.api.policy.ConnectionAdmissionSelection
import tserver.api.policy.PolicyId
import tserver.api.policy.PolicySelection
import tserver.api.presentation.*
import tserver.room.*
import tserver.runtime.plugin.PluginCatalog
import tserver.runtime.plugin.PluginLifecycle
import tserver.runtime.plugin.roomConfigurationDigest
import tserver.runtime.room.*
import java.util.Collections
import java.util.Properties

/** Immutable parsed input; retains inheritance, explicit built-in and explicit empty-list intent. */
class RoomSpecInput internal constructor(values: Map<String, RoomSpecValue<String>>, legacyRequired: Set<String> = emptySet()) {
    val legacyRequired: Set<String> = Collections.unmodifiableSet(LinkedHashSet(legacyRequired))
    val values: Map<String, RoomSpecValue<String>> = Collections.unmodifiableMap(LinkedHashMap(values))
    companion object { val EMPTY = RoomSpecInput(emptyMap()) }
}

/**
 * Local schema 1. Prefix room.spec.; collections replace, never append. "@inherit" is absence and
 * "@default" resets to the built-in value. Literal inherit/default remain IDs or exact versions.
 * Legacy plugin lists discard empty items and duplicates; legacy empty single policies mean built-in.
 * New single policies require owner:name or @default; empty lists are explicit empty.
 * Imports are owner:name@version#sha256, never automatic.
 * Only composition/resource/admission limits are supported; other budget keys fail (future F1).
 */
object RoomSpecConfiguration {
    private val singleDomains = setOf(RoomSpecPolicyDomain.CONTROLLER, RoomSpecPolicyDomain.AUTOMATIC_END)
    private val basicKeys = setOf("id", "schema", "desired_revision", "type", "components", "include_defaults",
        "excluded_defaults", "plugins.enabled", "plugins.disabled", "plugins.required", "recommendations.import",
        "writers.teams", "writers.settings", "writers.members", "writers.moderation")
    private val budgetKeys = setOf("max_components", "max_components_per_plugin", "max_resources_per_plugin",
        "connection_max_pending", "connection_max_requests_per_step")
    private val ownerKey = Regex("grants\\.([a-z][a-z0-9_-]{0,63})\\.(consume|provide|policy_domains|presentation_slots|budget\\.max_components|budget\\.max_resources)")
    private val versionKey = Regex("plugins\\.versions\\.([a-z][a-z0-9_-]{0,63})")
    private val pluginId = Regex("[a-z][a-z0-9_-]{0,63}")

    fun parse(properties: Properties): RoomSpecInput {
        val result = linkedMapOf<String, RoomSpecValue<String>>()
        val legacyRequired = legacyPluginIds(properties.getProperty("plugins.required", ""), "plugins.required")
        fun add(key: String, raw: String, newSchema: Boolean) {
            val value = raw.trim()
            val state = when {
                newSchema && value == "@inherit" -> RoomSpecValue.Inherit
                newSchema && value == "@default" -> RoomSpecValue.Builtin
                !newSchema && key == "plugins.disabled" -> RoomSpecValue.Explicit(join(legacyPluginIds(value, key)))
                !newSchema && value.isEmpty() && singleDomains.any { key == "policies.${it.key}" } -> RoomSpecValue.Builtin
                else -> RoomSpecValue.Explicit(normalize(key, value))
            }
            require(key !in result || result[key] == state) { "Conflicting legacy and room.spec values for $key" }
            result[key] = state
        }
        for (rawKey in properties.stringPropertyNames().sorted()) {
            val key = when {
                rawKey.startsWith("room.spec.") -> rawKey.removePrefix("room.spec.").also { require(known(it)) { "Unknown or unsupported room.spec key: $rawKey" } }
                rawKey == "plugins.disabled" -> "plugins.disabled"
                rawKey == "plugins.required" -> continue
                rawKey.startsWith("room.policies.") || rawKey.startsWith("room.policy.") -> {
                    val suffix = rawKey.substringAfter(if (rawKey.startsWith("room.policies.")) "room.policies." else "room.policy.")
                    require(RoomSpecPolicyDomain.entries.any { it.key == suffix }) { "Unknown room policy key: $rawKey" }
                    "policies.$suffix"
                }
                else -> continue // Unrelated server configuration belongs to its existing parser.
            }
            // A new schema key explicitly supersedes its legacy alias in the same input.
            if (!rawKey.startsWith("room.spec.") && properties.containsKey("room.spec.$key")) continue
            add(key, properties.getProperty(rawKey), rawKey.startsWith("room.spec."))
        }
        return RoomSpecInput(result, legacyRequired)
    }

    fun resolve(
        properties: Properties,
        catalog: PluginCatalog,
        defaults: RoomSpecDefaults = RoomSpecDefaults(),
        serverDefaults: Properties = Properties(),
        template: Properties = Properties(),
    ): ResolvedRoomSpec = resolve(parse(properties), catalog, defaults, parse(serverDefaults), parse(template))

    fun resolve(
        input: RoomSpecInput,
        catalog: PluginCatalog,
        defaults: RoomSpecDefaults = RoomSpecDefaults(),
        serverDefaults: RoomSpecInput = RoomSpecInput.EMPTY,
        template: RoomSpecInput = RoomSpecInput.EMPTY,
    ): ResolvedRoomSpec = resolvePlacement(input, catalog, defaults, serverDefaults, template)

    internal fun resolvePlacement(
        input: RoomSpecInput,
        catalog: PluginCatalog,
        defaults: RoomSpecDefaults,
        serverDefaults: RoomSpecInput = RoomSpecInput.EMPTY,
        template: RoomSpecInput = RoomSpecInput.EMPTY,
        applyPlacementDefaults: (MutableMap<String, String>, (String) -> Boolean) -> Unit = { _, _ -> },
    ): ResolvedRoomSpec {
        val available = catalog.forLifecycle(PluginLifecycle.ROOM).associateBy { it.id }
        val allPlugins = catalog.descriptors.associateBy { it.id }
        val applicationPlugins = catalog.forLifecycle(PluginLifecycle.APPLICATION).map { it.id }.toSet()
        val globalRequired = defaults.requiredPlugins + serverDefaults.legacyRequired + template.legacyRequired + input.legacyRequired
        require(globalRequired.all { it in allPlugins }) { "Unknown required plugin: ${globalRequired - allPlugins.keys}" }
        val legacyRoomRequired = globalRequired - applicationPlugins
        val builtin = linkedMapOf(
            "id" to defaults.specId, "schema" to defaults.schema.toString(), "desired_revision" to defaults.desiredRevision.toString(),
            "type" to defaults.roomType.value, "components" to join(defaults.components.map { it.value }),
            "include_defaults" to defaults.includeDefaults.toString(), "excluded_defaults" to join(defaults.excludedDefaults.map { it.value }),
            "plugins.enabled" to join(defaults.enabledPlugins ?: available.keys), "plugins.disabled" to join(defaults.disabledPlugins),
            "plugins.required" to join(legacyRoomRequired), "recommendations.import" to "",
            "writers.teams" to (defaults.lobbyWriters.teams ?: "none"),
            "writers.settings" to (defaults.lobbyWriters.settings ?: "none"),
            "writers.members" to (defaults.lobbyWriters.members ?: "none"),
            "writers.moderation" to (defaults.lobbyWriters.moderation ?: "none"),
            "policies.controller" to (defaults.policySelection.controller?.toString() ?: "default"),
            "policies.automatic_end" to (defaults.policySelection.automaticEnd?.toString() ?: "default"),
            "policies.start_gates" to join(defaults.policySelection.startGates.map { it.toString() }),
            "policies.admission_gates" to join(defaults.policySelection.admissionGates.map { it.toString() }),
            "policies.connection_admission" to join(defaults.connectionAdmissionSelection.policies.map { it.toString() }),
            "policies.lobby_action_gates" to join(defaults.lobbyActionGates.map { it.toString() }),
        )
        PresentationSlot.entries.forEach { builtin["presentations.${it.key}"] = defaults.presentationSelection.selected(it)?.toString() ?: "default" }
        putBudgets(builtin, defaults.limits)
        for (owner in available.keys + defaults.authorizations.keys) {
            putAuthorization(builtin, owner, defaults.authorizations[owner] ?: defaults.defaultAuthorization)
        }
        val reset = LinkedHashMap(builtin).apply {
            listOf("teams", "settings", "members", "moderation").forEach { put("writers.$it", "none") }
            PresentationSlot.entries.forEach { put("presentations.${it.key}", "default") }
            singleDomains.forEach { put("policies.${it.key}", "default") }
            RoomSpecPolicyDomain.entries.filter { it !in singleDomains }.forEach { put("policies.${it.key}", "") }
        }
        val layers = listOf(serverDefaults to RoomSpecSource(RoomSpecSourceKind.SERVER, "server"),
            template to RoomSpecSource(RoomSpecSourceKind.TEMPLATE, "template"),
            input to RoomSpecSource(RoomSpecSourceKind.SPEC, defaults.specId))
        val configuredOwners = layers.flatMap { (layer, _) -> layer.values.keys.mapNotNull { ownerKey.matchEntire(it)?.groupValues?.get(1) } }.toSet()
        val values = LinkedHashMap(builtin)
        val sources = builtin.keys.associateWith { listOf(RoomSpecSource(RoomSpecSourceKind.BUILTIN, "builtin")) }.toMutableMap()
        fun apply(layer: RoomSpecInput, source: RoomSpecSource, keys: Set<String>? = null) {
            for ((key, state) in layer.values) {
                if (keys != null && key !in keys) continue
                when (state) {
                    RoomSpecValue.Inherit -> continue
                    RoomSpecValue.Builtin -> if (key in reset) values[key] = reset.getValue(key) else values.remove(key)
                    is RoomSpecValue.Explicit -> values[key] = state.value
                }
                sources[key] = listOf(source)
            }
        }
        // Only an explicit final import list is consulted; recommendations cannot import each other.
        layers.forEach { (layer, source) -> apply(layer, source, setOf("recommendations.import")) }
        val imports = tokens(values.getValue("recommendations.import")).map { raw ->
            val match = Regex("([a-z][a-z0-9_-]{0,63}):([a-z][a-z0-9_-]{0,63})@([^#,@\\s]+)#([a-fA-F0-9]{64})").matchEntire(raw)
                ?: throw IllegalArgumentException("Recommendation import requires owner:name@version#sha256: $raw")
            val (owner, name, version, digest) = match.destructured
            val descriptor = available[owner] ?: throw IllegalArgumentException("Unknown recommendation owner: $owner")
            require(descriptor.version == version) { "Recommendation version changed: $owner" }
            val recommendation = descriptor.roomSpecMetadata.recommendations[name]
                ?: throw IllegalArgumentException("Unknown recommendation: $owner:$name")
            require(recommendation.digest == digest.lowercase()) { "Recommendation digest changed: $owner:$name" }
            RoomRecommendationImport(owner, name, version, digest.lowercase()) to recommendation
        }
        require(imports.map { it.first.owner to it.first.name }.distinct().size == imports.size) { "Duplicate recommendation imports" }
        val recommendations = linkedMapOf<String, MutableList<Pair<String, RoomSpecSource>>>()
        imports.forEach { (imported, recommendation) -> recommendation.fields.forEach { (field, value) ->
            recommendations.getOrPut(field) { mutableListOf() } += value to RoomSpecSource(RoomSpecSourceKind.RECOMMENDATION,
                "${imported.owner}:${imported.name}@${imported.version}#${imported.digest}")
        } }
        for ((field, entries) in recommendations) {
            val overridden = layers.any { (layer, _) -> layer.values[field]?.let { it != RoomSpecValue.Inherit } == true }
            require(overridden || entries.map { it.first }.distinct().size <= 1) { "Conflicting imported recommendations for $field; explicitly override it" }
            if (!overridden) {
                values[field] = entries.first().first
                sources[field] = entries.map { it.second }.distinct()
            }
        }
        layers.forEach { (layer, source) -> apply(layer, source) }
        applyPlacementDefaults(values) { key ->
            val last = layers.asReversed().firstNotNullOfOrNull { (layer, _) ->
                layer.values[key]?.takeUnless { it == RoomSpecValue.Inherit }
            }
            last == RoomSpecValue.Builtin || last == null && key !in recommendations
        }
        values["recommendations.import"] = join(imports.map { (ref, _) -> "${ref.owner}:${ref.name}@${ref.version}#${ref.digest}" })
        fun value(key: String) = values.getValue(key)
        require(value("id").matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}"))) { "Invalid spec ID" }
        require(value("schema").toIntOrNull() == 1) { "Unsupported RoomSpec schema" }
        val revision = value("desired_revision").toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("Invalid desired revision")
        val type = RoomTypeId(value("type"))
        require(type in defaults.supportedTypes) { "Unsupported room type: $type" }
        val components = tokens(value("components")).map(::RoomComponentId).toSet()
        val excluded = tokens(value("excluded_defaults")).map(::RoomComponentId).toSet()
        require(components.intersect(excluded).isEmpty()) { "A selected component cannot also be excluded" }
        val disabled = tokens(value("plugins.disabled")).toSet()
        // A scanned-out disabled owner may retain dormant grant configuration and its provenance.
        require(configuredOwners.all { it in available || it in disabled }) {
            "Unknown grant owner: ${configuredOwners - available.keys - disabled}"
        }
        val requested = tokens(value("plugins.enabled")).toSet()
        require(requested.all { it in available || it in disabled }) { "Unknown or non-room enabled plugin: ${requested - available.keys - disabled}" }
        val enabled = requested - disabled
        val required = (tokens(value("plugins.required")) + legacyRoomRequired).toMutableSet()
        require(required.all { it in enabled }) { "Required plugin is unknown, disabled, or not enabled: ${required - enabled}" }
        fun componentOwner(id: RoomComponentId): String? {
            if (id in defaults.builtinComponents) return null
            require(!id.value.startsWith("core.")) { "Unknown built-in component: ${id.value}" }
            val owner = id.value.substringBefore('.')
            val descriptor = available[owner] ?: throw IllegalArgumentException("Unknown component owner: ${id.value}")
            require(descriptor.contributesRoomComponents) { "Component owner is not a contributor: $owner" }
            require(!descriptor.roomSpecMetadata.hasComponentDeclaration || id in descriptor.roomSpecMetadata.components) { "Undeclared component: ${id.value}" }
            return owner
        }
        components.forEach { id -> componentOwner(id)?.let { owner ->
            require(owner in enabled) { "Selected component provider is disabled: $owner" }; required += owner
        } }
        excluded.forEach(::componentOwner)
        val requestedBudgets = readBudgets(values)
        // Explicit lower-layer ceilings cannot be enlarged by a template/spec override.
        val budgetCeilings = LinkedHashMap(values)
        for (key in budgetKeys.map { "budgets.$it" }) {
            val explicit = layers.mapNotNull { (layer, _) -> when (val state = layer.values[key]) {
                is RoomSpecValue.Explicit -> state.value.toIntOrNull()
                RoomSpecValue.Builtin -> reset.getValue(key).toInt()
                else -> null
            } }
            if (explicit.isNotEmpty()) budgetCeilings[key] = minOf(integer(values, key), explicit.min()).toString()
        }
        val limits = requestedBudgets.intersect(readBudgets(budgetCeilings)).intersect(defaults.hardBudgetLimits)
        val limitedValues = linkedMapOf<String, String>().also { putBudgets(it, limits) }
        limitedValues.forEach { (key, limited) ->
            if (values[key] != limited) sources[key] = (sources[key].orEmpty() +
                layers.filter { (layer, _) -> layer.values[key]?.let { it != RoomSpecValue.Inherit } == true }.map { it.second } +
                RoomSpecSource(RoomSpecSourceKind.HOST_LIMIT, "host")).distinct()
            values[key] = limited
        }
        val authorizationOwners = values.keys.mapNotNull { ownerKey.matchEntire(it)?.groupValues?.get(1) }.toSet()
        require(authorizationOwners.all { it in available || it in disabled }) {
            "Unknown grant owner: ${authorizationOwners - available.keys - disabled}"
        }
        // Retain disabled grant fields/sources for diagnostics, but issue no grants or budgets to them.
        val authorizations = (authorizationOwners - disabled).associateWith { owner ->
            val prefix = "grants.$owner."
            val requestedAuth = RoomPluginAuthorization(capabilities(values[prefix + "consume"].orEmpty()), capabilities(values[prefix + "provide"].orEmpty()),
                domains(values[prefix + "policy_domains"].orEmpty()),
                RoomPluginBudget(integer(values, prefix + "budget.max_components"), integer(values, prefix + "budget.max_resources")),
                presentationSlots(values[prefix + "presentation_slots"].orEmpty()))
            val ceiling = defaults.hardLimits[owner] ?: defaults.defaultHardLimit
            var effective = if (ceiling == null) requestedAuth else requestedAuth.intersect(ceiling)
            effective = RoomPluginAuthorization(effective.consume, effective.provide, effective.policyDomains,
                effective.budget.intersect(RoomPluginBudget(limits.maxComponentsPerPlugin, limits.maxResourcesPerPlugin)), effective.presentationSlots)
            // Permissions are intersections across explicit configuration layers as well as host caps.
            for ((layer, _) in layers) {
                fun restriction(suffix: String): String? = when (val state = layer.values[prefix + suffix]) {
                    is RoomSpecValue.Explicit -> state.value
                    RoomSpecValue.Builtin -> reset[prefix + suffix].orEmpty()
                    else -> null
                }
                effective = RoomPluginAuthorization(
                    restriction("consume")?.let { effective.consume.intersect(capabilities(it)) } ?: effective.consume,
                    restriction("provide")?.let { effective.provide.intersect(capabilities(it)) } ?: effective.provide,
                    restriction("policy_domains")?.let { effective.policyDomains.intersect(domains(it)) } ?: effective.policyDomains,
                    RoomPluginBudget(minOf(effective.budget.maxComponents, restriction("budget.max_components")?.toInt() ?: Int.MAX_VALUE),
                        minOf(effective.budget.maxResources, restriction("budget.max_resources")?.toInt() ?: Int.MAX_VALUE)),
                    restriction("presentation_slots")?.let { effective.presentationSlots.intersect(presentationSlots(it)) } ?: effective.presentationSlots,
                )
            }
            val descriptor = available.getValue(owner)
            require(effective.provide.isEmpty() || descriptor.contributesRoomComponents) { "Provide grant requires component contributor: $owner" }
            if (owner in enabled) require(effective.consume.containsAll(descriptor.requiredRoomCapabilities)) { "Required capability is not authorized: $owner" }
            val before = LinkedHashMap(values)
            putAuthorization(values, owner, effective)
            values.filterKeys { it.startsWith(prefix) }.forEach { (key, v) ->
                if (before[key] != v) sources[key] = (sources[key].orEmpty() +
                    layers.filter { (layer, _) -> layer.values[key]?.let { it != RoomSpecValue.Inherit } == true }.map { it.second } +
                    RoomSpecSource(RoomSpecSourceKind.HOST_LIMIT, "host")).distinct()
            }
            effective
        }
        values.keys.mapNotNull { versionKey.matchEntire(it)?.let { match -> it to match.groupValues[1] } }.forEach { (key, owner) ->
            require(owner in enabled && available.getValue(owner).version == values[key]) { "Plugin version requirement unavailable: $owner" }
        }
        val selected = RoomSpecPolicyDomain.entries.associateWith { domain ->
            val raw = value("policies.${domain.key}")
            if (domain in singleDomains && raw == "default") emptySet() else tokens(raw).map(::policy).toSet()
        }
        selected.forEach { (domain, ids) ->
            require(ids.size <= if (domain in singleDomains) 1 else 64) { "Too many policy selections: ${domain.key}" }
            ids.forEach { id ->
                require(id.owner in enabled) { "Selected policy provider is unknown or disabled: $id" }
                require(domain in authorizations.getValue(id.owner).policyDomains) { "Policy domain not authorized: $id / $domain" }
                val declared = available.getValue(id.owner).roomSpecMetadata.providers
                require(declared.isEmpty() || id in declared[domain].orEmpty()) { "Undeclared policy provider: $id / $domain" }
            }
        }
        val lobbyActionGates = selected.getValue(RoomSpecPolicyDomain.LOBBY_ACTION_GATE)
        require(defaults.nativeLobbyGateSupported || lobbyActionGates.isEmpty()) {
            "Native lobby action gates are unsupported by this backend (including PROTOCOL)"
        }
        val connection = ConnectionAdmissionSelection(selected.getValue(RoomSpecPolicyDomain.CONNECTION_ADMISSION))
        require(defaults.connectionAdmissionSupported || connection.policies.isEmpty()) { "Connection admission is unsupported by this backend" }
        val presentations = PresentationSlot.entries.associateWith { slot ->
            value("presentations.${slot.key}").takeUnless { it == "default" }?.let(::presentationId)
        }
        presentations.forEach { (slot, id) -> if (id != null) {
            require(id.owner in enabled) { "Selected presentation provider is unknown or disabled: $id" }
            require(slot in authorizations.getValue(id.owner).presentationSlots) { "Presentation slot not authorized: $id / $slot" }
            val declared = available.getValue(id.owner).roomSpecMetadata.presentationProviders
            require(declared.isEmpty() || id in declared[slot].orEmpty()) { "Undeclared presentation provider: $id / $slot" }
        } }
        val presentationSelection = PresentationSelection(presentations[PresentationSlot.WELCOME],
            presentations[PresentationSlot.LIFECYCLE_COUNTDOWN], presentations[PresentationSlot.RETURN_TO_LOBBY])
        val lobbyWriters = RoomWriteSelection(
            teams = value("writers.teams").takeUnless { it == "none" },
            settings = value("writers.settings").takeUnless { it == "none" },
            members = value("writers.members").takeUnless { it == "none" },
            moderation = value("writers.moderation").takeUnless { it == "none" },
        )
        require(lobbyWriters.owners.all { it in enabled && it in available }) {
            "Lobby writer is unknown, disabled, not enabled, or not a ROOM plugin: " +
                (lobbyWriters.owners - enabled.intersect(available.keys)).sorted().joinToString(",")
        }
        val providers = selected.values.flatten().map { it.owner }.toSet() + presentations.values.filterNotNull().map { it.owner } + lobbyWriters.owners
        required += providers
        values["plugins.enabled"] = join(enabled)
        if (requested != enabled) sources["plugins.enabled"] = sources["plugins.enabled"].orEmpty() + sources["plugins.disabled"].orEmpty()
        values["plugins.required"] = join(required)
        if (legacyRoomRequired.isNotEmpty()) sources["plugins.required"] = sources["plugins.required"].orEmpty() +
            RoomSpecSource(RoomSpecSourceKind.SERVER, "legacy.plugins.required")
        if (required != tokens(builtin.getValue("plugins.required")).toSet()) {
            sources["plugins.required"] = sources["plugins.required"].orEmpty() +
                (components.mapNotNull { componentOwner(it) } + providers).distinct().sorted().map { RoomSpecSource(RoomSpecSourceKind.SPEC, "selected-provider:$it") }
        }
        val plugins = enabled.associateWith { owner -> available.getValue(owner).let { ResolvedRoomPlugin(it.id, it.version, it.apiVersion) } }
        plugins.forEach { (owner, plugin) -> values["resolved.plugins.$owner.version"] = plugin.version; values["resolved.plugins.$owner.api"] = plugin.apiVersion.toString() }
        val reports = imports.map { (imported, recommendation) ->
            val applied = recommendation.fields.keys.filter { field -> sources[field].orEmpty().any {
                it.kind == RoomSpecSourceKind.RECOMMENDATION && it.label.startsWith("${imported.owner}:${imported.name}@") } }.toSet()
            RoomRecommendationReport(imported, applied, recommendation.fields.keys - applied)
        }
        plugins.keys.forEach { owner -> listOf("version", "api").forEach { field ->
            sources["resolved.plugins.$owner.$field"] = listOf(RoomSpecSource(RoomSpecSourceKind.CATALOG, "catalog:$owner"))
        } }
        return ResolvedRoomSpec(value("id"), 1, revision, type, components, value("include_defaults").toBooleanStrict(), excluded,
            enabled, disabled, required, authorizations, PolicySelection(
                selected.getValue(RoomSpecPolicyDomain.CONTROLLER).singleOrNull(), selected.getValue(RoomSpecPolicyDomain.AUTOMATIC_END).singleOrNull(),
                selected.getValue(RoomSpecPolicyDomain.START_GATE), selected.getValue(RoomSpecPolicyDomain.ADMISSION_GATE)), connection,
            providers, plugins, reports, sources, values, roomConfigurationDigest(values), limits,
            presentationSelection = presentationSelection, lobbyWriters = lobbyWriters, lobbyActionGates = lobbyActionGates)
    }

    private fun known(key: String): Boolean = key in basicKeys || RoomSpecPolicyDomain.entries.any { key == "policies.${it.key}" } ||
        PresentationSlot.entries.any { key == "presentations.${it.key}" } ||
        (key.startsWith("budgets.") && key.removePrefix("budgets.") in budgetKeys) || ownerKey.matches(key) || versionKey.matches(key)

    private fun normalize(key: String, value: String): String = when {
        key == "include_defaults" -> value.toBooleanStrict().toString()
        key == "type" -> RoomTypeId(value).value
        key == "schema" || key == "desired_revision" || key.startsWith("budgets.") || ".budget." in key -> {
            val parsed = value.toLongOrNull()
            require(parsed != null && parsed > 0 && (key == "desired_revision" || parsed <= Int.MAX_VALUE)) { "Positive bounded integer required: $key" }
            parsed.toString()
        }
        key == "components" || key == "excluded_defaults" -> join(tokens(value).map { RoomComponentId(it).value })
        key in setOf("plugins.enabled", "plugins.disabled", "plugins.required") -> join(tokens(value).also { require(it.all(pluginId::matches)) { "Invalid plugin ID: $key" } })
        key.startsWith("writers.") -> value.also {
            require(it == "none" || pluginId.matches(it)) { "A single plugin ID or none is required: $key" }
        }
        key.startsWith("policies.") -> {
            val ids = tokens(value).map(::policy)
            require(singleDomains.none { key == "policies.${it.key}" } || ids.size == 1) { "Single policy expected: $key (use @default for built-in)" }
            join(ids.map { it.toString() })
        }
        key.startsWith("presentations.") -> presentationId(value).toString()
        key.endsWith(".presentation_slots") -> join(presentationSlots(value).map { it.key })
        key.endsWith(".consume") || key.endsWith(".provide") -> join(capabilities(value).map { "${it.value}@${it.version}" })
        key.endsWith(".policy_domains") -> join(domains(value).map { it.key })
        key == "recommendations.import" -> join(tokens(value))
        else -> value.also { require(it.isNotEmpty()) { "Empty value: $key" } }
    }

    private fun presentationId(raw: String): PresentationId {
        val parts = raw.split(':'); require(parts.size == 2) { "Presentation requires owner:name (or @default): $raw" }
        return PresentationId(parts[0], parts[1])
    }
    private fun presentationSlots(raw: String): Set<PresentationSlot> = tokens(raw).map { token ->
        PresentationSlot.entries.singleOrNull { it.key == token } ?: throw IllegalArgumentException("Unknown presentation slot: $token")
    }.toSet()

    private fun domains(raw: String): Set<RoomSpecPolicyDomain> = tokens(raw).map { token ->
        RoomSpecPolicyDomain.entries.singleOrNull { it.key == token || it.name == token }
            ?: throw IllegalArgumentException("Unknown policy domain: $token")
    }.toSet()
    private fun capabilities(raw: String): Set<RoomCapabilityId> {
        val ids = tokens(raw).map { token ->
            val parts = token.split('@'); require(parts.size == 2) { "Capability requires id@version: $token" }
            RoomCapabilityId(parts[0], parts[1].toIntOrNull() ?: throw IllegalArgumentException("Invalid capability version: $token"))
        }
        require(ids.map { it.value }.distinct().size == ids.size) { "Conflicting capability versions" }
        return ids.toSet()
    }
    private fun policy(raw: String): PolicyId {
        val parts = raw.split(':'); require(parts.size == 2) { "Policy requires owner:name: $raw" }
        return PolicyId(parts[0], parts[1])
    }
    private fun legacyPluginIds(raw: String, key: String): Set<String> = raw.split(',').map(String::trim)
        .filter(String::isNotEmpty).toSet().also { ids ->
            require(ids.all(pluginId::matches)) { "Invalid plugin ID: $key" }
        }

    private fun tokens(raw: String): List<String> {
        if (raw.isEmpty()) return emptyList()
        val parts = raw.split(',').map(String::trim)
        require(parts.size <= 256 && parts.none(String::isEmpty) && parts.distinct().size == parts.size) { "Empty, duplicate, or excessive list entries" }
        return parts
    }
    private fun join(values: Collection<String>): String = values.sorted().joinToString(",")
    private fun integer(values: Map<String, String>, key: String): Int = values.getValue(key).toIntOrNull()?.takeIf { it > 0 }
        ?: throw IllegalArgumentException("Positive bounded integer required: $key")
    private fun readBudgets(values: Map<String, String>) = RoomSpecBudgets(integer(values, "budgets.max_components"),
        integer(values, "budgets.max_components_per_plugin"), integer(values, "budgets.max_resources_per_plugin"),
        integer(values, "budgets.connection_max_pending"), integer(values, "budgets.connection_max_requests_per_step"))
    private fun putBudgets(values: MutableMap<String, String>, budget: RoomSpecBudgets) {
        values["budgets.max_components"] = budget.maxComponents.toString()
        values["budgets.max_components_per_plugin"] = budget.maxComponentsPerPlugin.toString()
        values["budgets.max_resources_per_plugin"] = budget.maxResourcesPerPlugin.toString()
        values["budgets.connection_max_pending"] = budget.connectionMaxPending.toString()
        values["budgets.connection_max_requests_per_step"] = budget.connectionMaxRequestsPerStep.toString()
    }
    private fun putAuthorization(values: MutableMap<String, String>, owner: String, authorization: RoomPluginAuthorization) {
        val prefix = "grants.$owner."
        values[prefix + "consume"] = join(authorization.consume.map { "${it.value}@${it.version}" })
        values[prefix + "provide"] = join(authorization.provide.map { "${it.value}@${it.version}" })
        values[prefix + "policy_domains"] = join(authorization.policyDomains.map { it.key })
        values[prefix + "presentation_slots"] = join(authorization.presentationSlots.map { it.key })
        values[prefix + "budget.max_components"] = authorization.budget.maxComponents.toString()
        values[prefix + "budget.max_resources"] = authorization.budget.maxResources.toString()
    }
}
