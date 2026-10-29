package tserver.headless.official115

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.game.LobbyMapType
import java.nio.file.Files
import java.nio.file.Path

class Official115MapCatalogTest {
    @Test
    fun `UI selection accepts quoted full titles but rejects partial and duplicate titles`() {
        assertTrue(Official115MapCatalog.resolveSelection(entries, "'Crossing Large (10p)'") is Official115MapResolution.Found)
        assertEquals(Official115MapResolution.Missing, Official115MapCatalog.resolveSelection(entries, "Crossing"))
        val duplicate = entries.first().copy(enginePath = "maps/skirmish/sub/crossing.tmx")
        assertTrue(Official115MapCatalog.resolveSelection(entries + duplicate, "Crossing Large (10p)") is Official115MapResolution.Ambiguous)
        assertTrue(Official115MapCatalog.resolve(entries + duplicate, entries.first().title) is Official115MapResolution.Ambiguous)
    }

    private val entries = listOf(
        Official115MapEntry(LobbyMapType.SKIRMISH, "maps/skirmish/[z;p10]Crossing Large (10p).tmx", "[z;p10]Crossing Large (10p)", 10),
        Official115MapEntry(LobbyMapType.SKIRMISH, "maps/skirmish/[z;p2]Fire Bridge (2p) [by uber].tmx", "[z;p2]Fire Bridge (2p) [by uber]", 2),
        Official115MapEntry(LobbyMapType.SKIRMISH, "maps/skirmish/[z;p4]Islands (4p).tmx", "[z;p4]Islands (4p)", 4),
    )

    @Test
    fun `client titles resolve even though the file name carries a prefix`() {
        // 客户端实测原文：带作者后缀 / 不带 / 只有前缀后的显示名
        assertEquals(
            "maps/skirmish/[z;p2]Fire Bridge (2p) [by uber].tmx",
            found(entries, "Fire Bridge (2p) [by uber]").enginePath,
        )
        assertEquals(
            "maps/skirmish/[z;p10]Crossing Large (10p).tmx",
            found(entries, "Crossing Large (10p)").enginePath,
        )
        assertEquals(
            "maps/skirmish/[z;p2]Fire Bridge (2p) [by uber].tmx",
            found(entries, "fire bridge").enginePath,
            "包含匹配且忽略大小写",
        )
    }

    @Test
    fun `unknown and null titles are missing, ambiguous prefixes are not guessed`() {
        assertEquals(Official115MapResolution.Missing, Official115MapCatalog.resolve(entries, "null"))
        assertEquals(Official115MapResolution.Missing, Official115MapCatalog.resolve(entries, "  "))
        assertEquals(Official115MapResolution.Missing, Official115MapCatalog.resolve(entries, null))
        // "(10p)" / "(" 这类前缀会命中多张，必须报歧义而不是随便挑一张。
        val ambiguous = Official115MapCatalog.resolve(entries, "(")
        assertTrue(ambiguous is Official115MapResolution.Ambiguous, "命中多张时应报歧义：$ambiguous")
    }

    @Test
    fun `room path drops the skirmish prefix and network path adds it`() {
        val crossing = found(entries, "Crossing Large (10p)")
        assertEquals("[z;p10]Crossing Large (10p).tmx", Official115MapCatalog.roomPath(crossing))
        assertEquals("maps/skirmish/[z;p10]Crossing Large (10p).tmx", Official115MapCatalog.networkPath(crossing))
        val custom = Official115MapEntry(LobbyMapType.CUSTOM, "my map.tmx", "my map", 0)
        assertEquals("my map.tmx", Official115MapCatalog.roomPath(custom))
        assertEquals("my map.tmx", Official115MapCatalog.networkPath(custom))
    }

    @Test
    fun `player hint comes from the bracket token`() {
        assertEquals(10, Official115MapCatalog.playerHint("[z;p10]Crossing Large (10p)"))
        assertEquals(2, Official115MapCatalog.playerHint("[z;p2]Fire Bridge (2p) [by uber]"))
        assertEquals(0, Official115MapCatalog.playerHint("no hint here"))
    }

    @Test
    fun `scan reads official skirmish maps and custom maps separately`(@TempDir dir: Path) {
        val gameDir = dir.resolve("engine")
        val homeDir = dir.resolve("home")
        Files.createDirectories(gameDir.resolve("assets/maps/skirmish/sub"))
        Files.createDirectories(homeDir.resolve("maps"))
        Files.writeString(gameDir.resolve("assets/maps/skirmish/[z;p2]A (2p).tmx"), "")
        Files.writeString(gameDir.resolve("assets/maps/skirmish/sub/[z;p4]B (4p).tmx"), "")
        Files.writeString(homeDir.resolve("maps/My Map.tmx"), "")

        val scanned = Official115MapCatalog.scan(gameDir, homeDir)
        assertEquals(3, scanned.size)
        assertEquals(
            listOf("maps/skirmish/[z;p2]A (2p).tmx", "maps/skirmish/sub/[z;p4]B (4p).tmx"),
            scanned.filter { it.type == LobbyMapType.SKIRMISH }.map { it.enginePath },
        )
        // 自定义地图没有 `maps/skirmish/` 前缀，路径就是相对路径本身。
        assertEquals(listOf("My Map.tmx"), scanned.filter { it.type == LobbyMapType.CUSTOM }.map { it.enginePath })
        assertEquals(2, Official115MapCatalog.playerHint(scanned.first { it.title.contains("A (2p)") }.title))

        val customOnly = Official115MapCatalog.scan(gameDir, homeDir, officialMapsEnabled = false)
        assertEquals(listOf(LobbyMapType.CUSTOM), customOnly.map { it.type }.distinct())
        assertEquals(listOf("My Map.tmx"), customOnly.map { it.enginePath })
    }

    @Test
    fun `disabling official maps keeps custom maps discoverable`(@TempDir dir: Path) {
        val gameDir = dir.resolve("engine")
        val homeDir = dir.resolve("home")
        Files.createDirectories(gameDir.resolve("assets/maps/skirmish"))
        Files.createDirectories(homeDir.resolve("maps"))
        Files.writeString(gameDir.resolve("assets/maps/skirmish/[z;p2]Official (2p).tmx"), "")
        Files.writeString(homeDir.resolve("maps/Server Map.tmx"), "")

        val scanned = Official115MapCatalog.scan(gameDir, homeDir, officialMapsEnabled = false)

        assertEquals(listOf("Server Map.tmx"), scanned.map { it.enginePath })
        assertEquals(listOf(LobbyMapType.CUSTOM), scanned.map { it.type })
    }

    private fun found(list: List<Official115MapEntry>, query: String): Official115MapEntry {
        val resolution = Official115MapCatalog.resolve(list, query)
        assertTrue(resolution is Official115MapResolution.Found, "query=$query -> $resolution")
        return (resolution as Official115MapResolution.Found).entry
    }
}
