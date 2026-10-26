package tserver.plugins.autostart

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

internal data class AutoStartConfiguration(
    val enabled: Boolean = false,
    val players: Int = 10,
    val countdownSeconds: Int = 10,
) {
    companion object {
        fun load(directory: Path): AutoStartConfiguration {
            Files.createDirectories(directory)
            val file = directory.resolve("auto-start.properties")
            if (!Files.exists(file)) Files.writeString(file,
                "# 人满自动开：按真人参战人数计算；修改后重开房间生效。\n" +
                    "enabled=false\nplayers=10\ncountdownSeconds=10\n", UTF_8)
            val values = Properties().apply { Files.newBufferedReader(file, UTF_8).use(::load) }
            val enabled = values.getProperty("enabled", "false").trim().toBooleanStrictOrNull()
                ?: error("auto-start.enabled 必须为 true 或 false")
            fun integer(key: String, default: Int, range: IntRange): Int =
                values.getProperty(key, default.toString()).trim().toIntOrNull()?.takeIf { it in range }
                    ?: error("auto-start.$key 必须为 ${range.first} 到 ${range.last} 的整数")
            return AutoStartConfiguration(enabled, integer("players", 10, 2..1000),
                integer("countdownSeconds", 10, 0..3600))
        }
    }
}
