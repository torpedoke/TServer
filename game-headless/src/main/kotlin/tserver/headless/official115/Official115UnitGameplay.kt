package tserver.headless.official115

import tserver.game.*
import java.util.Collections

/** PC 1.15 的只读单位绑定与无参数 Mod action 编码器。只允许游戏线程调用。 */
internal class Official115UnitGameplay(
    private val loader: ClassLoader,
    private val allowedActions: Set<String>,
    private val queryLimits: Official115QueryLimits = Official115QueryLimits(),
    private val queryClock: () -> Long = System::nanoTime,
) {
    private fun type(name: String) = Class.forName(name, false, loader)
    private fun field(owner: Class<*>, name: String) = owner.getDeclaredField(name).apply { check(trySetAccessible()) }
    private val base = type("com.corrodinggames.rts.game.units.am")
    private val actual = type("com.corrodinggames.rts.game.units.y")
    private val custom = type("com.corrodinggames.rts.game.units.custom.j")
    private val marker = type("com.corrodinggames.rts.game.units.t")
    private val customAction = type("com.corrodinggames.rts.game.units.custom.a.g")
    private val noArgumentKinds = type("com.corrodinggames.rts.game.units.a.u").let {
        setOf(it.getField("a").get(null), it.getField("c").get(null))
    }
    private val gameObject = type("com.corrodinggames.rts.gameFramework.w")
    private val pool = field(base, "bE")
    private val id = field(gameObject, "eh")
    private val player = field(base, "bX")
    private val hp = field(base, "cu")
    private val maxHp = field(base, "cv")
    private val x = field(gameObject, "eo")
    private val y = field(gameObject, "ep")
    private val dead = field(base, "bV")
    private val memory = field(base, "bw")
    private val unitType = base.getMethod("r")
    private val playerType = type("com.corrodinggames.rts.game.n")
    private val slot = field(playerType, "k")
    private val team = field(playerType, "r")
    private val tagElements = field(type("com.corrodinggames.rts.game.units.custom.h"), "a")
    private val tagName = field(type("com.corrodinggames.rts.game.units.custom.g"), "a")
    private val declaredTags = field(type("com.corrodinggames.rts.game.units.custom.l"), "O")
    private val scope = type("com.corrodinggames.rts.game.units.custom.logicBooleans.VariableScope")
    private val names = field(scope, "variableNames")
    private val data = field(scope, "variableData")
    private val dataNull by lazy { scope.getField("variableDataNull").get(null) }
    private val nameId = type("com.corrodinggames.rts.game.units.custom.logicBooleans.VariableScope\$VariableName").getMethod("getId")
    private val dataType = type("com.corrodinggames.rts.game.units.custom.logicBooleans.VariableScope\$VariableData")
    private val returnType = dataType.getMethod("getReturnType")
    private val number = dataType.getMethod("readNumber", actual)
    private val bool = dataType.getMethod("read", actual)
    private val string = dataType.getMethod("readString", actual)
    private val unit = type("com.corrodinggames.rts.game.units.custom.logicBooleans.VariableScope\$VariableDataUnit").getMethod("readUnit", actual)
    private val actionIdType = type("com.corrodinggames.rts.game.units.a.c")
    private val actionId = actionIdType.getMethod("a", String::class.java)
    private val actionKey = actionIdType.getMethod("a")
    private val networkType = type("com.corrodinggames.rts.gameFramework.j.ad")
    private val commandType = type("com.corrodinggames.rts.gameFramework.e")
    private val enqueue = networkType.getMethod("a", commandType)

    private fun typeKey(target: Any): String = unitType.invoke(target).let { it.javaClass.getMethod("i").invoke(it) as String }
    private fun tags(value: Any?, budget: Official115QueryBudget): Set<String> {
        if (value == null) return emptySet()
        val result = linkedSetOf<String>()
        for (entry in tagElements.get(value) as Array<*>) {
            budget.tag()
            val name = tagName.get(entry) as String
            budget.text(name)
            result += name
        }
        return Collections.unmodifiableSet(result)
    }

    fun read(engine: Any, context: GameplayContext, query: UnitQuery): UnitQueryResult = try {
        readWithinBudget(engine, context, query, Official115QueryBudget(queryLimits, queryClock))
    } catch (_: Official115QueryBudgetExceeded) {
        UnitQueryResult.Rejected(UnitGameplayFailure.BUDGET_EXCEEDED)
    }

    private fun readWithinBudget(engine: Any, context: GameplayContext, query: UnitQuery, budget: Official115QueryBudget): UnitQueryResult {
        if (!query.valid()) return UnitQueryResult.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        val selected = arrayListOf<Any>()
        for (target in pool.get(null) as Iterable<*>) {
            budget.scan()
            if (target == null || !actual.isInstance(target)) continue
            if (query.unitId != null && id.getLong(target) != query.unitId) continue
            if ((!query.includeDead && dead.getBoolean(target)) ||
                (query.ownerSlot != null && player.get(target)?.let(slot::getInt) != query.ownerSlot)) continue
            if (query.typeKey != null) {
                val key = typeKey(target)
                budget.text(key)
                if (key != query.typeKey) continue
            }
            selected += target
            if (selected.size > query.limit) return UnitQueryResult.Rejected(UnitGameplayFailure.LIMIT_EXCEEDED)
            if (query.unitId != null) break
        }
        val result = selected.map { target ->
            budget.unit()
            val owner = player.get(target)
            val customUnit = custom.isInstance(target)
            val key = typeKey(target)
            budget.text(key)
            UnitView(UnitRef(context, id.getLong(target)), key, owner?.let(slot::getInt), owner?.let(team::getInt),
                (hp.get(target) as Number).toDouble(), (maxHp.get(target) as Number).toDouble(),
                (x.get(target) as Number).toDouble(), (y.get(target) as Number).toDouble(), dead.getBoolean(target),
                if (query.tags && customUnit) tags(target.javaClass.getMethod("de").invoke(target), budget) else null,
                if (query.tags && customUnit) tags(declaredTags.get(target.javaClass.getField("x").get(target)), budget) else null,
                if (query.memory) readMemory(target, context, query.memoryKeys, budget) else null,
                if (query.actions) availableActions(target, budget) else null)
        }
        budget.checkpoint()
        val tick = (engine.javaClass.getField("bx").get(engine) as Number).toLong()
        return UnitQueryResult.Available(UnitSnapshot(context, tick, Collections.unmodifiableList(result)))
    }

    private fun readMemory(target: Any, context: GameplayContext, projection: Set<String>?, budget: Official115QueryBudget): Map<String, UnitMemoryValue> {
        val value = memory.get(target) ?: return emptyMap()
        val keys = names.get(value) as Array<*>
        val values = data.get(value) as Array<*>
        check(keys.size == values.size) { "Memory key/value shape mismatch" }
        val result = linkedMapOf<String, UnitMemoryValue>()
        for (index in keys.indices) {
            budget.memoryEntry()
            val key = nameId.invoke(keys[index]) as String
            budget.text(key)
            if (projection != null && key !in projection) continue
            val datum = values[index] ?: dataNull
            val kind = returnType.invoke(datum).toString()
            val entry = if (datum === dataNull) UnitMemoryValue.Missing else when (kind) {
                "number" -> UnitMemoryValue.Number((number.invoke(datum, target) as Number).toDouble())
                "bool" -> UnitMemoryValue.Bool(bool.invoke(datum, target) as Boolean)
                "string" -> (string.invoke(datum, target) as String?).let { budget.text(it); UnitMemoryValue.Text(it) }
                "unit" -> unit.invoke(datum, target).let { referenced ->
                    if (referenced != null && marker.isInstance(referenced)) UnitMemoryValue.Unsupported("unit-marker")
                    else UnitMemoryValue.Unit(referenced?.let { UnitRef(context, id.getLong(it)) })
                }
                else -> UnitMemoryValue.Unsupported(kind)
            }
            result[key] = entry
        }
        return Collections.unmodifiableMap(result)
    }

    private fun availableActions(target: Any, budget: Official115QueryBudget): List<String> {
        if (!custom.isInstance(target) || dead.getBoolean(target)) return emptyList()
        val type = typeKey(target)
        val actions = target.javaClass.getMethod("N").invoke(target) as Iterable<*>
        return Collections.unmodifiableList(actions.asSequence().onEach { budget.action() }.filterNotNull().mapNotNull { action ->
            val key = actionKey.invoke(action.javaClass.getMethod("N").invoke(action)) as String
            budget.text(key)
            key.takeIf { "$type/$it" in allowedActions && it.startsWith("c") &&
                customAction.isInstance(action) && action.javaClass.getMethod("e").invoke(action) in noArgumentKinds &&
                action.javaClass.getMethod("b", base).invoke(action, target) == true &&
                action.javaClass.getMethod("a", base, Boolean::class.javaPrimitiveType).invoke(action, target, false) == true }
        }.distinct().toList())
    }

    fun submit(engine: Any, network: Any, context: GameplayContext, request: UnitActionRequest): UnitActionSubmission = try {
        submitWithinBudget(engine, network, context, request, Official115QueryBudget(queryLimits, queryClock))
    } catch (_: Official115QueryBudgetExceeded) {
        UnitActionSubmission.Rejected(UnitGameplayFailure.BUDGET_EXCEEDED)
    }

    private fun submitWithinBudget(engine: Any, network: Any, context: GameplayContext, request: UnitActionRequest,
        budget: Official115QueryBudget): UnitActionSubmission {
        fun reject(reason: UnitGameplayFailure) = UnitActionSubmission.Rejected(reason)
        if (request.target.context != context) return reject(UnitGameplayFailure.STALE_CONTEXT)
        if (!request.actionId.matches(Regex("c[A-Za-z0-9_.:-]{1,128}"))) return reject(UnitGameplayFailure.INVALID_ARGUMENT)
        val target = (pool.get(null) as Iterable<*>).asSequence().onEach { budget.scan() }
            .filterNotNull().filter(actual::isInstance).firstOrNull { id.getLong(it) == request.target.id }
            ?: return reject(UnitGameplayFailure.NOT_FOUND)
        if (!custom.isInstance(target) || "${typeKey(target)}/${request.actionId}" !in allowedActions) {
            return reject(UnitGameplayFailure.NOT_AUTHORIZED)
        }
        if (request.actionId !in availableActions(target, budget)) return reject(UnitGameplayFailure.ACTION_UNAVAILABLE)
        val owner = player.get(target) ?: return reject(UnitGameplayFailure.ACTION_UNAVAILABLE)
        val action = target.javaClass.getMethod("a", actionIdType).invoke(target, actionId.invoke(null, request.actionId))
            ?: return reject(UnitGameplayFailure.ACTION_UNAVAILABLE)
        val registered = action.javaClass.getMethod("N").invoke(action)
        // b() 不自动入队；b(Player) 会排队，不能与 NetworkEngine.a(Command) 叠加。
        val controller = engine.javaClass.getField("cf").get(engine)
        val command = controller.javaClass.getMethod("b").invoke(controller)
        commandType.getField("i").set(command, owner)
        commandType.getField("d").setInt(command, engine.javaClass.getField("by").getInt(engine))
        commandType.getMethod("a", actionIdType).invoke(command, registered)
        commandType.getMethod("a", actual).invoke(command, target)
        budget.checkpoint() // 入队前最后检查；入队后不再返回预算拒绝。
        enqueue.invoke(network, command)
        return UnitActionSubmission.Queued(context, commandType.getField("c").getInt(command).toLong())
    }
}
