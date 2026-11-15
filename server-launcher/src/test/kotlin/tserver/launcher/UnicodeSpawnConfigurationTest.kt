package tserver.launcher

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class UnicodeSpawnConfigurationTest {
    @TempDir lateinit var root: Path
    private fun load(value: String, mods: String = "dark-forest"): ServerConfiguration {
        Files.createDirectories(root.resolve("config"))
        Files.writeString(root.resolve("config/server.properties"), "mods.enabled=$mods\ngameplay.spawn_units=$value\n", Charsets.UTF_8)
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
    @Test fun noModsStillRejectsSpawningAndEmptyWhitelistRemainsEmpty() {
        assertThrows(IllegalArgumentException::class.java) { load("原生虫母", "") }
        assertTrue(load("", "").allowedSpawnTypes.isEmpty())
    }
}
