package tserver.game

import java.util.Collections
import java.util.Locale

/** Legacy explicit c... reservations remain global for inbound clients only. */
enum class UnitActionClientScope { UNIT_TYPE, LEGACY_GLOBAL_ID }

data class UnitActionRule(
    val typeKey: String,
    val actionSelector: String,
    val serverAllowed: Boolean,
    val clientDenied: Boolean,
    val clientScope: UnitActionClientScope,
)

/** Compiled once per engine instance. No engine references, callbacks or mutable rule API. */
class UnitActionRuleTable private constructor(val revision: Long, rules: List<UnitActionRule>) {
    val rules: List<UnitActionRule> = Collections.unmodifiableList(ArrayList(rules))
    private val serverByType = this.rules.filter { it.serverAllowed }.groupBy(UnitActionRule::typeKey)
    private val clientByType = this.rules.filter { it.clientDenied && it.clientScope == UnitActionClientScope.UNIT_TYPE }
        .groupBy(UnitActionRule::typeKey)
    private val globalClientIds = this.rules.filter { it.clientDenied && it.clientScope == UnitActionClientScope.LEGACY_GLOBAL_ID }
        .map(UnitActionRule::actionSelector).toSet()
    val hasClientRestrictions: Boolean get() = clientByType.isNotEmpty() || globalClientIds.isNotEmpty()
    val needsClientTargets: Boolean get() = clientByType.isNotEmpty()

    fun hasServerActions(typeKey: String): Boolean = serverByType.containsKey(typeKey)
    fun serverAllows(typeKey: String, id: String, sourceName: String?): Boolean =
        serverByType[typeKey].orEmpty().any { UnitActionSelector.matches(it.actionSelector, id, sourceName) }
    fun globallyDeniesClient(id: String): Boolean = id in globalClientIds
    fun clientDenies(typeKey: String, id: String, sourceName: String?): Boolean = globallyDeniesClient(id) ||
        clientByType[typeKey].orEmpty().any { UnitActionSelector.matches(it.actionSelector, id, sourceName) }
    fun hasTypeClientRules(typeKey: String): Boolean = clientByType.containsKey(typeKey)

    companion object {
        const val MAX_RULES: Int = 4096
        fun compile(serverAllowed: Set<String>, clientDenied: Set<String>, revision: Long = 1): UnitActionRuleTable {
            require(revision > 0) { "action rule revision must be positive" }
            require(serverAllowed.size <= MAX_RULES && clientDenied.size <= MAX_RULES) { "Too many action rules" }
            val allowed = serverAllowed.toSet()
            val denied = clientDenied.toSet()
            require((allowed + denied).all(UnitActionSelector::validQualified)) { "Invalid qualified action selector" }
            fun key(value: String): String {
                val selector = value.substringAfter('/')
                return value.substringBefore('/') + "/" + if (selector.startsWith(UnitActionSelector.NAME_PREFIX)) {
                    selector.lowercase(Locale.ROOT)
                } else selector
            }
            val allowedKeys = allowed.map(::key).toSet()
            val deniedKeys = denied.map(::key).toSet()
            val rows = (allowed + denied).sorted().groupBy(::key).map { (canonical, variants) ->
                val representative = variants.first()
                val selector = representative.substringAfter('/')
                UnitActionRule(representative.substringBefore('/'), selector, canonical in allowedKeys,
                    canonical in deniedKeys, if (selector.startsWith("c")) UnitActionClientScope.LEGACY_GLOBAL_ID
                    else UnitActionClientScope.UNIT_TYPE)
            }
            require(rows.size <= MAX_RULES) { "Too many compiled action rules" }
            return UnitActionRuleTable(revision, rows)
        }
    }
}

/** Rules are configuration, not proof that an action is currently executable or has taken effect. */
class UnitActionRulesSnapshot(
    val context: GameplayContext,
    val revision: Long,
    rules: List<UnitActionRule>,
    val deniedClientCommands: Long,
    val failedClientChecks: Long,
) {
    val rules: List<UnitActionRule> = Collections.unmodifiableList(ArrayList(rules))
    init {
        require(revision > 0 && rules.size <= UnitActionRuleTable.MAX_RULES)
        require(deniedClientCommands >= 0 && failedClientChecks >= 0)
    }
}

sealed interface UnitActionRulesResult {
    data class Available(val snapshot: UnitActionRulesSnapshot) : UnitActionRulesResult
    data class Rejected(val reason: UnitGameplayFailure) : UnitActionRulesResult
}
