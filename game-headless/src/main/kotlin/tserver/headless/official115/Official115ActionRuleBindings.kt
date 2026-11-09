package tserver.headless.official115

import tserver.game.UnitActionRuleTable
import tserver.game.UnitActionSelector

/** Validate configured names against loaded Mod metadata before listening; never sample live units. */
internal object Official115ActionRuleBindings {
    fun validate(loader: ClassLoader, table: UnitActionRuleTable) {
        if (table.rules.isEmpty()) return
        val metadata = Class.forName("com.corrodinggames.rts.game.units.custom.l", false, loader)
        // Official d is the active/networked custom-type list (c also contains disabled mods).
        val enabled = metadata.getField("d").get(null) as Iterable<*>
        val byType = enabled.filterNotNull().groupBy { metadata.getField("M").get(it) as String }
        val actionsForTech = metadata.getMethod("a", Int::class.javaPrimitiveType)
        for (rule in table.rules) {
            val matches = byType[rule.typeKey].orEmpty()
            check(matches.size == 1) { "Action rule type missing or ambiguous: ${rule.typeKey}" }
            val type = matches.single()
            var matchedAny = false
            for (tech in 1..3) {
                val seen = hashSetOf<String>()
                var selected: String? = null
                for (action in actionsForTech.invoke(type, tech) as Iterable<*>) {
                    if (action == null) continue
                    val key = Official115ActionKeys.read(action)
                    if (!UnitActionSelector.matches(rule.actionSelector, key.id, key.sourceName)) continue
                    check(seen.add(key.id)) { "Duplicate native action ID on ${rule.typeKey}" }
                    check(selected == null) { "Ambiguous action rule on ${rule.typeKey}: ${rule.actionSelector}" }
                    selected = key.id
                }
                matchedAny = matchedAny || selected != null
            }
            check(matchedAny) { "Action rule target not loaded: ${rule.typeKey}/${rule.actionSelector}" }
        }
    }
}
