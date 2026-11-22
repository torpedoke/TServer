package tserver.plugins.entryflow

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.room.PoolId
import java.nio.file.Files
import java.nio.file.Path

class EntryFlowConfigTest {
    @Test fun `absent settings ask for a pool with automatic retries`(@TempDir dir: Path) {
        val config = EntryFlowConfig.parse(EntryFlowConfig.readFiles(dir))
        assertNull(config.defaultPool)
        assertEquals(EntryWaitStrategy.AUTO_REDIRECT, config.strategy)
    }

    @Test fun `operator overrides selected preset keys and may clear the default pool`(@TempDir dir: Path) {
        Files.writeString(dir.resolve("deployment-defaults.properties"), "routePool=123\nentryStrategy=ANSWER_THEN_RECHECK\n")
        val preset = EntryFlowConfig.parse(EntryFlowConfig.readFiles(dir))
        assertEquals(PoolId("123"), preset.defaultPool)
        assertEquals(EntryWaitStrategy.ANSWER_THEN_RECHECK, preset.strategy)

        Files.writeString(dir.resolve("entry-flow.properties"), "routePool=\n")
        val manual = EntryFlowConfig.parse(EntryFlowConfig.readFiles(dir))
        assertNull(manual.defaultPool)
        assertEquals(EntryWaitStrategy.ANSWER_THEN_RECHECK, manual.strategy)
    }

    @Test fun `invalid configuration rejects enablement`(@TempDir dir: Path) {
        for (value in listOf("entryStrategy=unknown", "routePool=bad pool", "entyrStrategy=AUTO_REDIRECT")) {
            Files.writeString(dir.resolve("entry-flow.properties"), value)
            assertThrows(IllegalArgumentException::class.java) { EntryFlowConfig.parse(EntryFlowConfig.readFiles(dir)) }
        }
    }
}
