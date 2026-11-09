package tserver.headless.official115

import tserver.game.GameplayContext
import tserver.game.UnitActionRuleTable
import tserver.game.UnitActionRulesResult
import tserver.game.UnitActionRulesSnapshot
import tserver.game.UnitGameplayFailure
import java.lang.reflect.InvocationTargetException
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/** Source comes from the real inbound packet-20 hook, never a client-provided flag. */
internal object Official115ClientActions {
    private class Policy(val table: UnitActionRuleTable) {
        val denied = AtomicLong()
        val failed = AtomicLong()
    }
    private val policies = WeakHashMap<ClassLoader, Policy>()
    @Synchronized fun register(loader: ClassLoader, table: UnitActionRuleTable) { policies[loader] = Policy(table) }
    // Test/loader convenience; no plugin-facing writer or live rule replacement API.
    fun register(loader: ClassLoader, actions: Set<String>) = register(loader, UnitActionRuleTable.compile(emptySet(), actions))
    @Synchronized fun unregister(loader: ClassLoader) { policies.remove(loader) }
    @Synchronized fun rejected(loader: ClassLoader): Long = policies[loader]?.let { it.denied.get() + it.failed.get() } ?: 0
    fun snapshot(loader: ClassLoader, context: GameplayContext): UnitActionRulesResult {
        val policy = synchronized(this) { policies[loader] }
            ?: return UnitActionRulesResult.Rejected(UnitGameplayFailure.ENGINE_FAILURE)
        return UnitActionRulesResult.Available(UnitActionRulesSnapshot(context, policy.table.revision,
            policy.table.rules, policy.denied.get(), policy.failed.get()))
    }

    private class Binding(type: Class<*>) {
        val official = type.getMethod("l")
    }
    private val bindings = object : ClassValue<Binding>() {
        override fun computeValue(type: Class<*>) = Binding(type)
    }

    /** Resolve selected IDs read-only; never invoke Command.i(), which mutates the command. */
    private class Targets(type: Class<*>) {
        private val pending = type.getDeclaredField("A").apply { check(trySetAccessible()) }
        private val resolved = type.getDeclaredField("v").apply { check(trySetAccessible()) }
        private val base = Class.forName("com.corrodinggames.rts.game.units.am", false, type.classLoader)
        private val actual = Class.forName("com.corrodinggames.rts.game.units.y", false, type.classLoader)
        private val gameObject = Class.forName("com.corrodinggames.rts.gameFramework.w", false, type.classLoader)
        private val pool = base.getDeclaredField("bE").apply { check(trySetAccessible()) }
        private val id = gameObject.getField("eh")
        private val unitType = base.getMethod("r")

        fun read(command: Any, budget: Official115QueryBudget): List<Any> {
            val targets = arrayListOf<Any>()
            for (unit in resolved.get(command) as Iterable<*>) {
                budget.scan()
                check(unit != null && actual.isInstance(unit))
                targets += unit
            }
            val ids = linkedSetOf<Long>()
            for (value in pending.get(command) as Iterable<*>) {
                budget.scan()
                check(value is Long && value >= 0)
                ids += value
            }
            if (ids.isNotEmpty()) {
                for (unit in pool.get(null) as Iterable<*>) {
                    budget.scan()
                    if (unit != null && actual.isInstance(unit) && ids.remove(id.getLong(unit))) targets += unit
                    if (ids.isEmpty()) break
                }
                check(ids.isEmpty()) { "Unresolved inbound unit reference" }
            }
            return targets
        }

        fun typeKey(unit: Any): String = unitType.invoke(unit).let { it.javaClass.getMethod("i").invoke(it) as String }
    }
    private val targetBindings = object : ClassValue<Targets>() {
        override fun computeValue(type: Class<*>) = Targets(type)
    }

    @JvmStatic fun validate(command: Any): Boolean {
        val policy = synchronized(this) { policies[command.javaClass.classLoader] }
        // An official room losing its published table must not silently reopen protected actions.
        if (policy == null && command.javaClass.classLoader is Official115ClassLoader) return false
        try {
            val binding = bindings.get(command.javaClass)
            if (policy != null && policy.table.hasClientRestrictions) {
                val budget = Official115QueryBudget()
                val actions = Official115ClientCommandActions.read(command, budget)
                if (actions.any { policy.table.globallyDeniesClient(it.id) }) {
                    policy.denied.incrementAndGet()
                    return false
                }
                val targetedActions = actions.filter { it.requiresUnit }
                if (targetedActions.isNotEmpty() && policy.table.needsClientTargets) {
                    val targets = targetBindings.get(command.javaClass)
                    val units = targets.read(command, budget)
                    check(units.isNotEmpty()) { "Direct action has no resolved target" }
                    for (unit in units) {
                        val type = targets.typeKey(unit)
                        budget.text(type)
                        if (!policy.table.hasTypeClientRules(type)) continue
                        for (input in targetedActions) {
                            budget.action()
                            val action = unit.javaClass.getMethod("a", input.registered.javaClass).invoke(unit, input.registered)
                                ?: error("Action cannot be resolved on protected target type")
                            val key = Official115ActionKeys.read(action)
                            budget.text(key.id)
                            budget.text(key.sourceName)
                            check(key.id == input.id) { "Native action lookup mismatch" }
                            if (policy.table.clientDenies(type, key.id, key.sourceName)) {
                                // Reject the whole packet, including mixed selections; never mutate its targets.
                                policy.denied.incrementAndGet()
                                return false
                            }
                        }
                    }
                }
                budget.checkpoint()
            }
            return binding.official.invoke(command) == true
        } catch (error: InvocationTargetException) {
            val cause = error.cause ?: error
            if (cause is VirtualMachineError || cause is ThreadDeath) throw cause
        } catch (_: Exception) {
            // Invalid references, reflection failures and budget exhaustion all fail closed.
        }
        policy?.failed?.incrementAndGet()
        return false
    }
}
