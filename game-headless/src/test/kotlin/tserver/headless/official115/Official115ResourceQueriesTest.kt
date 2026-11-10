package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import tserver.game.*
import sun.misc.Unsafe
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path

/** 同版官方类隔离 fixture；Unsafe 仅用于测试，不初始化/连接真实房间，不证明联机验收。 */
class Official115ResourceQueriesTest {
    private val context = GameplayContext(SessionId("resources"), MatchGeneration(1), SimulationEpoch(0))
    private class Fixture(val loader: Official115ClassLoader) {
        private val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
        fun type(name: String): Class<*> = Class.forName("com.corrodinggames.rts.$name", false, loader)
        fun field(t: Class<*>, name: String) = t.getDeclaredField(name).apply { isAccessible = true }
        val playerType = type("game.n")
        val unitType = type("game.units.am")
        val resourceType = type("game.units.custom.e.a")
        val containerType = type("game.units.custom.e.f")
        val engine = unsafe.allocateInstance(type("game.i")).also {
            type("gameFramework.l").getDeclaredField("al").apply { isAccessible = true }.set(null, it)
            type("game.i").getField("by").setInt(it, 42)
        }
        private val metadataType = type("game.units.custom.l")
        val metadata = metadataType.getConstructor().newInstance()
        val players: List<Any>
        val units: List<Any>
        val pool: MutableCollection<Any>
        val global: Any
        val local: Any
        init {
            type("game.i").getField("bx").setInt(engine, 42)
            @Suppress("UNCHECKED_CAST")
            pool = unitType.getField("bE").get(null) as MutableCollection<Any>
            pool.clear()
            @Suppress("UNCHECKED_CAST")
            (metadataType.getField("d").get(null) as MutableCollection<Any>).apply { clear(); add(metadata) }
            global = define("坦克", true)
            local = define("cargo", false)
            define("zero", true)
            players = (0..1).map { slot ->
                unsafe.allocateInstance(type("game.e")).also {
                    playerType.getField("k").setInt(it, slot)
                    playerType.getField("r").setInt(it, 7)
                    playerType.getField("o").setDouble(it, 1234.5 + slot)
                    field(playerType, "al").set(it, containerType.getConstructor().newInstance())
                }
            }
            val table = field(playerType, "as").get(null) as Array<*>
            java.lang.reflect.Array.set(table, 0, players[0])
            java.lang.reflect.Array.set(table, 1, players[1])
            setGlobal(0, global, 2.0); setGlobal(1, global, 5.0)
            units = (0..1).map { index ->
                unsafe.allocateInstance(type("game.units.custom.j")).also {
                    type("gameFramework.w").getField("eh").setLong(it, (index + 10).toLong())
                    unitType.getField("bX").set(it, players[0])
                    field(unitType, "dH").set(it, containerType.getConstructor().newInstance())
                    unitType.getField("cB").setFloat(it, 6.5f)
                    unitType.getField("cu").setFloat(it, 90f)
                    unitType.getField("cx").setFloat(it, 40f)
                    unitType.getField("cE").setInt(it, 3)
                    pool.add(it)
                }
            }
            setLocal(0, local, 3.0); setLocal(1, local, 4.0)
        }
        fun define(name: String, global: Boolean): Any {
            val definition = type("game.units.custom.e.d")
            val config = type("gameFramework.utility.ab")
            val section = if (global) "global_resource_$name" else "resource_$name"
            val input = ByteArrayInputStream("[$section]\nhidden: true\n".toByteArray(Charsets.UTF_8))
            val parser = config.getConstructor(java.io.InputStream::class.java, String::class.java).newInstance(input, "resource-probe.ini")
            val value = definition.getConstructor(Boolean::class.javaPrimitiveType).newInstance(global)
            definition.getMethod("a", metadataType, config, String::class.java, String::class.java).invoke(value, metadata, parser, section, name)
            @Suppress("UNCHECKED_CAST")
            (field(metadataType, "j").get(metadata) as MutableCollection<Any>).add(value)
            resourceType.getMethod("e").invoke(null)
            return definition.getField("b").get(value)
        }
        fun setGlobal(slot: Int, resource: Any, amount: Double) = set(field(playerType, "al").get(players[slot]), resource, amount)
        fun setLocal(index: Int, resource: Any, amount: Double) = set(field(unitType, "dH").get(units[index]), resource, amount)
        private fun set(container: Any, resource: Any, amount: Double) {
            containerType.getMethod("a", resourceType, Double::class.javaPrimitiveType).invoke(container, resource, amount)
        }
    }
    private fun fixture(block: (Fixture) -> Unit) {
        val home = System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of)
        assumeTrue(home != null && Files.isRegularFile(home.resolve("game-lib.jar")), "需要 TSERVER_TEST_ENGINE_DIR")
        Official115ClassLoader.open(home!!).use { block(Fixture(it)) }
    }
    private fun unitQuery(keys: Set<String>, includeDead: Boolean = false, epoch: Long = 0, id: Long = 10) =
        UnitResourceQuery(UnitRef(context.copy(epoch = SimulationEpoch(epoch)), id), keys, includeDead)

    @Test fun `energy section resolves to its exact player key and reset is a real zero`() = fixture { f ->
        val energy = f.define("能量", true)
        f.setGlobal(0, energy, 1.0)
        val reader = Official115ResourceQueries(f.loader)
        fun read(slot: Int) = (reader.readPlayer(f.engine, context, PlayerResourceQuery(slot, setOf("g_能量"))) as PlayerResourceResult.Available).snapshot.resources.getValue("g_能量")
        assertEquals(ResourceAmount(1.0, ResourceScope.PLAYER), read(0))
        assertEquals(ResourceAmount(0.0, ResourceScope.PLAYER), read(1))
        f.setGlobal(0, energy, 0.0)
        assertEquals(ResourceAmount(0.0, ResourceScope.PLAYER), read(0))
    }

    @Test fun `player globals are isolated from allies and known absent amounts are zero`()  = fixture { f ->
        val reader = Official115ResourceQueries(f.loader)
        val zero = reader.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("g_坦克", "g_zero", "credits"))) as PlayerResourceResult.Available
        assertEquals(0, zero.snapshot.ownerSlot); assertEquals(7, zero.snapshot.team); assertEquals(42L, zero.snapshot.tick)
        assertEquals(ResourceAmount(2.0, ResourceScope.PLAYER), zero.snapshot.resources["g_坦克"])
        assertEquals(ResourceAmount(0.0, ResourceScope.PLAYER), zero.snapshot.resources["g_zero"])
        assertEquals(ResourceAmount(1234.5, ResourceScope.PLAYER), zero.snapshot.resources["credits"])
        val ally = reader.readPlayer(f.engine, context, PlayerResourceQuery(1, setOf("g_坦克"))) as PlayerResourceResult.Available
        assertEquals(5.0, ally.snapshot.resources.getValue("g_坦克").amount)
        assertThrows(UnsupportedOperationException::class.java) { (zero.snapshot.resources as MutableMap).clear() }
    }
    @Test fun `specified units return actual global and local storage scope and native builtin values`() = fixture { f ->
        val reader = Official115ResourceQueries(f.loader)
        val snapshot = (reader.readUnit(f.engine, context, unitQuery(setOf("g_坦克", "l_cargo", "credits", "energy", "hp", "shield", "ammo"))) as UnitResourceResult.Available).snapshot
        assertEquals(context, snapshot.context); assertEquals(0, snapshot.ownerSlot); assertEquals(7, snapshot.team)
        assertEquals(ResourceAmount(2.0, ResourceScope.PLAYER), snapshot.resources["g_坦克"])
        assertEquals(ResourceAmount(3.0, ResourceScope.UNIT), snapshot.resources["l_cargo"])
        for ((key, amount) in mapOf("credits" to 1234.5, "energy" to 6.5, "hp" to 90.0, "shield" to 40.0, "ammo" to 3.0)) assertEquals(amount, snapshot.resources.getValue(key).amount)
        assertEquals(ResourceScope.UNIT, snapshot.resources.getValue("ammo").scope)
        val second = reader.readUnit(f.engine, context, unitQuery(setOf("l_cargo"), id = 11)) as UnitResourceResult.Available
        assertEquals(4.0, second.snapshot.resources.getValue("l_cargo").amount)
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.resources as MutableMap).clear() }
    }
    @Test fun `unknown inactive bare names and wrong player scope are not converted to zero`() = fixture { f ->
        val reader = Official115ResourceQueries(f.loader)
        val before = (f.field(f.resourceType, "A").get(null) as Collection<*>).size
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.UNKNOWN_RESOURCE, "坦克"), reader.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("坦克"))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.UNKNOWN_RESOURCE, "l_CARGO"), reader.readUnit(f.engine, context, unitQuery(setOf("l_CARGO"))))
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.RESOURCE_SCOPE_MISMATCH, "l_cargo"), reader.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("g_坦克", "l_cargo"))))
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.RESOURCE_SCOPE_MISMATCH, "energy"), reader.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("energy"))))
        assertEquals(before, (f.field(f.resourceType, "A").get(null) as Collection<*>).size)
        f.resourceType.getField("a").setBoolean(f.global, false)
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.UNKNOWN_RESOURCE, "g_坦克"), reader.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("g_坦克"))))
    }
    @Test fun `stale refs and player expectations are rejected and missing targets stay missing`() = fixture { f ->
        val reader = Official115ResourceQueries(f.loader)
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.STALE_CONTEXT), reader.readUnit(f.engine, context, unitQuery(setOf("credits"), epoch = 1)))
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.STALE_CONTEXT), reader.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("credits"), context.copy(generation = MatchGeneration(2)))))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.NOT_FOUND), reader.readUnit(f.engine, context, unitQuery(setOf("credits"), id = 999)))
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.NOT_FOUND), reader.readPlayer(f.engine, context, PlayerResourceQuery(99, setOf("credits"))))
    }
    @Test fun `dead objects require opt in and removed objects are not recoverable`() = fixture { f ->
        val reader = Official115ResourceQueries(f.loader)
        f.unitType.getField("bV").setBoolean(f.units[0], true)
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.NOT_FOUND), reader.readUnit(f.engine, context, unitQuery(setOf("l_cargo"))))
        val dead = reader.readUnit(f.engine, context, unitQuery(setOf("l_cargo"), true)) as UnitResourceResult.Available
        assertTrue(dead.snapshot.dead); assertEquals(3.0, dead.snapshot.resources.getValue("l_cargo").amount)
        f.pool.remove(f.units[0])
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.NOT_FOUND), reader.readUnit(f.engine, context, unitQuery(setOf("l_cargo"), true)))
    }
    @Test fun `ownership transfer changes player values but not local values`() = fixture { f ->
        f.unitType.getField("bX").set(f.units[0], f.players[1])
        val value = Official115ResourceQueries(f.loader).readUnit(f.engine, context, unitQuery(setOf("g_坦克", "l_cargo"))) as UnitResourceResult.Available
        assertEquals(1, value.snapshot.ownerSlot)
        assertEquals(5.0, value.snapshot.resources.getValue("g_坦克").amount)
        assertEquals(3.0, value.snapshot.resources.getValue("l_cargo").amount)
    }
    @Test fun `nonfinite rejected without erasing fractional or negative values`() = fixture { f ->
        val reader = Official115ResourceQueries(f.loader)
        for (amount in listOf(2.5, -1.0)) {
            f.setLocal(0, f.local, amount)
            assertEquals(amount, (reader.readUnit(f.engine, context, unitQuery(setOf("l_cargo"))) as UnitResourceResult.Available).snapshot.resources.getValue("l_cargo").amount)
        }
        for (amount in listOf(Double.NaN, Double.POSITIVE_INFINITY)) {
            f.setLocal(0, f.local, amount)
            assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.INVALID_RESOURCE_VALUE, "l_cargo"), reader.readUnit(f.engine, context, unitQuery(setOf("l_cargo"))))
        }
    }
    @Test fun `resource scan unit scan output and time budgets reject whole queries`() = fixture { f ->
        val tinyEntries = Official115ResourceQueries(f.loader, Official115QueryLimits(resourceEntries = 1))
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.BUDGET_EXCEEDED), tinyEntries.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("credits"))))
        val tinyScan = Official115ResourceQueries(f.loader, Official115QueryLimits(scannedObjects = 1))
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.BUDGET_EXCEEDED), tinyScan.readUnit(f.engine, context, unitQuery(setOf("l_cargo"), id = 11)))
        val tinyBytes = Official115ResourceQueries(f.loader, Official115QueryLimits(outputBytes = 1))
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.BUDGET_EXCEEDED), tinyBytes.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("credits"))))
        var now = 0L
        val tinyTime = Official115ResourceQueries(f.loader, Official115QueryLimits(elapsedNanos = 1), { now += 2; now })
        assertEquals(PlayerResourceResult.Rejected(ResourceQueryFailure.BUDGET_EXCEEDED), tinyTime.readPlayer(f.engine, context, PlayerResourceQuery(0, setOf("credits"))))
    }
    @Test fun `ownerless unit local resources remain readable but global values do not become zero`() = fixture { f ->
        f.unitType.getField("bX").set(f.units[0], null)
        val reader = Official115ResourceQueries(f.loader)
        val local = reader.readUnit(f.engine, context, unitQuery(setOf("l_cargo"))) as UnitResourceResult.Available
        assertNull(local.snapshot.ownerSlot); assertEquals(3.0, local.snapshot.resources.getValue("l_cargo").amount)
        assertEquals(UnitResourceResult.Rejected(ResourceQueryFailure.NOT_FOUND), reader.readUnit(f.engine, context, unitQuery(setOf("credits"))))
    }
}
