package tserver.api.gameplay

import java.util.Collections

/** Explicit c... IDs retain the historical global client reservation; names are type-local. */
enum class UnitActionClientScope { UNIT_TYPE, LEGACY_GLOBAL_ID }

/** Host-configured permissions, not current action availability. Plugins cannot edit this table. */
data class UnitActionRule(
    val typeKey: String,
    val actionSelector: String,
    val serverAllowed: Boolean,
    val clientDenied: Boolean,
    val clientScope: UnitActionClientScope,
)

/**
 * Detached read-only table for this engine/context. Revision is frozen for the engine lifetime.
 * Counters cover direct inbound client commands only, not AI, Mod chains, effects or business ACKs.
 * [deniedClientCommands] counts rule matches; [failedClientChecks] counts unresolved/invalid/budget failures.
 * Ordinary rejections by the original engine validator are not included in these policy counters.
 */
class UnitActionRulesSnapshot(
    val context: GameplayContext,
    val revision: Long,
    rules: List<UnitActionRule>,
    val deniedClientCommands: Long,
    val failedClientChecks: Long,
) {
    val rules: List<UnitActionRule> = Collections.unmodifiableList(ArrayList(rules))
    init {
        require(revision > 0 && rules.size <= 4096)
        require(deniedClientCommands >= 0 && failedClientChecks >= 0)
    }
}

sealed interface UnitActionRulesResult {
    data class Available(val snapshot: UnitActionRulesSnapshot) : UnitActionRulesResult
    data class Rejected(val reason: UnitGameplayFailure) : UnitActionRulesResult
}
