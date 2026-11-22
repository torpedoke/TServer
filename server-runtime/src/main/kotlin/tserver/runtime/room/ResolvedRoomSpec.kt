package tserver.runtime.room

import tserver.api.policy.ConnectionAdmissionSelection
import tserver.api.policy.PolicyId
import tserver.api.policy.PolicySelection
import tserver.api.presentation.*
import tserver.room.*
import tserver.runtime.plugin.RoomPluginGrants
import java.util.Collections

/** Configuration domains include request admission, which is not a room-wide gate. */
enum class RoomSpecPolicyDomain(val key: String) {
    CONTROLLER("controller"), AUTOMATIC_END("automatic_end"), START_GATE("start_gates"),
    ADMISSION_GATE("admission_gates"), CONNECTION_ADMISSION("connection_admission"),
    LOBBY_ACTION_GATE("lobby_action_gates");
}

enum class RoomSpecSourceKind { BUILTIN, RECOMMENDATION, SERVER, TEMPLATE, SPEC, HOST_LIMIT, CATALOG }
data class RoomSpecSource(val kind: RoomSpecSourceKind, val label: String)

/** Missing, explicit built-in, and a supplied value remain distinct during merging. */
sealed interface RoomSpecValue<out T> {
    data object Inherit : RoomSpecValue<Nothing>
    data object Builtin : RoomSpecValue<Nothing>
    data class Explicit<T>(val value: T) : RoomSpecValue<T>
}

/** Only limits implemented by the composition/resource/admission hosts are accepted in B. */
data class RoomSpecBudgets(
    val maxComponents: Int = 256,
    val maxComponentsPerPlugin: Int = 32,
    val maxResourcesPerPlugin: Int = 1024,
    val connectionMaxPending: Int = 64,
    val connectionMaxRequestsPerStep: Int = 8,
) {
    init { require(maxComponents > 0 && maxComponentsPerPlugin > 0 && maxResourcesPerPlugin > 0 &&
        connectionMaxPending in 1..4096 && connectionMaxRequestsPerStep > 0) }
    fun intersect(other: RoomSpecBudgets) = RoomSpecBudgets(minOf(maxComponents, other.maxComponents),
        minOf(maxComponentsPerPlugin, other.maxComponentsPerPlugin), minOf(maxResourcesPerPlugin, other.maxResourcesPerPlugin),
        minOf(connectionMaxPending, other.connectionMaxPending), minOf(connectionMaxRequestsPerStep, other.connectionMaxRequestsPerStep))
}

data class RoomPluginBudget(val maxComponents: Int = 32, val maxResources: Int = 1024) {
    init { require(maxComponents > 0 && maxResources > 0) }
    fun intersect(other: RoomPluginBudget): RoomPluginBudget = RoomPluginBudget(
        minOf(maxComponents, other.maxComponents), minOf(maxResources, other.maxResources))
}

class RoomPluginAuthorization(
    consume: Set<RoomCapabilityId> = emptySet(),
    provide: Set<RoomCapabilityId> = emptySet(),
    // New native gates require an explicit grant; preserve only legacy default policy authority.
    policyDomains: Set<RoomSpecPolicyDomain> = RoomSpecPolicyDomain.entries.filter { it != RoomSpecPolicyDomain.LOBBY_ACTION_GATE }.toSet(),
    val budget: RoomPluginBudget = RoomPluginBudget(),
    presentationSlots: Set<PresentationSlot> = emptySet(),
) {
    val presentationSlots = roomSpecSet(presentationSlots)
    val consume = roomSpecSet(consume)
    val provide = roomSpecSet(provide)
    val policyDomains = roomSpecSet(policyDomains)
    fun grants(): RoomPluginGrants = RoomPluginGrants(consume, provide)
    fun intersect(ceiling: RoomPluginAuthorization): RoomPluginAuthorization = RoomPluginAuthorization(
        consume.intersect(ceiling.consume), provide.intersect(ceiling.provide),
        policyDomains.intersect(ceiling.policyDomains), budget.intersect(ceiling.budget),
        presentationSlots.intersect(ceiling.presentationSlots),
    )
}

/** Constructed by trusted launcher code. Null owner ceilings mean no additional local restriction. */
class RoomSpecDefaults(
    val specId: String = "default",
    val schema: Int = 1,
    val desiredRevision: Long = 1,
    val roomType: RoomTypeId = StandardRoomTypes.GAME,
    components: Set<RoomComponentId> = emptySet(),
    val includeDefaults: Boolean = true,
    excludedDefaults: Set<RoomComponentId> = emptySet(),
    /** null enables all discovered room plugins; an empty set deliberately enables none. */
    enabledPlugins: Set<String>? = null,
    disabledPlugins: Set<String> = emptySet(),
    requiredPlugins: Set<String> = emptySet(),
    authorizations: Map<String, RoomPluginAuthorization> = emptyMap(),
    val defaultAuthorization: RoomPluginAuthorization = RoomPluginAuthorization(),
    hardLimits: Map<String, RoomPluginAuthorization> = emptyMap(),
    val defaultHardLimit: RoomPluginAuthorization? = null,
    policySelection: PolicySelection = PolicySelection(),
    connectionAdmissionSelection: ConnectionAdmissionSelection = ConnectionAdmissionSelection(),
    supportedTypes: Set<RoomTypeId> = setOf(StandardRoomTypes.ROOM, StandardRoomTypes.ENTRY, StandardRoomTypes.GAME),
    builtinComponents: Set<RoomComponentId> = setOf(StandardRoomComponents.ENTRY_PROTOCOL,
        StandardRoomComponents.OFFICIAL_GAME, StandardRoomComponents.OFFICIAL_LOBBY, StandardRoomComponents.ENTRY_SERVICES),
    val connectionAdmissionSupported: Boolean = true,
    val limits: RoomSpecBudgets = RoomSpecBudgets(),
    val hardBudgetLimits: RoomSpecBudgets = RoomSpecBudgets(),
    val presentationSelection: PresentationSelection = PresentationSelection(),
    val lobbyWriters: RoomWriteSelection = RoomWriteSelection(),
    lobbyActionGates: Set<PolicyId> = emptySet(),
    /** Preflight ceiling only; the opened session must still prove native support before admission. */
    val nativeLobbyGateSupported: Boolean = true,
) {
    val lobbyActionGates = roomSpecSet(lobbyActionGates)
    val components = roomSpecSet(components)
    val excludedDefaults = roomSpecSet(excludedDefaults)
    val enabledPlugins = enabledPlugins?.let(::roomSpecSet)
    val disabledPlugins = roomSpecSet(disabledPlugins)
    val requiredPlugins = roomSpecSet(requiredPlugins)
    val authorizations = roomSpecMap(authorizations)
    val hardLimits = roomSpecMap(hardLimits)
    val policySelection = freezeSelection(policySelection)
    val connectionAdmissionSelection = connectionAdmissionSelection.copy()
    val supportedTypes = roomSpecSet(supportedTypes)
    val builtinComponents = roomSpecSet(builtinComponents)
}

/** Explicit import pins descriptor version and recommendation payload digest. */
data class RoomRecommendationImport(val owner: String, val name: String, val version: String, val digest: String)
class RoomRecommendationReport(
    val imported: RoomRecommendationImport,
    appliedFields: Set<String>,
    overriddenFields: Set<String>,
) {
    val appliedFields = roomSpecSet(appliedFields)
    val overriddenFields = roomSpecSet(overriddenFields)
}

data class ResolvedRoomPlugin(val id: String, val version: String, val apiVersion: Int)

/**
 * Frozen creation input, NOT proof of runtime readiness. The host must validate the actual component
 * graph, capability contracts and policy registrations before admission. All B changes recreate the
 * room; appliedRevision stays null until the host acknowledges this exact desired revision/digest.
 * Placement-owned RoomRef, port and directory are deliberately absent.
 */
class ResolvedRoomSpec(
    val specId: String,
    val schema: Int,
    val desiredRevision: Long,
    val roomType: RoomTypeId,
    components: Set<RoomComponentId>,
    val includeDefaults: Boolean,
    excludedDefaults: Set<RoomComponentId>,
    enabledPlugins: Set<String>,
    disabledPlugins: Set<String>,
    requiredPlugins: Set<String>,
    authorizations: Map<String, RoomPluginAuthorization>,
    policySelection: PolicySelection,
    connectionAdmissionSelection: ConnectionAdmissionSelection,
    selectedPolicyProviders: Set<String>,
    plugins: Map<String, ResolvedRoomPlugin>,
    recommendationImports: List<RoomRecommendationReport>,
    fieldSources: Map<String, List<RoomSpecSource>>,
    effectiveValues: Map<String, String>,
    val effectiveDigest: String,
    val limits: RoomSpecBudgets = RoomSpecBudgets(),
    runtimeChecks: Set<String> = setOf("component-graph", "capability-contracts", "policy-registrations", "service-readiness", "presentation-registrations"),
    val presentationSelection: PresentationSelection = PresentationSelection(),
    val lobbyWriters: RoomWriteSelection = RoomWriteSelection(),
    lobbyActionGates: Set<PolicyId> = emptySet(),
) {
    val lobbyActionGates = roomSpecSet(lobbyActionGates)
    val components = roomSpecSet(components)
    val excludedDefaults = roomSpecSet(excludedDefaults)
    val enabledPlugins = roomSpecSet(enabledPlugins)
    val disabledPlugins = roomSpecSet(disabledPlugins)
    val requiredPlugins = roomSpecSet(requiredPlugins)
    val authorizations = roomSpecMap(authorizations)
    val grants: Map<String, RoomPluginGrants> = roomSpecMap(this.authorizations.mapValues { it.value.grants() })
    val policyDomains: Map<String, Set<RoomSpecPolicyDomain>> = roomSpecMap(this.authorizations.mapValues { it.value.policyDomains })
    val policyGrants: Map<String, Set<tserver.api.policy.PolicyDomain>> = roomSpecMap(this.authorizations.mapValues { (_, authorization) ->
        roomSpecSet(authorization.policyDomains.filter { it != RoomSpecPolicyDomain.CONNECTION_ADMISSION }
            .map { tserver.api.policy.PolicyDomain.valueOf(it.name) })
    })
    val connectionAdmissionGrants: Set<String> = roomSpecSet(this.authorizations.filterValues {
        RoomSpecPolicyDomain.CONNECTION_ADMISSION in it.policyDomains }.keys)
    val presentationGrants: Map<String, Set<PresentationSlot>> = roomSpecMap(this.authorizations.mapValues { it.value.presentationSlots })
    val budgets: Map<String, RoomPluginBudget> = roomSpecMap(this.authorizations.mapValues { it.value.budget })
    val policySelection = freezeSelection(policySelection)
    val connectionAdmissionSelection = connectionAdmissionSelection.copy()
    val selectedPolicyProviders = roomSpecSet(selectedPolicyProviders)
    val plugins = roomSpecMap(plugins)
    val recommendationImports: List<RoomRecommendationReport> = Collections.unmodifiableList(ArrayList(recommendationImports))
    val fieldSources = roomSpecMap(fieldSources.mapValues { Collections.unmodifiableList(ArrayList(it.value)) })
    val effectiveValues = roomSpecMap(effectiveValues)
    val runtimeChecks = roomSpecSet(runtimeChecks +
        (if (this.lobbyActionGates.isNotEmpty()) setOf("native-lobby-gate-support") else emptySet()) +
        (if (lobbyWriters.owners.isNotEmpty()) setOf("lobby-writer-support") else emptySet()))
    val appliedRevision: Long? = null
    val applyMode: String = "ROOM_RECREATE"
    val pendingReason: String = "AWAITING_HOST_VALIDATION"
}

internal fun <T> roomSpecSet(values: Collection<T>): Set<T> = Collections.unmodifiableSet(LinkedHashSet(values))
internal fun <K, V> roomSpecMap(values: Map<K, V>): Map<K, V> = Collections.unmodifiableMap(LinkedHashMap(values))
private fun freezeSelection(value: PolicySelection): PolicySelection = value.copy(
    startGates = roomSpecSet(value.startGates), admissionGates = roomSpecSet(value.admissionGates),
)
