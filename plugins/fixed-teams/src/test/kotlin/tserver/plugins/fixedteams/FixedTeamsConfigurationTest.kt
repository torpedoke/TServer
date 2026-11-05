package tserver.plugins.fixedteams

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class FixedTeamsConfigurationTest {
    @Test
    fun `default config is disabled and written as UTF8`(@TempDir dir: Path) {
        val config = FixedTeamsConfiguration.load(dir)
        assertFalse(config.enabled)
        assertTrue(config.lockTeams)
        assertTrue(config.assignments.isEmpty())
        val text = Files.readString(dir.resolve("fixed-teams.properties"))
        assertTrue(text.contains("固定分队"))
        assertTrue(text.contains("# slot.0=0"))
        assertFalse(text.contains("=>"))
    }

    @Test
    fun `slot to team assignments are parsed strictly`(@TempDir dir: Path) {
        Files.writeString(dir.resolve("fixed-teams.properties"),
            "enabled=true\nlockTeams=false\nslot.0=1\nslot.3=2\n")
        val config = FixedTeamsConfiguration.load(dir)
        assertTrue(config.enabled)
        assertFalse(config.lockTeams)
        assertEquals(mapOf(0 to 1, 3 to 2), config.assignments)
    }

    @Test
    fun `persistent custom modes and AI policy parse explicitly`(@TempDir dir: Path) {
        Files.writeString(dir.resolve("fixed-teams.properties"), "enabled=true\nmode=2v2v2v2\nincludeAi=false\n")
        val config = FixedTeamsConfiguration.load(dir)
        assertEquals(tserver.api.TeamLayoutKind.GROUPS, config.mode!!.kind)
        assertEquals(listOf(2, 2, 2, 2), config.mode.sizes)
        assertFalse(config.mode.includeAi)
    }

    @Test
    fun `invalid booleans slots and teams fail before registration`(@TempDir dir: Path) {
        for (config in listOf(
            "enabled=yes\n",
            "lockTeams=no\n",
            "slot.x=1\n",
            "slot.-1=1\n",
            "slot.0=x\n",
            "slot.0=100\n",
            "mode=unknown\n",
            "mode=2v2v2v2\nslot.0=0\n",
            "includeAi=yes\n",
            "enable=true\n",
        )) {
            Files.writeString(dir.resolve("fixed-teams.properties"), config)
            assertThrows(RuntimeException::class.java) {
                FixedTeamsConfiguration.load(dir)
            }
        }
    }
}
