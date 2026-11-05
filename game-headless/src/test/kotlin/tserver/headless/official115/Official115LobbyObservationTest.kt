package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import tserver.game.*
import java.nio.file.Files
import java.nio.file.Path

class Official115LobbyObservationTest {
    enum class Kind { a, b, c }
    open class Rules {
        @JvmField var a = Kind.a
        @JvmField var b: String? = "[p10]Crossing.tmx"
        @JvmField var c = 0
        @JvmField var d = 1
        @JvmField var f = 0
        @JvmField var g = 1
        @JvmField var h = 1f
        @JvmField var i = false
        @JvmField var l = false
        @JvmField var n = true
        @JvmField var o = false
    }
    class ExtendedRules : Rules() {
        @JvmField var e = false
        @JvmField var p = false
    }
    class MalformedOptionalRules : Rules() {
        @JvmField var e = 1
        @JvmField var p: String? = "false"
    }
    @Test fun newRulesAreReadIndependentlyAndUnitCapMustComeFromNetworkHostSampling() {
        val room = ExtendedRules()
        val reader = Official115LobbyObservation(ExtendedRules::class.java)
        assertEquals(LobbyRulesObservation(true, false, 16, false, false, null), reader.rules(room, 16))
        room.e = true; room.p = true
        assertEquals(LobbyRulesObservation(true, false, 16, true, true, 500), reader.rules(room, 16, 500))
        for (valid in listOf(1, 1_000_000)) assertEquals(valid, reader.rules(room, 16, valid).unitCap)
        for (invalid in listOf(Int.MIN_VALUE, 0, 1_000_001, Int.MAX_VALUE)) {
            val sample = reader.rules(room, 16, invalid)
            assertNull(sample.unitCap)
            assertEquals(16, sample.capacity)
            assertTrue(requireNotNull(sample.revealedMap))
            assertTrue(requireNotNull(sample.roomLocked))
        }
        val detached = reader.rules(room, 16, 500)
        room.e = false; room.p = false
        assertTrue(requireNotNull(detached.revealedMap)); assertTrue(requireNotNull(detached.roomLocked))
    }
    @Test fun missingOrMalformedOptionalRuleFieldsDoNotInvalidateOldBackendSettings() {
        for (room in listOf(Rules(), MalformedOptionalRules())) {
            val reader = Official115LobbyObservation(room.javaClass)
            assertNotNull(reader.read(room))
            val observed = reader.rules(room, 8)
            assertEquals(LobbyRulesObservation(true, false, 8), observed)
            assertNull(observed.revealedMap); assertNull(observed.roomLocked); assertNull(observed.unitCap)
        }
    }
    @Test fun mapsEveryExistingRuleAndNormalizesSkirmishPathWithoutFilesystemScan() {
        val rules = Rules()
        val reader = Official115LobbyObservation(Rules::class.java)
        val initial = requireNotNull(reader.read(rules))
        assertEquals(LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("maps/skirmish/[p10]Crossing.tmx")), initial.map)
        assertEquals(StartingCredits.Preset(0), initial.startingCredits)
        rules.a = Kind.b; rules.b = "custom/map.tmx"; rules.c = 8; rules.d = 2; rules.f = 3
        rules.g = 4; rules.h = 1.5f; rules.i = true; rules.l = true
        val changed = requireNotNull(reader.read(rules))
        assertEquals(LobbyMapType.CUSTOM, changed.map.type)
        assertEquals("custom/map.tmx", changed.map.id.value)
        assertEquals(AiDifficulty.IMPOSSIBLE, changed.aiDifficulty)
        assertEquals(FogMode.LINE_OF_SIGHT, changed.fog)
        assertEquals(StartingUnitsId("4"), changed.startingUnits)
        assertEquals(StartingCredits.Preset(8), changed.startingCredits)
        assertEquals(1.5f, changed.incomeMultiplier)
        assertTrue(changed.noNukes && changed.sharedControl)
        assertEquals(StartingCredits.Preset(0), initial.startingCredits, "old sample is detached")
    }
    @Test fun additionalRulesUseRealValuesAndCapacityRemainsUnknownWhenNotSampled() {
        val rules = Rules()
        val reader = Official115LobbyObservation(Rules::class.java)
        assertEquals(LobbyRulesObservation(true, false, null), reader.rules(rules, null))
        rules.n = false; rules.o = true
        assertEquals(LobbyRulesObservation(false, true, 16), reader.rules(rules, 16))
        assertNull(reader.rules(rules, 0).capacity)
    }
    @Test fun unreadableOrInvalidSettingsDoNotInventDefaults() {
        val reader = Official115LobbyObservation(Rules::class.java)
        for (mutate in listOf<(Rules) -> Unit>({ it.b = null }, { it.b = " " }, { it.c = 9 },
            { it.d = -1 }, { it.f = 4 }, { it.g = -1 }, { it.h = Float.NaN }, { it.h = 0f })) {
            val rules = Rules(); mutate(rules); assertNull(reader.read(rules))
        }
    }
    @Test fun bindingsReadTheActualOfficialRoomObject() {
        val dir = Path.of(System.getenv("TSERVER_TEST_ENGINE_DIR") ?: "../dist/dev/tserver/engine/official115").toAbsolutePath().normalize()
        assumeTrue(Files.isRegularFile(dir.resolve("game-lib.jar")))
        Official115ClassLoader.open(dir, patchRegistrationChecksum = false).use { loader ->
            val network = Class.forName("com.corrodinggames.rts.gameFramework.j.ad", false, loader)
            val roomType = network.getField("ay").type
            val room = roomType.getConstructor().newInstance()
            val reader = Official115LobbyObservation(roomType)
            val kind = roomType.getField("a")
            kind.set(room, kind.type.getField("a").get(null))
            roomType.getField("b").set(room, "[p16]test.tmx")
            roomType.getField("c").setInt(room, 8)
            roomType.getField("d").setInt(room, 2)
            roomType.getField("f").setInt(room, -2)
            roomType.getField("g").setInt(room, 1)
            roomType.getField("h").setFloat(room, 2f)
            roomType.getField("i").setBoolean(room, true)
            roomType.getField("l").setBoolean(room, true)
            roomType.getField("n").setBoolean(room, true)
            roomType.getField("o").setBoolean(room, false)
            roomType.getField("e").setBoolean(room, true)
            roomType.getField("p").setBoolean(room, false)
            assertEquals(LobbyRulesObservation(true, false, 16, true, false, 500), reader.rules(room, 16, 500))
            assertNull(reader.rules(room, 16).unitCap, "the room object does not supply the network unit cap")
            val observed = requireNotNull(reader.read(room))
            assertEquals(AiDifficulty.VERY_EASY, observed.aiDifficulty)
            assertEquals(StartingCredits.Preset(8), observed.startingCredits)
            assertEquals("maps/skirmish/[p16]test.tmx", observed.map.id.value)
            assertTrue(observed.noNukes && observed.sharedControl)
        }
    }
}
