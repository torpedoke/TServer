package tserver.plugins.searchwithdraw

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.plugins.extraction.shared.ExtractionConfig
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Logger

/** 默认配置必须覆盖原版基础采矿建筑：`units/extractor/extractor.ini` 的 `[core] name` 是 `extractorT1`。 */
class ExtractionConfigDefaultsTest {
    @Test
    fun `default extractor types include the vanilla tier one internal name`(@TempDir data: Path) {
        val config = ExtractionConfig.load(data, Logger.getLogger("test"))
        assertTrue(config.extractorTypes.contains("extractorT1"), config.extractorTypes.toString())
        assertTrue(config.extractorTypes.contains("extractorT2"))
        assertTrue(config.extractorTypes.contains("extractorT3"))
        assertFalse(config.extractorTypes.contains("extractorT4"))

        val written = Files.readString(
            ExtractionConfig.sharedDirectory(data).resolve("search-withdraw.properties"),
            Charsets.UTF_8,
        )
        assertTrue(written.contains("extractorT1"), written)
    }
}
