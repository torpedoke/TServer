package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import sun.misc.Unsafe
import tserver.game.*
import java.nio.file.Files
import java.nio.file.Path
import java.lang.reflect.Array as ReflectArray

/** Isolated official classes only: no sockets, simulation loop, client or production-world mutation. */
class Official115ActionMappingTest {
    private val context = GameplayContext(SessionId("action-mapping"), MatchGeneration(1), SimulationEpoch(0))

    private class Fixture(val loader: Official115ClassLoader) {
        private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        fun type(name: String): Class<*> = Class.forName(name, false, loader)
        val base = type("com.corrodinggames.rts.game.units.am")
        val custom = type("com.corrodinggames.rts.game.units.custom.j")
        private val metadata = type("com.corrodinggames.rts.game.units.custom.l")
        private val actionDefinition = type("com.corrodinggames.rts.game.units.custom.a.d")
        private val customAction = type("com.corrodinggames.rts.game.units.custom.a.g")
        private val actionId = type("com.corrodinggames.rts.game.units.a.c")
        private val commandType = type("com.corrodinggames.rts.gameFramework.e")
        private val gameObject = type("com.corrodinggames.rts.gameFramework.w")
        val engine: Any
        val network: Any
        val controller: Any
        private val pool: MutableCollection<Any>

        init {
            val game = type("com.corrodinggames.rts.game.i")
            engine = unsafe.allocateInstance(game)
            type("com.corrodinggames.rts.gameFramework.l").getDeclaredField("al").apply { isAccessible = true }.set(null, engine)
            controller = type("com.corrodinggames.rts.gameFramework.c").getConstructor().newInstance()
            game.getField("cf").set(engine, controller)
            game.getField("by").setInt(engine, 42)
            game.getField("bx").setInt(engine, 42)
            network = unsafe.allocateInstance(type("com.corrodinggames.rts.gameFramework.j.ad"))
            network.javaClass.getField("X").setInt(network, 88)
            game.getField("bX").set(engine, network)
            @Suppress("UNCHECKED_CAST")
            pool = base.getField("bE").get(null) as MutableCollection<Any>
            pool.clear()
            @Suppress("UNCHECKED_CAST")
            (metadata.getField("d").get(null) as MutableCollection<Any>).clear()
        }

        fun action(name: String, ordinal: Int = 0, convertTo: String? = null, explicit: String? = null): Any {
            val definition = actionDefinition.getConstructor().newInstance()
            actionDefinition.getField("a").setInt(definition, ordinal)
            actionDefinition.getField("b").set(definition, explicit)
            actionDefinition.getField("c").set(definition, name)
            actionDefinition.getField("k").set(definition, convertTo)
            val price = type("com.corrodinggames.rts.game.units.custom.d.b")
            actionDefinition.getField("q").set(definition, price.getField("a").get(null))
            return customAction.getConstructor(actionDefinition, type("com.corrodinggames.rts.game.units.custom.v"))
                .newInstance(definition, null)
        }

        fun unit(name: String, id: Long, actions: List<Any>): Any {
            val meta = metadata.getConstructor().newInstance()
            metadata.getField("M").set(meta, name)
            metadata.getField("cl").setInt(meta, 1)
            val holderType = type("com.corrodinggames.rts.game.units.at")
            val holders = ReflectArray.newInstance(holderType, 3)
            for (index in 0..2) {
                val holder = holderType.getConstructor().newInstance()
                holderType.getField("a").set(holder, java.util.ArrayList(actions))
                ReflectArray.set(holders, index, holder)
            }
            metadata.getDeclaredField("gn").apply { isAccessible = true }.set(meta, holders)
            val unit = unsafe.allocateInstance(custom)
            custom.getField("x").set(unit, meta)
            gameObject.getField("eh").setLong(unit, id)
            base.getField("cu").setFloat(unit, 20f)
            base.getField("cv").setFloat(unit, 20f)
            val owner = unsafe.allocateInstance(type("com.corrodinggames.rts.game.e"))
            base.getField("bX").set(unit, owner)
            pool.add(unit)
            return unit
        }

        fun addMetadataToEnabled(type: Any) {
            @Suppress("UNCHECKED_CAST")
            val enabled = metadata.getField("d").get(null) as MutableCollection<Any>
            enabled.add(type)
        }

        fun waypointCommand(unitIds: List<Long>, id: String, inRange: Boolean = false): Any {
            val command = command(unitIds, "-1")
            val waypointType = type("com.corrodinggames.rts.game.units.au")
            val waypoint = waypointType.getConstructor().newInstance()
            val kind = type("com.corrodinggames.rts.game.units.av")
            waypointType.getDeclaredField("a").apply { isAccessible = true }.set(waypoint,
                kind.getField(if (inRange) "p" else "o").get(null))
            waypointType.getDeclaredField("c").apply { isAccessible = true }.set(waypoint,
                actionId.getMethod("a", String::class.java).invoke(null, id))
            commandType.getField("j").set(command, waypoint)
            return command
        }

        fun command(unitIds: List<Long>, id: String): Any {
            val command = commandType.getConstructor(controller.javaClass).newInstance(controller)
            commandType.getField("k").set(command, actionId.getMethod("a", String::class.java).invoke(null, id))
            @Suppress("UNCHECKED_CAST")
            val pending = commandType.getDeclaredField("A").apply { isAccessible = true }.get(command) as MutableCollection<Any>
            pending.addAll(unitIds)
            return command
        }

        fun nativeQueue(unit: Any): Any {
            val queueType = type("com.corrodinggames.rts.game.units.d.k")
            val queue = queueType.getConstructor(type("com.corrodinggames.rts.game.units.y")).newInstance(unit)
            custom.getDeclaredField("dL").apply { isAccessible = true }.set(unit, queue)
            return queue
        }

        fun nativeQueueAdd(queue: Any, action: Any, predicted: Boolean): Any =
            queue.javaClass.getMethod("a", type("com.corrodinggames.rts.game.units.a.w"), Boolean::class.javaPrimitiveType)
                .invoke(queue, action, predicted)

        fun nativeQueueItems(queue: Any, predicted: Boolean): List<*> = queue.javaClass
            .getDeclaredField(if (predicted) "d" else "c").apply { isAccessible = true }.get(queue) as List<*>

        fun queued(): List<*> = controller.javaClass.getField("b").get(controller) as List<*>
        fun snapshotActions(allowed: Set<String>, id: Long): List<String> {
            val result = Official115UnitGameplay(loader, allowed, queryClock = { 0 }).read(engine,
                GameplayContext(SessionId("action-mapping"), MatchGeneration(1), SimulationEpoch(0)),
                UnitQuery(unitId = id, actions = true, limit = 1))
            return (result as UnitQueryResult.Available).snapshot.units.single().actionIds!!
        }
    }

    private fun withFixture(test: (Fixture) -> Unit) {
        val dir = System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of)
        assumeTrue(dir != null && Files.isRegularFile(dir.resolve("game-lib.jar")), "Needs official 1.15 fixture")
        Official115ClassLoader.open(requireNotNull(dir), patchRegistrationChecksum = false).use { loader -> test(Fixture(loader)) }
    }

    @Test fun readsNativeDisplayNameWithoutReplacingTheStableTypeKey() = withFixture { f ->
        val unit = f.unit("actiontor", 243, emptyList())
        val metadata = f.base.getMethod("r").invoke(unit)
        val language = f.type("com.corrodinggames.rts.gameFramework.h.a")
        metadata.javaClass.getDeclaredField("gj").apply { isAccessible = true }.setInt(metadata, language.getField("c").getInt(null))
        metadata.javaClass.getDeclaredField("gk").apply { isAccessible = true }.set(metadata, "测试基地车")
        val result = Official115UnitGameplay(f.loader, emptySet(), queryClock = { 0 }).read(f.engine, context, UnitQuery(unitId = 243))
        val view = (result as UnitQueryResult.Available).snapshot.units.single()
        assertEquals("actiontor", view.typeKey)
        assertEquals("测试基地车", view.displayName)
    }

    @Test fun readsOfficialGeneratedAndExplicitIdsWithoutReimplementingTheGenerator() = withFixture { f ->
        assertEquals(Official115ActionKey("_0", "撤离233666"), Official115ActionKeys.read(f.action("撤离233666")))
        assertEquals(Official115ActionKey("tank_7", "convert"), Official115ActionKeys.read(f.action("convert", 7, "tank")))
        assertEquals(Official115ActionKey("csw3", "deploy"), Official115ActionKeys.read(f.action("deploy", 4, explicit = "csw3")))
    }

    @Test fun readsAuthorizedNativeIdAndSubmitsNamedActionThroughOfficialQueue() = withFixture { f ->
        f.unit("actiontor", 243, listOf(f.action("撤离233666")))
        val allowed = setOf("actiontor/action:撤离233666")
        assertEquals(listOf("_0"), f.snapshotActions(allowed, 243))
        assertTrue(f.snapshotActions(emptySet(), 243).isEmpty())
        val core = Official115UnitGameplay(f.loader, allowed, queryClock = { 0 })
        val result = core.submit(f.engine, f.network, context, UnitActionRequest(UnitRef(context, 243), "action:撤离233666"))
        assertEquals(UnitActionSubmission.Queued(context, 88), result)
        val command = f.queued().single()!!
        val registered = command.javaClass.getField("k").get(command)
        assertEquals("_0", registered.javaClass.getMethod("a").invoke(registered))
        assertEquals(listOf("_0"), f.snapshotActions(allowed, 243))
        assertEquals(20f, f.base.getField("cu").getFloat((f.base.getField("bE").get(null) as List<*>).single()))
    }

    @Test fun mappingNeverBypassesTypeWhitelistStaleContextOrNativeAvailability() = withFixture { f ->
        val action = f.action("撤离233666")
        f.unit("actiontor", 243, listOf(action))
        val otherCore = Official115UnitGameplay(f.loader, setOf("other/action:撤离233666"), queryClock = { 0 })
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.NOT_AUTHORIZED),
            otherCore.submit(f.engine, f.network, context, UnitActionRequest(UnitRef(context, 243), "_0")))
        val core = Official115UnitGameplay(f.loader, setOf("actiontor/action:撤离233666"), queryClock = { 0 })
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.STALE_CONTEXT),
            core.submit(f.engine, f.network, context, UnitActionRequest(UnitRef(context.copy(epoch = SimulationEpoch(1)), 243), "action:撤离233666")))
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.ACTION_UNAVAILABLE),
            core.submit(f.engine, f.network, context, UnitActionRequest(UnitRef(context, 243), "action:missing")))
        val def = action.javaClass.getField("a").get(action)
        val kinds = f.type("com.corrodinggames.rts.game.units.a.u")
        val targeted = (kinds.enumConstants as Array<*>).first { it != kinds.getField("a").get(null) && it != kinds.getField("c").get(null) }
        def.javaClass.getField("j").set(def, targeted)
        assertTrue(f.snapshotActions(setOf("actiontor/action:撤离233666"), 243).isEmpty())
        assertEquals(UnitActionSubmission.Rejected(UnitGameplayFailure.ACTION_UNAVAILABLE),
            core.submit(f.engine, f.network, context, UnitActionRequest(UnitRef(context, 243), "_0")))
        assertTrue(f.queued().isEmpty())
    }

    @Test fun directCancelAndWaypointCarriersSharePolicyWithoutMutatingCommands() = withFixture { f ->
        val unit = f.unit("actiontor", 243, listOf(f.action("withdraw"), f.action("ordinary", 1)))
        f.unit("other", 244, listOf(f.action("ordinary")))
        val rules = UnitActionRuleTable.compile(setOf("actiontor/action:withdraw"), setOf("actiontor/action:withdraw"))
        Official115ClientActions.register(f.loader, rules)
        val cancel = f.command(listOf(243), "_0")
        cancel.javaClass.getField("g").setBoolean(cancel, true)
        assertFalse(Official115ClientActions.validate(cancel))
        val direct = f.waypointCommand(listOf(243), "_0")
        val ranged = f.waypointCommand(listOf(243), "_0", inRange = true)
        assertFalse(Official115ClientActions.validate(direct))
        assertFalse(Official115ClientActions.validate(ranged))
        assertTrue(Official115ClientActions.validate(f.waypointCommand(listOf(244), "_0")))
        assertTrue(Official115ClientActions.validate(f.command(listOf(243), "_1")))
        val ping = f.type("com.corrodinggames.rts.game.units.a.j").getConstructor().newInstance()
        val pingId = ping.javaClass.getMethod("N").invoke(ping).let { it.javaClass.getMethod("a").invoke(it) as String }
        assertTrue(Official115ClientActions.validate(f.command(emptyList(), pingId)), "Global map ping must keep working")
        val movement = f.command(listOf(243), "-1")
        movement.javaClass.getMethod("a", Float::class.javaPrimitiveType, Float::class.javaPrimitiveType)
            .invoke(movement, 5f, 6f)
        assertTrue(Official115ClientActions.validate(movement), "Ordinary movement must keep original validation")
        val mixed = f.waypointCommand(listOf(244, 243), "_0")
        assertFalse(Official115ClientActions.validate(mixed))
        assertEquals(listOf(244L, 243L), mixed.javaClass.getDeclaredField("A").apply { isAccessible = true }.get(mixed))
        val policy = (Official115ClientActions.snapshot(f.loader, context) as UnitActionRulesResult.Available).snapshot
        assertEquals(4L, policy.deniedClientCommands)
        assertEquals(0L, policy.failedClientChecks)
        val core = Official115UnitGameplay(f.loader, emptySet(), queryClock = { 0 }, ruleTable = rules)
        assertEquals(UnitActionSubmission.Queued(context, 88), core.submit(f.engine, f.network, context,
            UnitActionRequest(UnitRef(context, 243), "action:withdraw")))
        assertEquals(20f, f.base.getField("cu").getFloat(unit))
    }

    @Test fun invalidDirectReferencesFailClosedAndMissingPublicationDoesNotOpenRoom() = withFixture { f ->
        f.unit("actiontor", 243, listOf(f.action("withdraw")))
        Official115ClientActions.register(f.loader, setOf("actiontor/action:withdraw"))
        assertFalse(Official115ClientActions.validate(f.command(listOf(9999), "_0")))
        assertFalse(Official115ClientActions.validate(f.command(emptyList(), "_0")))
        assertFalse(Official115ClientActions.validate(f.command(listOf(243), "_9")))
        val broken = f.waypointCommand(listOf(243), "_0")
        val waypoint = broken.javaClass.getField("j").get(broken)
        waypoint.javaClass.getDeclaredField("c").apply { isAccessible = true }.set(waypoint, null)
        assertFalse(Official115ClientActions.validate(broken))
        val snapshot = (Official115ClientActions.snapshot(f.loader, context) as UnitActionRulesResult.Available).snapshot
        assertEquals(0L, snapshot.deniedClientCommands)
        assertEquals(4L, snapshot.failedClientChecks)
        Official115ClientActions.unregister(f.loader)
        assertFalse(Official115ClientActions.validate(f.command(listOf(243), "_0")))
        assertEquals(UnitActionRulesResult.Rejected(UnitGameplayFailure.ENGINE_FAILURE),
            Official115ClientActions.snapshot(f.loader, context))
    }

    @Test fun malformedAndDuplicateCarriersRemainBoundedAndNeverExecuteEffects() = withFixture { f ->
        f.unit("actiontor", 243, listOf(f.action("withdraw")))
        Official115ClientActions.register(f.loader, setOf("actiontor/action:withdraw"))
        assertFalse(Official115ClientActions.validate(f.command(listOf(243), "x".repeat(130))))
        assertFalse(Official115ClientActions.validate(f.command(listOf(243), "bad\nID")))
        val waypoint = f.waypointCommand(listOf(243), "_0")
        val registered = f.command(listOf(243), "_0").let { it.javaClass.getField("k").get(it) }
        waypoint.javaClass.getField("k").set(waypoint, registered)
        assertEquals(1, Official115ClientCommandActions.read(waypoint, Official115QueryBudget(clock = { 0 })).size)
        assertFalse(Official115ClientActions.validate(waypoint))
        val malformed = f.command(listOf(243), "_0")
        assertThrows(Official115QueryBudgetExceeded::class.java) {
            Official115ClientCommandActions.read(malformed, Official115QueryBudget(Official115QueryLimits(actions = 1),
                clock = { 0L }).apply { action() })
        }
        assertTrue(f.queued().isEmpty())
    }

    @Test fun ruleBindingChecksActualDefinitionsButDoesNotRequireHiddenActionsToBeVisible() = withFixture { f ->
        val hidden = f.action("hidden", 1)
        val definition = hidden.javaClass.getField("a").get(hidden)
        definition.javaClass.getField("v").set(definition,
            f.type("com.corrodinggames.rts.game.units.custom.logicBooleans.LogicBoolean").getField("falseBoolean").get(null))
        val unit = f.unit("actiontor", 243, listOf(f.action("withdraw"), hidden))
        val metadata = f.custom.getField("x").get(unit)
        f.addMetadataToEnabled(metadata)
        Official115ActionRuleBindings.validate(f.loader,
            UnitActionRuleTable.compile(setOf("actiontor/action:hidden"), setOf("actiontor/action:withdraw")))
        assertThrows(IllegalStateException::class.java) { Official115ActionRuleBindings.validate(f.loader,
            UnitActionRuleTable.compile(emptySet(), setOf("actiontor/action:missing"))) }
        assertThrows(IllegalStateException::class.java) { Official115ActionRuleBindings.validate(f.loader,
            UnitActionRuleTable.compile(emptySet(), setOf("other/action:withdraw"))) }
    }

    @Test fun namedClientProtectionDoesNotBlockSameGeneratedIdOnAnotherType() = withFixture { f ->
        f.unit("actiontor", 243, listOf(f.action("撤离233666")))
        f.unit("other", 244, listOf(f.action("ordinary")))
        Official115ClientActions.register(f.loader, setOf("actiontor/action:撤离233666"))
        assertFalse(Official115ClientActions.validate(f.command(listOf(243), "_0")))
        assertTrue(Official115ClientActions.validate(f.command(listOf(244), "_0")))
        assertFalse(Official115ClientActions.validate(f.command(listOf(244, 243), "_0")))
        assertFalse(Official115ClientActions.validate(f.command(listOf(9999), "_0")))
        assertEquals(3L, Official115ClientActions.rejected(f.loader))
    }
    @Test fun rejectingAClientActionDoesNotReconcileItsAlreadyCreatedNativePrediction() = withFixture { f ->
        val action1 = f.action("withdraw1", 0)
        val action2 = f.action("withdraw2", 1)
        val unit = f.unit("actiontor", 243, listOf(action1, action2))
        val queue = f.nativeQueue(unit)
        val existing = f.nativeQueueAdd(queue, action1, predicted = false)
        val pending = f.nativeQueueAdd(queue, action2, predicted = true)
        val command = f.command(listOf(243), "_1")
        Official115ClientActions.register(f.loader, setOf("actiontor/action:withdraw2"))
        // Prime isolated loader reflection before measuring the published-rule rejection;
        // the production 20 ms deadline remains intact and validation executes no action.
        Official115ClientActions.validate(command)
        Official115ClientActions.register(f.loader, setOf("actiontor/action:withdraw2"))

        assertFalse(Official115ClientActions.validate(command))
        val rules = (Official115ClientActions.snapshot(f.loader, context) as UnitActionRulesResult.Available).snapshot
        assertEquals(1L, rules.deniedClientCommands)
        assertEquals(0L, rules.failedClientChecks)
        assertEquals(listOf(existing), f.nativeQueueItems(queue, predicted = false))
        assertEquals(listOf(pending), f.nativeQueueItems(queue, predicted = true))

        // This is the original prediction-only hook, not a server-side repair or a cancel command.
        f.custom.getMethod("a", f.type("com.corrodinggames.rts.game.units.a.s")).invoke(unit, action2)
        assertTrue(f.nativeQueueItems(queue, predicted = true).isEmpty())
        assertEquals(listOf(existing), f.nativeQueueItems(queue, predicted = false))
    }

    @Test fun ordinaryNativeCancelCanRemoveAnExistingAuthorizedQueueWithTheSameActionId() = withFixture { f ->
        val action = f.action("withdraw")
        val unit = f.unit("actiontor", 243, listOf(action))
        val queue = f.nativeQueue(unit)
        val existing = f.nativeQueueAdd(queue, action, predicted = false)
        f.nativeQueueAdd(queue, action, predicted = true)
        f.custom.getMethod("a", f.type("com.corrodinggames.rts.game.units.a.s")).invoke(unit, action)
        assertTrue(f.nativeQueueItems(queue, predicted = true).isEmpty())

        // The real cancel branch removes the last matching real item; it is not reject-only feedback.
        val removed = queue.javaClass.getMethod("b", f.type("com.corrodinggames.rts.game.units.a.w"),
            Boolean::class.javaPrimitiveType).invoke(queue, action, false)
        assertSame(existing, removed)
        assertTrue(f.nativeQueueItems(queue, predicted = false).isEmpty())
    }

    @Test fun canPlayerCancelFalseAllowsPredictionReconciliationWithoutTouchingAnExistingRealQueue() = withFixture { f ->
        val action = f.action("withdraw")
        val definition = action.javaClass.getField("a").get(action)
        definition.javaClass.getField("M").setBoolean(definition, false)
        val unit = f.unit("actiontor", 243, listOf(action))
        val queue = f.nativeQueue(unit)
        val existing = f.nativeQueueAdd(queue, action, predicted = false)
        f.nativeQueueAdd(queue, action, predicted = true)

        f.custom.getMethod("a", f.type("com.corrodinggames.rts.game.units.a.s")).invoke(unit, action)
        f.custom.getMethod("a", f.type("com.corrodinggames.rts.game.units.a.s"),
            Boolean::class.javaPrimitiveType).invoke(unit, action, true)
        assertTrue(f.nativeQueueItems(queue, predicted = true).isEmpty())
        assertEquals(listOf(existing), f.nativeQueueItems(queue, predicted = false))
    }

}
