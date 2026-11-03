package tserver.plugins.fixedteams

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

internal data class FixedTeamsConfiguration(
    val enabled: Boolean = false,
    val lockTeams: Boolean = true,
    val assignments: Map<Int, Int> = emptyMap(),
) {
    init {
        require(assignments.keys.all { it >= 0 }) { "槽位必须是非负整数" }
        require(assignments.values.all { it in 0..99 }) { "队伍必须是 0 到 99 的整数" }
    }

    fun assignmentFor(slot: Int): Int? = assignments[slot]

    companion object {
        fun load(directory: Path): FixedTeamsConfiguration {
            Files.createDirectories(directory)
            val file = directory.resolve("fixed-teams.properties")
            if (!Files.exists(file)) {
                Files.writeString(file,
                    "# 固定分队：使用 slot.<槽位>=<队伍>；未列出的槽位保留官方自动队伍。\n" +
                        "enabled=false\nlockTeams=true\n" +
                        "# slot.0=0\n# slot.1=1\n",
                    UTF_8)
            }
            val values = Properties().apply { Files.newBufferedReader(file, UTF_8).use(::load) }
            val enabled = boolean(values, "enabled", false)
            val lockTeams = boolean(values, "lockTeams", true)
            val assignments = values.stringPropertyNames()
                .filter { it.startsWith(SLOT_PREFIX) }
                .associate { key ->
                    val slot = key.removePrefix(SLOT_PREFIX).trim().toIntOrNull()
                        ?: error("fixed-teams.$key 的槽位无效")
                    val team = values.getProperty(key).trim().toIntOrNull()
                        ?: error("fixed-teams.$key 的队伍无效")
                    require(slot >= 0) { "fixed-teams.$key 的槽位不能为负数" }
                    require(team in 0..99) { "fixed-teams.$key 的队伍必须为 0 到 99" }
                    slot to team
                }
            require(assignments.size == values.stringPropertyNames().count { it.startsWith(SLOT_PREFIX) }) {
                "fixed-teams 存在重复槽位"
            }
            return FixedTeamsConfiguration(enabled, lockTeams, assignments)
        }

        private fun boolean(values: Properties, key: String, default: Boolean): Boolean =
            values.getProperty(key, default.toString()).trim().toBooleanStrictOrNull()
                ?: error("fixed-teams.$key 必须为 true 或 false")

        private const val SLOT_PREFIX = "slot."
    }
}
