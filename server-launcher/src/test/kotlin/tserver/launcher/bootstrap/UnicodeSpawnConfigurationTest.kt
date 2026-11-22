package tserver.launcher.bootstrap

import tserver.launcher.deployment.workerConfiguration
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UnicodeSpawnConfigurationTest {
    @TempDir lateinit var root: Path
    private fun load(value: String?, mods: String = "dark-forest", enabled: String? = null): ServerConfiguration {
        Files.createDirectories(root.resolve("config"))
        val properties = buildString {
            appendLine("mods.enabled=$mods")
            if (value != null) appendLine("gameplay.spawn_units=$value")
            if (enabled != null) appendLine("gameplay.spawn_whitelist_enabled=$enabled")
        }
        Files.writeString(root.resolve("config/server.properties"), properties, Charsets.UTF_8)
        return ServerConfiguration.load(root)
    }
    @Test fun realChineseModIdsRemainExactWhitelistEntries() {
        val names = setOf("I型铁锈基地车", "原生虫母", "蜘蛛型移动基地", "高阶虫族虫母")
        assertEquals(names, load(names.joinToString(",")).allowedSpawnTypes)
    }
    @Test fun asciiIdsAndBoundedChineseIdsStillWork() {
        val names = setOf("test_unit", "mod:base-1.2", "中".repeat(128))
        assertEquals(names, load(names.joinToString(",")).allowedSpawnTypes)
    }
    @Test fun invalidSeparatorsWhitespaceControlsAndOversizeRemainRejected() {
        for (name in listOf("base/type", "base unit", "*", ".base", "中".repeat(129), "base\\u0001unit", "base\\u200Bunit")) {
            assertThrows(IllegalArgumentException::class.java, { load(name) }, name)
        }
    }
    @Test fun missingListDefaultsToUnrestrictedWhileExplicitLegacyListsKeepTheirMeaning() {
        assertNull(ServerConfiguration.load(null).allowedSpawnTypes)
        assertNull(ServerConfiguration.load(root).allowedSpawnTypes)
        assertNull(load(null).allowedSpawnTypes)
        assertEquals(emptySet<String>(), load("", "").allowedSpawnTypes)
        assertEquals(setOf("原生虫母"), load("原生虫母").allowedSpawnTypes)
    }

    @Test fun explicitSwitchTakesPrecedenceForStandaloneAndWorkerRooms() {
        for (list in listOf(null, "", "原生虫母")) {
            val enabled = load(list, enabled = "true")
            val expected = if (list.isNullOrEmpty()) emptySet() else setOf(list)
            assertEquals(expected, enabled.allowedSpawnTypes)
            val workerEnv = mapOf("TSERVER_ROOM_PORT" to "5125")
            assertEquals(expected, workerConfiguration(enabled, workerEnv).allowedSpawnTypes)
            val disabled = load(list, enabled = "false")
            assertNull(disabled.allowedSpawnTypes)
            assertNull(workerConfiguration(disabled, workerEnv).allowedSpawnTypes)
        }
    }

    @Test fun invalidSwitchOrListFailsAtLoad() {
        for (invalid in listOf("", "TRUE", "False", "1", "no", "flase")) {
            assertThrows(IllegalArgumentException::class.java) { load(null, enabled = invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { load("原生虫母", "") }
        assertThrows(IllegalArgumentException::class.java) { load("*", enabled = "true") }
        assertNull(load("旧单位", "", enabled = "false").allowedSpawnTypes)
    }
}
