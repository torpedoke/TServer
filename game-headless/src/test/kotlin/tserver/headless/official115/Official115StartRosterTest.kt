package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import tserver.game.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import sun.misc.Unsafe

class Official115StartRosterTest {
    private val origin = MatchTimeOrigin("logical-match", Instant.parse("2026-11-03T00:00:00Z"), 123L)
    private val context = Official115StartContext(MatchGeneration(7), emptyList())

    @Test fun `complete table includes AI offline human and extra spectator without inventing targets`() {
        StartRosterPlayer.reset()
        val human = StartRosterHuman(0)
        val ai = StartRosterAi(1)
        val observer = StartRosterHuman(4).apply { r = -3 }
        val read = fixture()
        val frozen = requireNotNull(read.freeze(context, origin, emptyList()))
        assertEquals(listOf(0, 1, 4), frozen.map { it.slot })
        assertEquals(listOf(false, true, false), frozen.map { it.ai })
        assertEquals(listOf(false, false, true), frozen.map { it.spectator })
        assertTrue(frozen.none { it.connected })
        assertTrue(frozen.all { it.participantId != null && it.generation == context.generation })
        assertTrue(frozen.last().remoteHuman)
        human.v = "later"; ai.r = 8; observer.r = 1
        StartRosterPlayer.reset()
        assertEquals("player-0", frozen.first().name)
        assertEquals(LobbyTeam.Fixed(1), frozen[1].team)
        assertEquals(true, frozen.last().spectator)
        assertThrows(UnsupportedOperationException::class.java) { (frozen as MutableList).clear() }
    }

    @Test fun `connection identity is optional and never determines completeness`() {
        StartRosterPlayer.reset()
        val player = StartRosterHuman(0)
        val connection = Any()
        val identity = Official115StartIdentity(connection, PlayerId("connected"), 42)
        val record = Official115Connection(connection, player, 0, true, true, ai = false, spectator = false)
        val frozen = requireNotNull(fixture().freeze(Official115StartContext(context.generation, listOf(identity)), origin, listOf(record)))
        assertEquals(identity.id, frozen.single().id)
        assertEquals(42L, frozen.single().joinSequence)
        assertTrue(frozen.single().connected)
    }

    @Test fun `start account is copied only from the exact admitted connection`() {
        StartRosterPlayer.reset()
        val player = StartRosterHuman(0).apply { v = "account-name"; O = "spoofable-fingerprint" }
        val connection = Any()
        val account = AuthenticatedPlayerAccount("account-1", "host", "subject-1")
        val registration = tserver.room.ConnectionId("registration")
        val identity = Official115StartIdentity(connection, PlayerId("admitted"), 7, account, registration)
        val record = Official115Connection(connection, player, 0, true, true, ai = false, spectator = false)
        val context = Official115StartContext(this.context.generation, listOf(identity))
        val frozen = requireNotNull(fixture().freeze(context, origin, listOf(record)))
        assertEquals(account, frozen.single().authenticatedAccount)
        assertEquals(registration, frozen.single().registrationConnection)
        assertNull(requireNotNull(fixture().freeze(context, origin, listOf(record.copy(connection = Any())))).single().registrationConnection)
        assertNull(requireNotNull(fixture().freeze(context, origin, emptyList())).single().registrationConnection)
        assertNull(requireNotNull(fixture().freeze(context, origin, listOf(record.copy(connection = Any()))))
            .single().authenticatedAccount)
        assertNull(requireNotNull(fixture().freeze(context, origin, emptyList())).single().authenticatedAccount)
        player.v = "renamed"; player.O = "changed"
        assertEquals(account, frozen.single().authenticatedAccount)
        StartRosterPlayer.reset()
    }

    @Test fun `lobby slot change freezes admitted connection with actual start participant`() {
        StartRosterPlayer.reset()
        val player = StartRosterHuman(0)
        val ai = StartRosterAi(1)
        val connection = Any()
        val registration = tserver.room.ConnectionId("admitted")
        val identity = Official115StartIdentity(connection, PlayerId("player"), 1, registrationConnection = registration)
        StartRosterPlayer.asTable[0] = null
        player.k = 3
        StartRosterPlayer.asTable[3] = player
        val record = Official115Connection(connection, player, 3, true, true, ai = false, spectator = false)
        val frozen = requireNotNull(fixture().freeze(Official115StartContext(context.generation, listOf(identity)), origin, listOf(record)))
        assertEquals(registration, frozen.single { it.slot == 3 }.registrationConnection)
        assertEquals(MatchParticipantId("official-115-logical-match-slot-3"), frozen.single { it.slot == 3 }.participantId)
        assertNull(frozen.single { it.slot == ai.k }.registrationConnection)
        StartRosterPlayer.reset()
    }

    @Test fun `unknown type unresolved team duplicate slot missing enumeration and empty table fail closed`() {
        StartRosterPlayer.reset()
        val read = fixture()
        assertNull(read.freeze(context, origin, emptyList()))
        val human = StartRosterHuman(0)
        human.r = -1
        assertNull(read.freeze(context, origin, emptyList()))
        human.r = 0
        StartRosterPlayer.asTable[1] = human
        assertNull(read.freeze(context, origin, emptyList()))
        StartRosterPlayer.reset()
        StartRosterPlayer(0)
        assertNull(read.freeze(context, origin, emptyList()))
        StartRosterPlayer.reset()
        StartRosterHuman(0)
        StartRosterPlayer.omitLast = true
        assertNull(read.freeze(context, origin, emptyList()))
        StartRosterPlayer.reset()
    }

    @Test fun `actual loaded official table includes ordinary AI and expanded spectator range`() {
        val dir = listOfNotNull(System.getenv("TSERVER_TEST_ENGINE_DIR")?.let(Path::of),
            System.getenv("TSERVER_GAME_DIR")?.let(Path::of), Path.of("dist/dev/tserver/engine/official115"),
            Path.of("../dist/dev/tserver/engine/official115")).map { it.toAbsolutePath().normalize() }
            .firstOrNull { Files.isRegularFile(it.resolve("game-lib.jar")) && Files.isDirectory(it.resolve("libs")) }
        assumeTrue(dir != null, "local official 1.15 runtime not supplied")
        Official115ClassLoader.open(requireNotNull(dir), patchRegistrationChecksum = false).use { loader ->
            val bindings = Official115Bindings.inspect(loader)
            val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
            val engine = unsafe.allocateInstance(bindings.gameLogicClass)
            bindings.engineClass.getDeclaredField("al").apply { isAccessible = true }.set(null, engine)
            bindings.engineClass.getField("by").setInt(engine, 42)
            val network = Class.forName("com.corrodinggames.rts.gameFramework.j.ad", true, loader)
            bindings.engineClass.getField("bX").set(engine, unsafe.allocateInstance(network))
            Class.forName("com.corrodinggames.rts.game.units.ar", true, loader).getField("ae").set(null, java.util.ArrayList<Any>())
            val player = Class.forName("com.corrodinggames.rts.game.n", true, loader)
            val human = Class.forName("com.corrodinggames.rts.game.e", true, loader)
            val ai = Class.forName("com.corrodinggames.rts.game.a.a", true, loader)
            val table = player.getDeclaredField("as").apply { isAccessible = true }
            java.util.Arrays.fill(table.get(null) as Array<*>, null)
            val ordinary = player.getField("c")
            val extra = player.getField("d")
            val total = player.getField("f")
            val resize = player.getMethod("b", Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            // Stock 1.15 initializes d=0; resize derives f=c+d, it does not add spectator capacity.
            // First exercise that real default rather than assuming slot c exists.
            assertEquals(0, extra.getInt(null))
            resize.invoke(null, 16, true)
            assertEquals(16, ordinary.getInt(null))
            assertEquals(16, total.getInt(null))
            assertEquals(16, (table.get(null) as Array<*>).size)
            val ordinarySpectator = human.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
                .newInstance(14, true)
            player.getField("r").setInt(ordinarySpectator, -3)
            val read = Official115StartRoster(player, human, ai)
            val defaultRoster = requireNotNull(read.freeze(context, origin, emptyList()))
            assertEquals(listOf(14), defaultRoster.map { it.slot })
            assertTrue(defaultRoster.single().spectator == true)
            java.util.Arrays.fill(table.get(null) as Array<*>, null)
            // Configure an expanded isolated fixture explicitly, using the same actual resize primitive.
            // Changing d alone is insufficient: b(c,true) short-circuits for the unchanged ordinary bound.
            extra.setInt(null, 2)
            resize.invoke(null, 17, true)
            resize.invoke(null, 16, true)
            assertEquals(16, ordinary.getInt(null))
            assertEquals(18, total.getInt(null))
            assertEquals(total.getInt(null), (table.get(null) as Array<*>).size)
            val h = human.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).newInstance(0, true)
            val a = ai.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).newInstance(15, true)
            val s = human.getConstructor(Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType).newInstance(16, true)
            player.getField("r").setInt(h, 0); player.getField("r").setInt(a, 1); player.getField("r").setInt(s, -3)
            player.getField("v").set(h, "human"); player.getField("v").set(a, "AI"); player.getField("v").set(s, "spectator")
            val frozen = requireNotNull(read.freeze(context, origin, emptyList()))
            assertEquals(listOf(0, 15, 16), frozen.map { it.slot })
            assertEquals(listOf(false, true, false), frozen.map { it.ai })
            assertTrue(frozen.last().spectator == true)
            assertTrue(frozen.none { it.slot < 0 })
            player.getField("v").set(h, "renamed")
            java.util.Arrays.fill(table.get(null) as Array<*>, null)
            assertEquals("human", frozen.first().name)
            assertNull(read.freeze(context, origin, emptyList()))
        }
    }

    private fun fixture() = Official115StartRoster(StartRosterPlayer::class.java, StartRosterHuman::class.java, StartRosterAi::class.java)
}

open class StartRosterPlayer(@JvmField var k: Int) {
    @JvmField var v: String? = "player-$k"
    @JvmField var r = k
    @JvmField var O: String? = null
    init { asTable[k] = this }
    fun b() = r == -3
    companion object {
        @JvmField var c = 4
        @JvmField var f = 6
        @JvmField var `as` = arrayOfNulls<StartRosterPlayer>(6)
        val asTable get() = `as`
        var omitLast = false
        @JvmStatic fun k(index: Int): StartRosterPlayer? = asTable.getOrNull(index)
        @JvmStatic fun b(include: Boolean): List<StartRosterPlayer> = asTable.filterNotNull()
            .filter { include || !it.b() }.let { if (omitLast) it.dropLast(1) else it }
        fun reset() { asTable.fill(null); omitLast = false }
    }
}
class StartRosterHuman(slot: Int) : StartRosterPlayer(slot)
class StartRosterAi(slot: Int) : StartRosterPlayer(slot)
