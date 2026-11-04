package tserver.plugins.fixedteams

import tserver.api.TeamLayoutSpec
import tserver.api.TeamLayouts
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

internal data class FixedTeamsConfiguration(
    val enabled: Boolean = false,
    val lockTeams: Boolean = true,
    val assignments: Map<Int, Int> = emptyMap(),
    val mode: TeamLayoutSpec? = null,
    val includeAi: Boolean = true,
    /** Zero-based ordinary slot. Null disables one-time, per-host AI initialization. */
    val bootstrapAiSlot: Int? = null,
) {
    init {
        require(assignments.keys.all { it >= 0 }) { "槽位必须是非负整数" }
        require(assignments.values.all { it in 0..99 }) { "队伍必须是 0 到 99 的整数" }
        require(mode == null || assignments.isEmpty()) { "mode 与 slot.* 不能同时配置" }
        require(bootstrapAiSlot == null || bootstrapAiSlot >= 0) { "bootstrapAiSlot 必须是非负整数（0-based）" }
        require(bootstrapAiSlot == null || mode == null) { "bootstrapAiSlot 只支持 slot.* 槽位映射，不能与 mode 同时配置" }
        require(bootstrapAiSlot == null || bootstrapAiSlot in assignments) { "bootstrapAiSlot 必须有对应的 slot.<槽位>=<队伍> 映射" }
    }

    fun assignmentFor(slot: Int): Int? = assignments[slot]

    companion object {
        fun load(directory: Path): FixedTeamsConfiguration {
            Files.createDirectories(directory)
            val file = directory.resolve("fixed-teams.properties")
            if (!Files.exists(file)) {
                Files.writeString(file,
                    "# 固定分队：mode=ffa / 2t / 3t / 2v2v2v2；只在名册等事实变化时调整。\n" +
                        "# mode 留空时使用 slot.<槽位>=<队伍>；不要同时配置两种规则。\n" +
                        "enabled=false\nlockTeams=true\nmode=\nincludeAi=true\nbootstrapAiSlot=\n" +
                        "# slot.0=0\n# slot.1=1\n", UTF_8)
            }
            val values = Properties().apply { Files.newBufferedReader(file, UTF_8).use(::load) }
            require(values.stringPropertyNames().all { it in setOf("enabled", "lockTeams", "mode", "includeAi", "bootstrapAiSlot") || it.startsWith(SLOT_PREFIX) }) {
                "fixed-teams 配置含未知键；支持 enabled、lockTeams、mode、includeAi、bootstrapAiSlot、slot.*"
            }
            val enabled = boolean(values, "enabled", false)
            val lockTeams = boolean(values, "lockTeams", true)
            val includeAi = boolean(values, "includeAi", true)
            val rawBootstrap = values.getProperty("bootstrapAiSlot", "").trim()
            val bootstrapAiSlot = rawBootstrap.takeIf { it.isNotEmpty() }?.let {
                it.toIntOrNull() ?: error("fixed-teams.bootstrapAiSlot 必须是非负整数（0-based）或留空")
            }
            val rawMode = values.getProperty("mode", "").trim()
            val mode = rawMode.takeIf { it.isNotEmpty() }?.let { text ->
                val parsed = TeamLayouts.parse(text) ?: error("fixed-teams.mode 无效：使用 2t、3t、ffa、spectators 或 2v2v2v2")
                TeamLayoutSpec(parsed.kind, parsed.sizes, includeAi)
            }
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
            return FixedTeamsConfiguration(enabled, lockTeams, assignments, mode, includeAi, bootstrapAiSlot)
        }

        private fun boolean(values: Properties, key: String, default: Boolean): Boolean =
            values.getProperty(key, default.toString()).trim().toBooleanStrictOrNull()
                ?: error("fixed-teams.$key 必须为 true 或 false")

        private const val SLOT_PREFIX = "slot."
    }
}
