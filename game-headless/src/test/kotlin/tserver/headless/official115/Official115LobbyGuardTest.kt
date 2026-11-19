package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import tserver.game.*
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import sun.misc.Unsafe

/** Actual loaded official fields and final runtime guard, without running simulation or opening sockets. */
class Official115LobbyGuardTest {
    @Test fun `final guard rejects new entrants unrelated rules and replaced incarnation before op`() {
        withRuntime { runtime, net, player, human, room, expected, a, b ->
            var writes = 0
            fun run() = runtime.guardedLobbyOperation(expected) { writes++; OperationResult.Accepted }
            assertEquals(OperationResult.Accepted, run())
            assertEquals(1, writes)
            // An action aimed at player A must still reject a change to an unrelated setting/member.
            room.javaClass.getField("n").setBoolean(room, true)
            val rule = run() as OperationResult.Rejected
            assertEquals(OperationFailureCode.STALE_FACTS, rule.detail?.code)
            assertEquals("true", rule.detail?.context?.get(EXECUTION_NOT_STARTED))
            assertEquals(1, writes)
            room.javaClass.getField("n").setBoolean(room, false)
            val extra = human.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).newInstance(2, true)
            assertTrue(run() is OperationResult.Rejected)
            assertEquals(1, writes)
            player.getMethod("I").invoke(extra)
            val table = player.getDeclaredField("as").apply { isAccessible = true }.get(null) as Array<Any?>
            val replacement = human.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).newInstance(0, true)
            player.getField("r").setInt(replacement, 0)
            assertTrue(run() is OperationResult.Rejected)
            assertEquals(1, writes)
            table[0] = a
            assertEquals(OperationResult.Accepted, run())
            assertEquals(2, writes)
        }
    }

    @Test fun `start guard rejects a late roster change before invoking start`() {
        withRuntime { runtime, net, _, human, _, expected, _, _ ->
            var starts = 0
            assertEquals(OperationResult.Accepted, runtime.guardedStartOnGameThread(net, expected) {
                assertTrue(Thread.holdsLock(net))
                val memberLock = net.javaClass.getDeclaredField("bC").apply { isAccessible = true }.get(net)
                assertTrue(Thread.holdsLock(memberLock))
                // Official map-load callbacks reenter the same net -> member monitors on this thread.
                synchronized(net) { synchronized(memberLock) { starts++ } }
                OperationResult.Accepted
            })
            val submitted = IllegalStateException("after native submission")
            assertSame(submitted, assertThrows(IllegalStateException::class.java) {
                runtime.guardedStartOnGameThread(net, expected) { throw submitted }
            })
            human.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .newInstance(2, true)
            val rejected = runtime.guardedStartOnGameThread(net, expected) {
                starts++
                OperationResult.Accepted
            } as OperationResult.Rejected
            assertEquals(OperationFailureCode.STALE_FACTS, rejected.detail?.code)
            assertEquals("start-guard", rejected.detail?.layer)
            assertEquals("true", rejected.detail?.context?.get(EXECUTION_NOT_STARTED))
            assertEquals(1, starts)
        }
    }

    @Test fun `guard invokes only under official locks and failures after entry stay uncertain`() {
        withRuntime { runtime, net, _, _, _, expected, _, _ ->
            val lock = net.javaClass.getDeclaredField("bC").apply { isAccessible = true }.get(net)
            val result = runtime.guardedLobbyOperation(expected) {
                assertTrue(Thread.holdsLock(net)); assertTrue(Thread.holdsLock(lock))
                throw IllegalStateException("after write boundary")
            } as OperationResult.Rejected
            assertEquals(OperationFailureCode.ENGINE_OPERATION_UNCONFIRMED, result.detail?.code)
            assertFalse(result.detail?.context?.get(EXECUTION_NOT_STARTED) == "true")
        }
    }

    private fun withRuntime(block: (Official115EngineRuntime, Any, Class<*>, Class<*>, Any, Official115LobbyGuard, Any, Any) -> Unit) {
        val dir = listOfNotNull(System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of),
            System.getenv("TSERVER_GAME_DIR")?.let(Path::of), Path.of("dist/dev/tserver/engine/official115"),
            Path.of("../dist/dev/tserver/engine/official115")).map { it.toAbsolutePath().normalize() }
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(dir != null, "local official 1.15 runtime not supplied")
        Official115ClassLoader.open(requireNotNull(dir), patchRegistrationChecksum = false, retirementSerializationEnabled = true).use { loader ->
            val bindings = Official115Bindings.inspect(loader)
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            val engine = unsafe.allocateInstance(bindings.gameLogicClass)
            bindings.engineClass.getDeclaredField("al").apply { isAccessible = true }.set(null, engine)
            bindings.engineClass.getField("by").setInt(engine, 42)
            val netType = Class.forName("com.corrodinggames.rts.gameFramework.j.ad", true, loader)
            val net = unsafe.allocateInstance(netType)
            bindings.engineClass.getField("bX").set(engine, net)
            netType.getField("B").setBoolean(net, true); netType.getField("C").setBoolean(net, true)
            netType.getDeclaredField("bC").apply { isAccessible = true }.set(net, Any())
            val peers = ConcurrentLinkedQueue<Any>()
            netType.getField("aM").set(net, peers)
            val roomType = netType.getField("ay").type
            val room = roomType.getConstructor().newInstance()
            netType.getField("ay").set(net, room)
            val kind = roomType.getField("a")
            kind.set(room, kind.type.getField("a").get(null))
            roomType.getField("b").set(room, "[p10]test.tmx")
            roomType.getField("n").setBoolean(room, false); roomType.getField("o").setBoolean(room, true)
            Class.forName("com.corrodinggames.rts.game.units.ar", true, loader).getField("ae").set(null, java.util.ArrayList<Any>())
            val player = Class.forName("com.corrodinggames.rts.game.n", true, loader)
            val human = Class.forName("com.corrodinggames.rts.game.e", true, loader)
            val connection = Class.forName("com.corrodinggames.rts.gameFramework.j.c", true, loader)
            val slots = player.getDeclaredField("as").apply { isAccessible = true }.get(null) as Array<*>
            java.util.Arrays.fill(slots, null)
            val a = human.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).newInstance(0, true)
            val b = human.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).newInstance(1, true)
            fun peer(owner: Any): Any = unsafe.allocateInstance(connection).also {
                connection.getField("z").set(it, owner); connection.getField("p").setBoolean(it, true); peers += it
            }
            val ca = peer(a); val cb = peer(b)
            player.getField("r").setInt(a, 0); player.getField("r").setInt(b, 1)
            val runtime = Official115EngineRuntime(loader, bindings, dir)
            fun runtimeField(name: String, value: Any?) = runtime.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(runtime, value)
            runtimeField("engine", engine); runtimeField("network", net); runtimeField("gameThread", Thread.currentThread())
            val retirements = Official115ConnectionRetirements(Thread.currentThread(), { true }, { }, { _, _, _, _ -> })
            runtimeField("connectionRetirements", retirements)
            val fakeListener = object : ServerSocket() { override fun isBound() = true; override fun isClosed() = false }
            runtimeField("listener", fakeListener)
            try {
                val settings = requireNotNull(Official115LobbyObservation(roomType).read(room))
                val rules = Official115LobbyObservation(roomType).rules(room, readOrdinaryRegistrationCapacity(player))
                val members = listOf(ca to a, cb to b).mapIndexed { index, (peer, owner) -> Official115GuardMember(peer, owner,
                    LobbyMemberPrecondition(PlayerId("p$index"), MatchGeneration(1), (index + 1).toLong(), index,
                        true, true, false, false, LobbyTeam.Fixed(index))) }
                val expected = Official115LobbyGuard(members, null, settings, roomType.getField("m").getBoolean(room), rules)
                block(runtime, net, player, human, room, expected, a, b)
            } finally {
                retirements.close()
                fakeListener.close()
                java.util.Arrays.fill(slots, null)
                bindings.engineClass.getDeclaredField("al").apply { isAccessible = true }.set(null, null)
            }
        }
    }
}
