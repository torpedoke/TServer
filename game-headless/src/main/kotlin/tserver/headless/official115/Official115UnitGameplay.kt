package tserver.headless.official115

import tserver.game.*
import java.util.Collections

/** PC 1.15 的只读单位绑定与无参数 Mod action 编码器。只允许游戏线程调用。 */
internal class Official115UnitGameplay(
    private val loader: ClassLoader,
    private val allowedActions: Set<String>,
    /** 允许宿主生成的 Mod 单位类型（typeKey）；只能命中 Mod 自定义类型。 */
    private val allowedSpawns: Set<String> = emptySet(),
    private val queryLimits: Official115QueryLimits = Official115QueryLimits(),
    private val queryClock: () -> Long = System::nanoTime,
    private val ruleTable: UnitActionRuleTable = UnitActionRuleTable.compile(allowedActions, emptySet()),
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
    private val playerAt = playerType.getMethod("k", Int::class.javaPrimitiveType)
    private val gameType = type("com.corrodinggames.rts.game.i")
    private val controllerField = gameType.getField("cf")
    private val engineTick = gameType.getField("by")
    private val customMetadata = type("com.corrodinggames.rts.game.units.custom.l")
    private val customTypeList = customMetadata.getField("c")
    private val customTypeName = customMetadata.getField("M")
    private val orderType = type("com.corrodinggames.rts.game.units.au")
    private val unitTypeBase = type("com.corrodinggames.rts.game.units.as")
    private val typeDisplayName = unitTypeBase.getMethod("e")
    private val pointCtor = type("android.graphics.PointF")
        .getConstructor(Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
    private val spawnOrder = orderType.getMethod(
        "a", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType, unitTypeBase, Int::class.javaPrimitiveType,
    )
    // Explicit, process-wide escape hatch for isolated test servers only. It bypasses
    // type allowlisting and terminal-player-state checks, not lockstep submission.
    private val uncheckedSpawnTest = System.getenv("TSERVER_UNSAFE_TEST_SPAWN") == "1"
    private val outcomes by lazy { Official115MatchOutcomes(playerType) }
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
    private val networkType = type("com.corrodinggames.rts.gameFramework.j.ad")
    private val commandType = type("com.corrodinggames.rts.gameFramework.e")
    private val enqueue = networkType.getMethod("a", commandType)

    private fun typeKey(target: Any): String = unitType.invoke(target).let { it.javaClass.getMethod("i").invoke(it) as String }
    private fun displayName(target: Any, budget: Official115QueryBudget): String? {
        // 本地化名称是可选呈现，不影响稳定 typeKey。原版资源未就绪时不伪造名称。
        val name = try { typeDisplayName.invoke(unitType.invoke(target)) as? String }
        catch (error: java.lang.reflect.InvocationTargetException) {
            val cause = error.targetException
            if (cause is VirtualMachineError || cause is ThreadDeath) throw cause
            if (cause is InterruptedException) { Thread.currentThread().interrupt(); throw error }
            null
        }
        name?.let(budget::text)
        return name?.takeIf { it.isNotBlank() }
    }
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

    /** 在同一游戏线程采样中聚合；预算耗尽时拒绝整份统计，不返回局部结果。 */
    fun count(engine: Any, context: GameplayContext, query: UnitCountQuery): UnitCountResult {
      return try {
        if (!query.valid()) return UnitCountResult.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        val budget = Official115QueryBudget(queryLimits, queryClock)
        val counts = linkedMapOf<Pair<Int?, String>, Long>()
        val ownerSlots = query.ownerSlots
        for (target in pool.get(null) as Iterable<*>) {
            budget.scan()
            if (target == null || !actual.isInstance(target)) continue
            if (!query.includeDead && dead.getBoolean(target)) continue
            val owner = player.get(target)?.let(slot::getInt)
            if (ownerSlots != null && (owner == null || owner !in ownerSlots)) continue
            val key = typeKey(target)
            budget.text(key)
            if (key !in query.typeKeys) continue
            val group = owner to key
            if (group !in counts && counts.size >= 256) return UnitCountResult.Rejected(UnitGameplayFailure.LIMIT_EXCEEDED)
            counts[group] = (counts[group] ?: 0L) + 1
        }
        budget.checkpoint()
        val tick = (engine.javaClass.getField("bx").get(engine) as Number).toLong()
        UnitCountResult.Available(UnitCountSnapshot(context, tick, Collections.unmodifiableList(
            counts.map { (key, value) -> UnitCount(key.first, key.second, value) })))
      } catch (_: Official115QueryBudgetExceeded) {
          UnitCountResult.Rejected(UnitGameplayFailure.BUDGET_EXCEEDED)
      }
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
                if (query.actions) availableActions(target, budget) else null,
                displayName(target, budget))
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

    private fun authorized(type: String, key: Official115ActionKey): Boolean =
        ruleTable.serverAllows(type, key.id, key.sourceName)

    private fun executable(target: Any, action: Any): Boolean = !dead.getBoolean(target) &&
        customAction.isInstance(action) && action.javaClass.getMethod("e").invoke(action) in noArgumentKinds &&
        action.javaClass.getMethod("b", base).invoke(action, target) == true &&
        action.javaClass.getMethod("a", base, Boolean::class.javaPrimitiveType).invoke(action, target, false) == true

    private fun availableActions(target: Any, budget: Official115QueryBudget): List<String> {
        if (!custom.isInstance(target) || dead.getBoolean(target)) return emptyList()
        val type = typeKey(target)
        val actions = target.javaClass.getMethod("N").invoke(target) as Iterable<*>
        return Collections.unmodifiableList(actions.asSequence().onEach { budget.action() }.filterNotNull().mapNotNull { action ->
            if (!customAction.isInstance(action)) return@mapNotNull null
            val key = Official115ActionKeys.read(action)
            budget.text(key.id)
            budget.text(key.sourceName)
            key.id.takeIf { UnitActionSelector.validId(it) && authorized(type, key) && executable(target, action) }
        }.distinct().toList())
    }

    /** Resolve within this unit's current action table. Ambiguous names/IDs fail closed. */
    private fun resolveAction(target: Any, selector: String, budget: Official115QueryBudget): Any? {
        var selected: Any? = null
        for (action in target.javaClass.getMethod("N").invoke(target) as Iterable<*>) {
            budget.action()
            if (action == null || !customAction.isInstance(action)) continue
            val key = Official115ActionKeys.read(action)
            budget.text(key.id)
            budget.text(key.sourceName)
            if (!UnitActionSelector.matches(selector, key.id, key.sourceName)) continue
            if (selected != null) return null
            selected = action
        }
        val action = selected ?: return null
        val registered = action.javaClass.getMethod("N").invoke(action)
        // The engine's own unit-local lookup is authoritative, including temporary type changes.
        return action.takeIf { target.javaClass.getMethod("a", actionIdType).invoke(target, registered) === action }
    }

    /**
     * 在指定玩家位置生成一个白名单内的 Mod 单位。走官方锁步命令队列（与 action 提交同一条通道），
     * 生成前确认该玩家仍在局内且未失败（未投降 / 未科技失败 / 未被判胜；全灭标记只作为观察事实）。
     */
    fun spawn(engine: Any, network: Any, context: GameplayContext, request: UnitSpawnRequest): UnitSpawnSubmission =
        spawnImpl(engine, network, context, request, null)

    /** Called under the engine's game-thread and member lock, with an exact start-player proof. */
    fun spawnGuarded(engine: Any, network: Any, context: GameplayContext, request: GuardedUnitSpawnRequest,
        expectedPlayer: Any): UnitSpawnSubmission {
        if (!request.valid()) return UnitSpawnSubmission.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        if (request.expectedContext != context) return UnitSpawnSubmission.Rejected(UnitGameplayFailure.STALE_CONTEXT)
        return spawnImpl(engine, network, context,
            UnitSpawnRequest(request.ownerSlot, request.typeKey, request.x, request.y), expectedPlayer)
    }

    private fun spawnImpl(engine: Any, network: Any, context: GameplayContext, request: UnitSpawnRequest,
        expectedPlayer: Any?): UnitSpawnSubmission {
        if (!request.valid()) return UnitSpawnSubmission.Rejected(UnitGameplayFailure.INVALID_ARGUMENT)
        if (!uncheckedSpawnTest && request.typeKey !in allowedSpawns) return UnitSpawnSubmission.Rejected(UnitGameplayFailure.NOT_AUTHORIZED)
        val target = try {
            playerAt.invoke(null, request.ownerSlot)
        } catch (_: Exception) {
            null
        } ?: return UnitSpawnSubmission.Rejected(UnitGameplayFailure.NOT_FOUND)
        if (expectedPlayer != null && target !== expectedPlayer) return UnitSpawnSubmission.Rejected(UnitGameplayFailure.STALE_CONTEXT)
        val state = try {
            outcomes.read(target)
        } catch (_: Exception) {
            return UnitSpawnSubmission.Rejected(UnitGameplayFailure.ENGINE_FAILURE)
        }
        if (!uncheckedSpawnTest && spawnBlockedByPlayerState(state)) {
            return UnitSpawnSubmission.Rejected(UnitGameplayFailure.NOT_AUTHORIZED)
        }
        val metadata = runCatching {
            (customTypeList.get(null) as Iterable<*>).filterNotNull()
                .firstOrNull { customTypeName.get(it) == request.typeKey }
        }.getOrNull() ?: return UnitSpawnSubmission.Rejected(UnitGameplayFailure.NOT_FOUND)
        return submitSpawnCommand(context, prepare = {
            val controller = controllerField.get(engine)
            val command = controller.javaClass.getMethod("b").invoke(controller)
            commandType.getField("i").set(command, target)
            commandType.getField("d").setInt(command, engineTick.getInt(engine))
            commandType.getField("r").setBoolean(command, true)
            commandType.getField("u").setInt(command, SPAWN_COMMAND_CODE)
            commandType.getField("l").set(command, pointCtor.newInstance(request.x.toFloat(), request.y.toFloat()))
            val order = orderType.getConstructor().newInstance()
            commandType.getField("j").set(command, order)
            spawnOrder.invoke(order, request.x.toFloat(), request.y.toFloat(), metadata, 1)
            command
        }, enqueue = { command -> enqueue.invoke(network, command) }, targetTick = { command ->
            commandType.getField("c").getInt(command).toLong()
        })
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
        if (!UnitActionSelector.valid(request.actionId)) return reject(UnitGameplayFailure.INVALID_ARGUMENT)
        val target = (pool.get(null) as Iterable<*>).asSequence().onEach { budget.scan() }
            .filterNotNull().filter(actual::isInstance).firstOrNull { id.getLong(it) == request.target.id }
            ?: return reject(UnitGameplayFailure.NOT_FOUND)
        if (!custom.isInstance(target)) return reject(UnitGameplayFailure.NOT_AUTHORIZED)
        val type = typeKey(target)
        if (!ruleTable.hasServerActions(type)) return reject(UnitGameplayFailure.NOT_AUTHORIZED)
        val action = resolveAction(target, request.actionId, budget)
            ?: return reject(UnitGameplayFailure.ACTION_UNAVAILABLE)
        val key = Official115ActionKeys.read(action)
        if (!UnitActionSelector.validId(key.id) || !authorized(type, key)) return reject(UnitGameplayFailure.NOT_AUTHORIZED)
        if (!executable(target, action)) return reject(UnitGameplayFailure.ACTION_UNAVAILABLE)
        val owner = player.get(target) ?: return reject(UnitGameplayFailure.ACTION_UNAVAILABLE)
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

    private companion object {
        /** 官方 Command.u 的“系统生成单位”分支（引擎日志：system command spawn）。 */
        const val SPAWN_COMMAND_CODE = 5
    }
}

/** G/wipedOut is an observed engine fact, not a spawn authorization rule. */
internal fun spawnBlockedByPlayerState(state: tserver.game.PlayerMatchState): Boolean =
    state.victory || state.defeatedByTech || state.surrendered
