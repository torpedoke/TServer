package tserver.headless.official115

import tserver.game.*
import java.util.Collections
import java.lang.reflect.Modifier

/** PC 1.15 原生资源的有界只读投影。只在现有官方游戏线程调用；绝不创建资源或修改容器。 */
internal class Official115ResourceQueries(
    private val loader: ClassLoader,
    private val limits: Official115QueryLimits = Official115QueryLimits(),
    private val clock: () -> Long = System::nanoTime,
) {
    private fun type(name: String) = Class.forName("com.corrodinggames.rts.$name", false, loader)
    private fun field(owner: Class<*>, name: String) = owner.getDeclaredField(name).apply { check(trySetAccessible()) }
    private val playerType = type("game.n")
    private val unitType = type("game.units.am")
    private val actualType = type("game.units.y")
    private val resourceType = type("game.units.custom.e.a")
    private val containerType = type("game.units.custom.e.f")
    private val entryType = type("game.units.custom.e.e")
    private val playerAt = playerType.getMethod("k", Int::class.javaPrimitiveType).apply {
        require(Modifier.isStatic(modifiers) && returnType == playerType)
    }
    private val slot = playerType.getField("k")
    private val team = playerType.getField("r")
    private val credits = playerType.getField("o")
    private val playerContainer = playerType.getMethod("V").apply { require(returnType == containerType) }
    private val localContainer = unitType.getMethod("df").apply { require(returnType == containerType) }
    private val owner = unitType.getField("bX")
    private val dead = unitType.getField("bV")
    private val pool = field(unitType, "bE")
    private val id = field(type("gameFramework.w"), "eh")
    private val registry = field(resourceType, "A")
    private val key = field(resourceType, "b")
    private val active = resourceType.getField("a")
    private val builtin = resourceType.getMethod("c")
    private val global = resourceType.getMethod("d")
    private val nativeValue = resourceType.getMethod("a", unitType)
    private val entries = field(containerType, "b")
    private val entryResource = entryType.getField("a")
    private val entryAmount = entryType.getField("b")
    private val tick = type("game.i").getField("bx")
    private val unitBuiltins = setOf("energy", "hp", "shield", "ammo")

    private data class Selected(val key: String, val type: Any, val scope: ResourceScope, val builtin: Boolean)
    private class Rejected(val reason: ResourceQueryFailure, val key: String? = null) :
        RuntimeException(null, null, false, false)

    private inline fun <T> sample(reject: (ResourceQueryFailure, String?) -> T, block: (Official115QueryBudget) -> T): T =
        try { block(Official115QueryBudget(limits, clock)) }
        catch (error: Official115QueryBudgetExceeded) { reject(ResourceQueryFailure.BUDGET_EXCEEDED, null) }
        catch (error: Rejected) { reject(error.reason, error.key) }

    /** A 中还可能残留未启用定义；只接受原版 active 标记，不将注册过等同本次已加载。 */
    private fun select(keys: Set<String>, budget: Official115QueryBudget): List<Selected> {
        val found = linkedMapOf<String, Selected>()
        for (resource in registry.get(null) as Iterable<*>) {
            budget.resourceEntry()
            if (resource == null || !active.getBoolean(resource)) continue
            val name = key.get(resource) as String
            budget.text(name)
            if (name !in keys) continue
            val built = builtin.invoke(resource) as Boolean
            val scope = when {
                built && name == "credits" -> ResourceScope.PLAYER
                built && name in unitBuiltins -> ResourceScope.UNIT
                built -> throw Rejected(ResourceQueryFailure.UNSUPPORTED, name)
                global.invoke(resource) as Boolean -> ResourceScope.PLAYER
                else -> ResourceScope.UNIT
            }
            check(found.put(name, Selected(name, resource, scope, built)) == null) { "Duplicate resource key" }
        }
        keys.firstOrNull { it !in found }?.let { throw Rejected(ResourceQueryFailure.UNKNOWN_RESOURCE, it) }
        return keys.map { found.getValue(it) }
    }

    /** 原版 f.a(resource) 内部是无预算线性扫描，故在同一原生容器上按原生身份有界投影。 */
    private fun stored(container: Any, selected: List<Selected>, budget: Official115QueryBudget): Map<String, Double> {
        if (selected.isEmpty()) return emptyMap()
        val byIdentity = java.util.IdentityHashMap<Any, String>()
        selected.forEach { byIdentity[it.type] = it.key }
        val result = linkedMapOf<String, Double>()
        for (entry in entries.get(container) as Iterable<*>) {
            budget.resourceEntry()
            check(entry != null) { "Null resource entry" }
            val name = byIdentity[entryResource.get(entry)] ?: continue
            check(name !in result) { "Duplicate stored resource" }
            result[name] = finite(entryAmount.getDouble(entry), name)
        }
        // 已确认本次加载的定义在容器中无项，才使用原版规定的真实 0。
        selected.forEach { result.putIfAbsent(it.key, 0.0) }
        return result
    }

    private fun finite(value: Double, name: String): Double {
        if (!value.isFinite()) throw Rejected(ResourceQueryFailure.INVALID_RESOURCE_VALUE, name)
        return value
    }

    private fun values(player: Any?, target: Any?, selected: List<Selected>, budget: Official115QueryBudget): Map<String, ResourceAmount> {
        val globalCustom = selected.filter { !it.builtin && it.scope == ResourceScope.PLAYER }
        val localCustom = selected.filter { !it.builtin && it.scope == ResourceScope.UNIT }
        if (selected.any { it.scope == ResourceScope.PLAYER } && player == null)
            throw Rejected(ResourceQueryFailure.NOT_FOUND)
        val globals = if (globalCustom.isEmpty()) emptyMap() else stored(playerContainer.invoke(player), globalCustom, budget)
        val locals = if (localCustom.isEmpty()) emptyMap() else stored(localContainer.invoke(target), localCustom, budget)
        val result = linkedMapOf<String, ResourceAmount>()
        for (resource in selected) {
            budget.resourceEntry()
            budget.text(resource.key)
            val value = when {
                resource.builtin && resource.key == "credits" -> credits.getDouble(player)
                resource.builtin -> (nativeValue.invoke(resource.type, target) as Number).toDouble()
                resource.scope == ResourceScope.PLAYER -> globals.getValue(resource.key)
                else -> locals.getValue(resource.key)
            }
            result[resource.key] = ResourceAmount(finite(value, resource.key), resource.scope)
        }
        budget.checkpoint()
        return Collections.unmodifiableMap(result)
    }

    fun readPlayer(engine: Any, context: GameplayContext, query: PlayerResourceQuery): PlayerResourceResult =
        sample({ reason, key -> PlayerResourceResult.Rejected(reason, key) }) { budget ->
            if (!query.valid()) throw Rejected(ResourceQueryFailure.INVALID_ARGUMENT)
            if (query.expectedContext != null && query.expectedContext != context) throw Rejected(ResourceQueryFailure.STALE_CONTEXT)
            val player = playerAt.invoke(null, query.ownerSlot) ?: throw Rejected(ResourceQueryFailure.NOT_FOUND)
            check(slot.getInt(player) == query.ownerSlot) { "Player slot mismatch" }
            val selected = select(query.resourceKeys, budget)
            selected.firstOrNull { it.scope != ResourceScope.PLAYER }?.let {
                throw Rejected(ResourceQueryFailure.RESOURCE_SCOPE_MISMATCH, it.key)
            }
            val resources = values(player, null, selected, budget)
            PlayerResourceResult.Available(PlayerResourceSnapshot(context, tick.getInt(engine).toLong(),
                slot.getInt(player), team.getInt(player), resources))
        }

    fun readUnit(engine: Any, context: GameplayContext, query: UnitResourceQuery): UnitResourceResult =
        sample({ reason, key -> UnitResourceResult.Rejected(reason, key) }) { budget ->
            if (!query.valid()) throw Rejected(ResourceQueryFailure.INVALID_ARGUMENT)
            if (query.target.context != context) throw Rejected(ResourceQueryFailure.STALE_CONTEXT)
            var target: Any? = null
            for (candidate in pool.get(null) as Iterable<*>) {
                budget.scan()
                if (candidate != null && actualType.isInstance(candidate) && id.getLong(candidate) == query.target.id) {
                    target = candidate
                    break
                }
            }
            val unit = target ?: throw Rejected(ResourceQueryFailure.NOT_FOUND)
            val isDead = dead.getBoolean(unit)
            if (isDead && !query.includeDead) throw Rejected(ResourceQueryFailure.NOT_FOUND)
            val player = owner.get(unit)
            val resources = values(player, unit, select(query.resourceKeys, budget), budget)
            UnitResourceResult.Available(UnitResourceSnapshot(UnitRef(context, id.getLong(unit)), tick.getInt(engine).toLong(),
                player?.let(slot::getInt), player?.let(team::getInt), isDead, resources))
        }
}
