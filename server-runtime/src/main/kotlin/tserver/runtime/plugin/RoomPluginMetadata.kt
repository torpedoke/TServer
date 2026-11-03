package tserver.runtime.plugin

import tserver.api.policy.PolicyId
import tserver.api.presentation.*
import tserver.room.RoomComponentId
import tserver.runtime.room.RoomSpecPolicyDomain
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.Properties

/** Descriptor values describe offerings; none of these fields grant permissions or select a policy. */
class RoomPluginMetadata(
    components: Set<RoomComponentId> = emptySet(),
    providers: Map<RoomSpecPolicyDomain, Set<PolicyId>> = emptyMap(),
    recommendations: Map<String, RoomPluginRecommendation> = emptyMap(),
    /** Missing declaration preserves legacy runtime discovery; an explicit empty list declares none. */
    val hasComponentDeclaration: Boolean = components.isNotEmpty(),
    presentationProviders: Map<PresentationSlot, Set<PresentationId>> = emptyMap(),
) {
    val presentationProviders: Map<PresentationSlot, Set<PresentationId>> = Collections.unmodifiableMap(
        presentationProviders.mapValues { Collections.unmodifiableSet(LinkedHashSet(it.value)) })
    val components: Set<RoomComponentId> = Collections.unmodifiableSet(LinkedHashSet(components))
    val providers: Map<RoomSpecPolicyDomain, Set<PolicyId>> = Collections.unmodifiableMap(
        providers.mapValues { Collections.unmodifiableSet(LinkedHashSet(it.value)) })
    val recommendations: Map<String, RoomPluginRecommendation> = Collections.unmodifiableMap(LinkedHashMap(recommendations))

    companion object {
        fun parse(owner: String, properties: Properties, contributor: Boolean): RoomPluginMetadata {
            require(owner != "core") { "Plugin owner cannot use the reserved core namespace" }
            val hasComponentDeclaration = properties.getProperty("room.components.ids") != null
            val componentIds = tokens(properties.getProperty("room.components.ids")).map(::RoomComponentId).toSet()
            require(componentIds.all { it.value.startsWith("$owner.") }) { "Component ID must belong to descriptor owner: $owner" }
            require(contributor || componentIds.isEmpty()) { "Component metadata requires room-components=true" }
            val providers = RoomSpecPolicyDomain.entries.mapNotNull { domain ->
                val key = "room.policy.providers.${domain.key}"
                properties.getProperty(key)?.let { raw -> domain to tokens(raw).map { policy(owner, it) }.toSet() }
            }.toMap()
            val presentationProviders = PresentationSlot.entries.mapNotNull { slot ->
                properties.getProperty("room.presentation.providers.${slot.key}")?.let { raw ->
                    slot to tokens(raw).map { presentation(owner, it) }.toSet()
                }
            }.toMap()
            val names = tokens(properties.getProperty("room.recommendations"))
            require(names.all { it.matches(Regex("[a-z][a-z0-9_-]{0,63}")) }) { "Invalid recommendation name" }
            val recommendations = names.associateWith { name ->
                val prefix = "room.recommendation.$name."
                val fields = linkedMapOf<String, String>()
                for (key in properties.stringPropertyNames().filter { it.startsWith(prefix) }.sorted()) {
                    val field = key.removePrefix(prefix)
                    val raw = properties.getProperty(key).trim()
                    when (field) {
                        "components", "excluded_defaults" -> {
                            val ids = tokens(raw).map(::RoomComponentId)
                            require(ids.all { it in componentIds }) { "Recommendation component must be declared by $owner" }
                            fields[field] = ids.map { it.value }.sorted().joinToString(",")
                        }
                        "include_defaults" -> {
                            require(raw == "true" || raw == "false") { "Invalid include_defaults" }
                            fields[field] = raw
                        }
                        in PresentationSlot.entries.map { "presentations.${it.key}" } -> {
                            val slot = PresentationSlot.entries.single { "presentations.${it.key}" == field }
                            val id = raw.takeUnless { it == "@default" }?.let { presentation(owner, it) }
                            require(id == null || id in presentationProviders[slot].orEmpty()) { "Recommendation presentation must be declared by $owner" }
                            fields[field] = id?.toString() ?: "default"
                        }
                        else -> {
                            val domain = RoomSpecPolicyDomain.entries.singleOrNull { "policies.${it.key}" == field }
                                ?: throw IllegalArgumentException("Unsupported recommendation field: $field (recommendations cannot grant authority)")
                            val ids = if (raw == "@default" && domain in SINGLE) emptyList() else tokens(raw).map { policy(owner, it) }
                            require(domain !in SINGLE || raw == "@default" || ids.size == 1) { "Single policy recommendation requires owner:name or @default" }
                            require(domain != RoomSpecPolicyDomain.LOBBY_ACTION_GATE || ids.size <= 64) { "Too many lobby action gate recommendations" }
                            require(ids.all { it in providers[domain].orEmpty() }) { "Recommendation policy must be declared by $owner" }
                            fields[field] = if (domain in SINGLE && ids.isEmpty()) "default" else ids.map { it.toString() }.sorted().joinToString(",")
                        }
                    }
                }
                require(fields.isNotEmpty()) { "Empty recommendation: $name" }
                RoomPluginRecommendation(owner, name, fields)
            }
            val known = buildSet {
                add("room.components.ids"); add("room.recommendations")
                RoomSpecPolicyDomain.entries.forEach { add("room.policy.providers.${it.key}") }
                PresentationSlot.entries.forEach { add("room.presentation.providers.${it.key}") }
                recommendations.forEach { (name, recommendation) -> recommendation.fields.keys.forEach { add("room.recommendation.$name.$it") } }
            }
            require(properties.stringPropertyNames().none {
                reservedMetadataKey(it) && it !in known
            }) { "Unknown room metadata field or undeclared recommendation" }
            return RoomPluginMetadata(componentIds, providers, recommendations, hasComponentDeclaration, presentationProviders)
        }

        // The legacy plural room.policies.* namespace remains inert for compatibility.
        private fun reservedMetadataKey(key: String): Boolean =
            listOf("room.components", "room.policy", "room.presentation", "room.recommendation", "room.recommendations").any {
                key == it || key.startsWith("$it.")
            }

        private val SINGLE = setOf(RoomSpecPolicyDomain.CONTROLLER, RoomSpecPolicyDomain.AUTOMATIC_END)
        private fun tokens(raw: String?): List<String> {
            if (raw.isNullOrBlank()) return emptyList()
            val values = raw.split(',').map(String::trim)
            require(values.size <= 128 && values.none(String::isEmpty) && values.distinct().size == values.size) { "Invalid or duplicate metadata list" }
            return values
        }
        private fun presentation(owner: String, raw: String): PresentationId {
            val parts = raw.split(':')
            require(parts.size == 2 && parts[0] == owner) { "Presentation ID must belong to descriptor owner: $owner" }
            return PresentationId(parts[0], parts[1])
        }
        private fun policy(owner: String, raw: String): PolicyId {
            val parts = raw.split(':')
            require(parts.size == 2 && parts[0] == owner) { "Policy ID must belong to descriptor owner: $owner" }
            return PolicyId(parts[0], parts[1])
        }
    }
}

class RoomPluginRecommendation(val owner: String, val name: String, fields: Map<String, String>) {
    val fields: Map<String, String> = Collections.unmodifiableMap(LinkedHashMap(fields))
    val digest: String = roomConfigurationDigest(this.fields)
}

/** Length-prefixed canonical UTF-8 avoids ambiguous delimiter concatenation and iteration order. */
fun roomConfigurationDigest(fields: Map<String, String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    fields.toSortedMap().forEach { (key, value) ->
        for (part in listOf(key, value)) {
            val bytes = part.toByteArray(StandardCharsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(StandardCharsets.US_ASCII))
            digest.update(':'.code.toByte()); digest.update(bytes)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}
