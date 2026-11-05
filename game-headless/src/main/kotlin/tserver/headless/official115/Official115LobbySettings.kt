package tserver.headless.official115

import tserver.game.AiDifficulty
import tserver.game.FogMode
import tserver.game.LobbySettingsPatch
import tserver.game.StartingCredits
import tserver.game.StartingUnitsId

/**
 * 原版 Game Options 的聊天命令翻译层。
 *
 * 客户端把界面上的每一项改动发成一条 `-qc` 命令（实测原文：`-qc -credits 200000`、
 * `-qc -nukes false`、`-qc -fog off` 等）。这里只做**类型翻译**，不写引擎：
 * 写到官方字段、回播客户端、权限与代次校验都在适配器与引擎层。
 *
 * 语义取值对照旧 Server 的 `RoomRuleQuickCommands`；其中两条容易写错：
 * 资金是**金额→档位**（不是直接写金额），禁核是**取反**（客户端发的是“允许核弹”）。
 */
internal object Official115LobbySettings {
    /** 支持的房间规则命令名（小写）。地图由目录单独解析，见 [isMapCommand]。 */
    val RULE_COMMANDS: Set<String> = setOf(
        "credits", "income", "fog", "ai", "startingunits", "nukes", "sharedcontrol",
        "revealedmap", "teamlock", "roomlock", "spectators", "unitcap", "unit_cap",
    )

    const val MAP_COMMAND: String = "map"

    /** 命令 → 契约补丁；无法解析（未知值、越界）返回 null，由调用方明确拒绝。 */
    fun patch(command: String, argument: String): LobbySettingsPatch? {
        val value = argument.trim()
        if (value.isEmpty()) return null
        return when (command.lowercase()) {
            "credits" -> creditsPreset(value)?.let { LobbySettingsPatch(startingCredits = StartingCredits.Preset(it)) }
            "income" -> value.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }
                ?.let { LobbySettingsPatch(incomeMultiplier = it) }
            "fog" -> fogMode(value)?.let { LobbySettingsPatch(fog = it) }
            "ai" -> aiDifficulty(value)?.let { LobbySettingsPatch(aiDifficulty = it) }
            "startingunits" -> value.toIntOrNull()?.takeIf { it in 0..255 }
                ?.let { LobbySettingsPatch(startingUnits = StartingUnitsId(it.toString())) }
            // 客户端发的是“核弹是否允许”，契约存的是 noNukes，必须取反。
            "nukes" -> booleanValue(value)?.let { allowed -> LobbySettingsPatch(noNukes = !allowed) }
            "sharedcontrol" -> booleanValue(value)?.let { LobbySettingsPatch(sharedControl = it) }
            "teamlock" -> booleanValue(value)?.let { LobbySettingsPatch(teamsLocked = it) }
            "spectators" -> booleanValue(value)?.let { LobbySettingsPatch(allowSpectators = it) }
            "revealedmap" -> booleanValue(value)?.let { LobbySettingsPatch(revealedMap = it) }
            "roomlock" -> booleanValue(value)?.let { LobbySettingsPatch(roomLocked = it) }
            "unitcap", "unit_cap" -> value.toIntOrNull()?.takeIf { it in 1..1_000_000 }
                ?.let { LobbySettingsPatch(unitCap = it) }
            else -> null
        }
    }

    /** 官方 0..8 预设档位表：0..8 视为档位，常见金额反查成档位。 */
    fun creditsPreset(raw: String): Int? {
        val text = raw.trim().removePrefix("$").trim()
        val value = text.toIntOrNull() ?: return null
        if (value in 0..8) return value
        return when (value) {
            4000 -> 0
            1000 -> 2
            2000 -> 3
            5000 -> 4
            10000 -> 5
            50000 -> 6
            100000 -> 7
            200000 -> 8
            else -> null
        }
    }

    fun fogMode(raw: String): FogMode? = when (raw.trim().lowercase()) {
        "off", "none", "0" -> FogMode.NONE
        "basic", "on", "1" -> FogMode.BASIC
        "los", "losfog", "2" -> FogMode.LINE_OF_SIGHT
        else -> null
    }

    fun aiDifficulty(raw: String): AiDifficulty? = when (raw.trim().toIntOrNull()) {
        -2 -> AiDifficulty.VERY_EASY
        -1 -> AiDifficulty.EASY
        0 -> AiDifficulty.NORMAL
        1 -> AiDifficulty.HARD
        2 -> AiDifficulty.VERY_HARD
        3 -> AiDifficulty.IMPOSSIBLE
        else -> null
    }

    fun booleanValue(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "true", "on", "yes", "1" -> true
        "false", "off", "no", "0" -> false
        else -> null
    }

    /**
     * 契约补丁 → 官方房间规则键值（键名沿用旧 Server 的稳定 snake_case）。
     * 一次补丁里的字段会作为**一批**写入，只回播一次。地图不在此层，
     * 需要目录翻译为地图选择，再交给引擎更新地图类型与两处路径。
     */
    fun rules(patch: LobbySettingsPatch): Map<String, String> {
        val rules = LinkedHashMap<String, String>()
        patch.startingCredits?.let { credits ->
            rules["starting_credits"] = when (credits) {
                StartingCredits.Default -> "0"
                is StartingCredits.Preset -> credits.index.toString()
            }
        }
        patch.fog?.let { rules["fog"] = fogValue(it).toString() }
        patch.aiDifficulty?.let { rules["ai_difficulty"] = aiValue(it).toString() }
        patch.startingUnits?.let { rules["starting_units"] = it.value }
        patch.incomeMultiplier?.let { rules["income_multiplier"] = it.toString() }
        patch.noNukes?.let { rules["no_nukes"] = it.toString() }
        patch.sharedControl?.let { rules["shared_control"] = it.toString() }
        patch.teamsLocked?.let { rules["team_lock"] = it.toString() }
        patch.fixedTeams?.let { rules["fixed_ally_teams"] = it.toString() }
        patch.allowSpectators?.let { rules["allow_spectators"] = it.toString() }
        patch.revealedMap?.let { rules["revealed_map"] = it.toString() }
        patch.roomLocked?.let { rules["room_lock"] = it.toString() }
        patch.unitCap?.let { rules["unit_cap"] = it.toString() }
        return rules
    }

    fun fogValue(mode: FogMode): Int = when (mode) {
        FogMode.NONE -> 0
        FogMode.BASIC -> 1
        FogMode.LINE_OF_SIGHT -> 2
    }

    fun aiValue(difficulty: AiDifficulty): Int = when (difficulty) {
        AiDifficulty.VERY_EASY -> -2
        AiDifficulty.EASY -> -1
        AiDifficulty.NORMAL -> 0
        AiDifficulty.HARD -> 1
        AiDifficulty.VERY_HARD -> 2
        AiDifficulty.IMPOSSIBLE -> 3
    }

    /** 地图命令交由适配器查询目录并生成有类型的地图补丁。 */
    fun isMapCommand(command: String): Boolean = command.equals(MAP_COMMAND, ignoreCase = true)
}
