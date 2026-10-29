package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.plugins.extraction.shared.ExtractionConfig
import tserver.plugins.extraction.shared.Rank
import tserver.plugins.extraction.shared.Ranks
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger

/**
 * 晋级曲线是玩法数值，必须有测试兜住：改档位时不能顺手把节奏改坏。
 *
 * 胜场曲线：前两档 3/5 胜（第一晚连跳两级），之后增量 +2/+2/+3/+3/+4/+5/+6/+7，
 * 满级累计 140 胜。容量曲线：游民 10、士兵 12，之后每档 +4。
 */
class RankCurveTest {
    private val expected = listOf(
        Rank("游民", 10, 3),
        Rank("士兵", 12, 5),
        Rank("队长", 16, 7),
        Rank("排长", 20, 10),
        Rank("营长", 24, 13),
        Rank("连长", 28, 17),
        Rank("旅长", 32, 22),
        Rank("师长", 36, 28),
        Rank("将军", 40, 35),
        Rank("铁锈元帅", 44, 0),
    )

    @Test
    fun `default curve matches the tuned pacing`() {
        assertEquals(expected, Ranks.defaults)
        assertEquals(listOf(10L, 12L, 16L, 20L, 24L, 28L, 32L, 36L, 40L, 44L), expected.map { it.capacity })
    }

    @Test
    fun `curve gets steeper gradually instead of exploding`() {
        val wins = expected.dropLast(1).map { it.wins }
        assertTrue(wins.zipWithNext().all { (low, high) -> high > low }, wins.toString())
        val steps = wins.zipWithNext { low, high -> high - low }
        assertEquals(listOf(2, 2, 3, 3, 4, 5, 6, 7), steps)
        assertEquals(140, wins.sum())
        assertEquals(0, expected.last().wins)
    }

    @Test
    fun `written config keeps the same curve and leaves pending unlimited`(@TempDir root: Path) {
        // 共享配置目录是 dataDirectory 的父目录旁的隐藏目录，所以必须再套一层，
        // 否则会复用同一台机器上其它测试写下的旧文件。
        val data = root.resolve("plugins").resolve("tserver-search-withdraw")
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        assertEquals(expected, config.ranks)
        assertEquals(0L, config.pendingCap)

        val written = Files.readString(
            ExtractionConfig.sharedDirectory(data).resolve("search-withdraw.properties"),
            Charsets.UTF_8,
        )
        assertTrue(
            written.contains(
                "ranks=游民:10:3,士兵:12:5,队长:16:7,排长:20:10,营长:24:13," +
                    "连长:28:17,旅长:32:22,师长:36:28,将军:40:35,铁锈元帅:44:0",
            ),
            written,
        )
        assertTrue(written.contains("pendingCap=0"), written)
    }

    @Test
    fun `legacy default capacities migrate without overwriting a custom curve`(@TempDir root: Path) {
        val data = root.resolve("plugins").resolve("tserver-search-withdraw")
        val file = ExtractionConfig.sharedDirectory(data).resolve("search-withdraw.properties")
        Files.createDirectories(file.parent)
        Files.writeString(
            file,
            "ranks=游民:3:3,士兵:10:5,队长:15:7,排长:20:10,营长:30:13," +
                "连长:40:17,旅长:50:22,师长:64:28,将军:100:35,铁锈元帅:200:0\n",
            Charsets.UTF_8,
        )

        assertEquals(expected, ExtractionConfig.load(data, Logger.getLogger("test")).ranks)
        val migrated = Files.readString(file, Charsets.UTF_8)
        assertTrue(
            migrated.contains(
                "ranks=游民:10:3,士兵:12:5,队长:16:7,排长:20:10,营长:24:13," +
                    "连长:28:17,旅长:32:22,师长:36:28,将军:40:35,铁锈元帅:44:0",
            ),
            migrated,
        )

        val custom = "ranks=游民:11:3,士兵:15:5\n"
        Files.writeString(file, custom, Charsets.UTF_8)
        val customRanks = ExtractionConfig.load(data, Logger.getLogger("test")).ranks
        assertEquals(listOf(Rank("游民", 11, 3), Rank("士兵", 15, 5)), customRanks)
        assertEquals(custom, Files.readString(file, Charsets.UTF_8))
    }
}
