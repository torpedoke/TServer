package tserver.headless.official115

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class Official115UnitCapTest {
    @Test fun allThreeFieldsMustAgreeAndLimitsAreCheckedBeforeMutation() {
        val bindings = Official115UnitCap(Network::class.java, Settings::class.java)
        val network = Network()
        val settings = Settings()
        assertEquals(1000, bindings.read(network, settings))
        network.aw = 50
        assertNull(bindings.read(network, settings))
        assertTrue(bindings.write(network, settings, 4321))
        assertEquals(4321, network.aw)
        assertEquals(4321, network.ax)
        assertEquals(4321, settings.teamUnitCapHostedGame)
        for (invalid in listOf(0, -1, 1_000_001)) {
            assertFalse(bindings.write(network, settings, invalid))
            assertEquals(4321, bindings.read(network, settings))
        }
        assertTrue(bindings.write(network, settings, 1))
        assertTrue(bindings.write(network, settings, 1_000_000))
        settings.teamUnitCapHostedGame = 3
        assertNull(bindings.read(network, settings))
    }
    class Network { @JvmField var aw = 1000; @JvmField var ax = 1000 }
    class Settings { @JvmField var teamUnitCapHostedGame = 1000 }
}
