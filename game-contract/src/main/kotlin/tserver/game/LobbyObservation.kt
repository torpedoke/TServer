package tserver.game

/** 仅在完整采样成功时提供；不填充虚假的默认规则。 */
data class LobbySettings(
    val map: LobbyMapSelection,
    val aiDifficulty: AiDifficulty,
    val startingUnits: StartingUnitsId,
    val fog: FogMode,
    val startingCredits: StartingCredits,
    val incomeMultiplier: Float,
    val noNukes: Boolean,
    val sharedControl: Boolean,
)

data class LobbyMapOption(val selection: LobbyMapSelection, val title: String)

data class StartingUnitsOption(val id: StartingUnitsId, val title: String)

/** 由官方目录采样得到，只读且不持有引擎对象；不能将不存在的选项补成可选。 */
data class LobbyCatalog(
    val generation: MatchGeneration,
    val maps: List<LobbyMapOption>,
    val startingUnits: List<StartingUnitsOption>,
    /** 关闭的来源既不出现在列表中，也不能通过原版回调或命令绕过目录选图。 */
    val disabledMapTypes: Set<LobbyMapType> = emptySet(),
    /** True only when startingUnits was sampled from a real complete directory. */
    val startingUnitsAvailable: Boolean = false,
)

/** Independently sampled lobby rules; every missing field remains unknown. */
data class LobbyRulesObservation(
    val fixedTeams: Boolean? = null,
    val allowSpectators: Boolean? = null,
    val capacity: Int? = null,
    val revealedMap: Boolean? = null,
    val roomLocked: Boolean? = null,
    /** Actual network/host unit limit; null if absent, inconsistent or not sampled. Not the lobby capacity. */
    val unitCap: Int? = null,
)
