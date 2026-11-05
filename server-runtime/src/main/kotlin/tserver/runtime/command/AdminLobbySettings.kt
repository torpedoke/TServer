package tserver.runtime.command

import tserver.game.*
import tserver.runtime.GameSession
import java.util.Locale

/** Console spelling is independent of native protocol integers. Values are translated to typed patches. */
internal enum class AdminSetting(val key: String, val values: String) {
    CREDITS("credits", "default、档位0..8，或金额1000/2000/4000/5000/10000/50000/100000/200000"),
    INCOME("income", "有限且大于0的收入倍率"),
    FOG("fog", "none/basic/los（或0/1/2）"),
    AI("ai", "very_easy/easy/normal/hard/very_hard/impossible（或-2..3，全局难度）"),
    STARTING_UNITS("startingunits", "当前服务端目录中的初始单位ID"),
    NUKES("nukes", "true/false；true允许核弹，false禁核"),
    SHARED_CONTROL("sharedcontrol", "true/false；共享控制"),
    TEAM_LOCK("teamlock", "true/false；锁定队伍"),
    FIXED_TEAMS("fixedteams", "true/false；原生固定队伍规则，不是持续编队模式"),
    SPECTATORS("spectators", "true/false；允许观战"),
    REVEALED_MAP("revealedmap", "true/false；揭示地图"),
    ROOM_LOCK("roomlock", "true/false；房间锁"),
    UNIT_CAP("unitcap", "1..1000000单位上限，以引擎校验为准"),
    ;

    companion object {
        fun fromKey(text: String): AdminSetting? = when (val value = text.lowercase(Locale.ROOT)) {
            "unit_cap" -> UNIT_CAP
            else -> entries.singleOrNull { it.key == value }
        }
    }
}

private val adminSettingArgument = object : CommandArgumentType<AdminSetting> {
    override val label = "规则（" + AdminSetting.entries.joinToString(" | ") { it.key } + ")"
    override val example = "fog"
    override fun parse(text: String, invocation: CommandInvocation): ArgumentResult<AdminSetting> =
        AdminSetting.fromKey(text)?.let { ArgumentResult.Value(it) }
            ?: ArgumentResult.Invalid("不支持此规则；请先 settings list。地图用 map set，settings reset 尚无可靠默认值语义，未实现")
}

internal fun registerAdminSettingsCommands(registry: CommandRegistry, session: GameSession) {
    registry.register("tserver", command("settings list") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
        phases = setOf(EnginePhase.LOBBY, EnginePhase.IN_MATCH)
        permission = "tserver.room.settings"
        text = "当前房间规则"
        description = "查看规则实测值和取值说明；未知不代表默认；仅控制台/房主；无 settings reset"
        examples("settings list", "settings list 2")
        val page = optional("页码", CommandTypes.integer(1), default = 1,
            purpose = "从1开始，每页5项；值来自当前快照，不推断默认值", example = "1")
        execute { context ->
            val observed = adminObservation(session, context.invocation, lobbyOnly = false)
            if (observed is AdminObservation.Rejected) return@execute observed.reply
            val snapshot = (observed as AdminObservation.Ready).snapshot
            val settings = snapshot.lobbySettings
            val rules = snapshot.lobbyRules
            fun observedValue(setting: AdminSetting): Any? = when (setting) {
                AdminSetting.CREDITS -> when (val credits = settings?.startingCredits) {
                    StartingCredits.Default -> "default"
                    is StartingCredits.Preset -> "preset:" + credits.index
                    null -> null
                }
                AdminSetting.INCOME -> settings?.incomeMultiplier
                AdminSetting.FOG -> settings?.fog?.name?.lowercase(Locale.ROOT)
                AdminSetting.AI -> settings?.aiDifficulty?.name?.lowercase(Locale.ROOT)
                AdminSetting.STARTING_UNITS -> settings?.startingUnits?.value?.let(::safeAdminText)
                AdminSetting.NUKES -> settings?.noNukes?.not()
                AdminSetting.SHARED_CONTROL -> settings?.sharedControl
                AdminSetting.TEAM_LOCK -> snapshot.teamsLocked
                AdminSetting.FIXED_TEAMS -> rules?.fixedTeams
                AdminSetting.SPECTATORS -> rules?.allowSpectators
                AdminSetting.REVEALED_MAP -> rules?.revealedMap
                AdminSetting.ROOM_LOCK -> rules?.roomLocked
                AdminSetting.UNIT_CAP -> rules?.unitCap
            }
            val entries = AdminSetting.entries.map {
                it.key + "=" + (observedValue(it) ?: "未知（未采样/不支持）") + "；" + it.values
            } + listOf(
                "map=" + (settings?.map?.let { it.type.name.lowercase(Locale.ROOT) + ":" + safeAdminText(it.id.value) } ?: "未知") + "；只读，选择地图请用 map list / map set",
                "capacity=" + (rules?.capacity ?: "未知") + "；只读的实际槽位容量，不是 unitcap",
            )
            val pages = (entries.size + 4) / 5
            val number = context[page]
            if (number > pages) return@execute CommandMessage(CommandStatus.INVALID_ARGUMENT, "页码超出范围：1 到 " + pages)
            CommandMessage(CommandStatus.SUCCESS,
                "房间规则 " + number + "/" + pages + "（代次" + snapshot.generation.value + "，settings set仅限战役室）\n" +
                    entries.drop((number - 1) * 5).take(5).joinToString("\n") +
                    "\n不提供 settings reset：尚无可靠的默认配置语义。")
        }
    })
    registry.register("tserver", command("settings set") {
        domain = CommandDomain.ROOM
        sources = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
        phases = setOf(EnginePhase.LOBBY)
        permission = "tserver.room.settings"
        text = "修改房间规则"
        description = "一次修改一项已支持规则，经权限/策略/引擎复查；settings list查看取值；不提供reset"
        examples("settings set fog los", "settings set income 2", "settings set nukes false", "settings set unitcap 500")
        val setting = required("规则", adminSettingArgument, purpose = "settings list 中的可写规则；地图请用 map set", example = "fog")
        val value = required("值", CommandTypes.text, remaining = true,
            purpose = "按 settings list 的取值；布尔接受true/false、on/off、yes/no、1/0；资金不是任意金额", example = "los")
        execute { context ->
            val observed = adminObservation(session, context.invocation)
            if (observed is AdminObservation.Rejected) return@execute observed.reply
            val selected = context[setting]
            val patch = settingPatch(selected, context[value])
                ?: return@execute CommandMessage(CommandStatus.INVALID_ARGUMENT, selected.key + " 参数无效：需要" + selected.values)
            if (patch.startingUnits != null) {
                val scope = context.invocation.scope!!
                val catalog = session.lobbyCatalog()
                if (catalog == null || catalog.generation != scope.generation || !catalog.startingUnitsAvailable) {
                    return@execute CommandMessage(CommandStatus.FAILED, "初始单位目录尚未完整确认，未执行")
                }
                if (catalog.startingUnits.none { it.id == patch.startingUnits }) return@execute CommandMessage(
                    CommandStatus.INVALID_ARGUMENT, "初始单位ID不在当前目录中；可选ID：" +
                        catalog.startingUnits.take(10).joinToString("、") { safeAdminText(it.id.value) } +
                        if (catalog.startingUnits.size > 10) "（仅显示前10项）" else "")
            }
            adminWriteReply(adminWrite(session, context.invocation, LobbyAction.UpdateSettings(patch), (observed as AdminObservation.Ready).snapshot),
                "已确认规则修改：" + selected.key + "=" + safeAdminText(context[value]),
                teamNotice = selected in setOf(AdminSetting.TEAM_LOCK, AdminSetting.FIXED_TEAMS, AdminSetting.SPECTATORS))
        }
    })
}

private fun settingPatch(setting: AdminSetting, raw: String): LobbySettingsPatch? {
    val value = raw.trim()
    fun boolean(): Boolean? = when (value.lowercase(Locale.ROOT)) {
        "true", "on", "yes", "1" -> true
        "false", "off", "no", "0" -> false
        else -> null
    }
    return when (setting) {
        AdminSetting.CREDITS -> {
            val credits = if (value.equals("default", ignoreCase = true)) StartingCredits.Default else {
                val number = value.toIntOrNull() ?: return null
                val preset = if (number in 0..8) number else when (number) {
                    4000 -> 0
                    1000 -> 2
                    2000 -> 3
                    5000 -> 4
                    10000 -> 5
                    50000 -> 6
                    100000 -> 7
                    200000 -> 8
                    else -> return null
                }
                StartingCredits.Preset(preset)
            }
            LobbySettingsPatch(startingCredits = credits)
        }
        AdminSetting.INCOME -> value.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }?.let { LobbySettingsPatch(incomeMultiplier = it) }
        AdminSetting.FOG -> when (value.lowercase(Locale.ROOT)) {
            "none", "off", "0" -> FogMode.NONE
            "basic", "on", "1" -> FogMode.BASIC
            "los", "losfog", "line_of_sight", "2" -> FogMode.LINE_OF_SIGHT
            else -> null
        }?.let { LobbySettingsPatch(fog = it) }
        AdminSetting.AI -> (AiDifficulty.entries.singleOrNull { it.name.equals(value, ignoreCase = true) }
            ?: when (value.toIntOrNull()) {
                -2 -> AiDifficulty.VERY_EASY
                -1 -> AiDifficulty.EASY
                0 -> AiDifficulty.NORMAL
                1 -> AiDifficulty.HARD
                2 -> AiDifficulty.VERY_HARD
                3 -> AiDifficulty.IMPOSSIBLE
                else -> null
            })
            ?.let { LobbySettingsPatch(aiDifficulty = it) }
        AdminSetting.STARTING_UNITS -> value.takeIf { it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl) }
            ?.let { LobbySettingsPatch(startingUnits = StartingUnitsId(it)) }
        AdminSetting.NUKES -> boolean()?.let { LobbySettingsPatch(noNukes = !it) }
        AdminSetting.SHARED_CONTROL -> boolean()?.let { LobbySettingsPatch(sharedControl = it) }
        AdminSetting.TEAM_LOCK -> boolean()?.let { LobbySettingsPatch(teamsLocked = it) }
        AdminSetting.FIXED_TEAMS -> boolean()?.let { LobbySettingsPatch(fixedTeams = it) }
        AdminSetting.SPECTATORS -> boolean()?.let { LobbySettingsPatch(allowSpectators = it) }
        AdminSetting.REVEALED_MAP -> boolean()?.let { LobbySettingsPatch(revealedMap = it) }
        AdminSetting.ROOM_LOCK -> boolean()?.let { LobbySettingsPatch(roomLocked = it) }
        AdminSetting.UNIT_CAP -> value.toIntOrNull()?.takeIf { it in 1..1_000_000 }?.let { LobbySettingsPatch(unitCap = it) }
    }
}
