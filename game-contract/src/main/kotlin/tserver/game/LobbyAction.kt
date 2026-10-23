package tserver.game

/** 标识来自适配器目录，不是任意本机文件路径或原版字段编号。 */
@JvmInline
value class LobbyMapId(val value: String)

@JvmInline
value class StartingUnitsId(val value: String)

enum class LobbyMapType { SKIRMISH, CUSTOM, SAVED_GAME }

data class LobbyMapSelection(val type: LobbyMapType, val id: LobbyMapId)

enum class AiDifficulty { VERY_EASY, EASY, NORMAL, HARD, VERY_HARD, IMPOSSIBLE }

enum class FogMode { NONE, BASIC, LINE_OF_SIGHT }

sealed interface StartingCredits {
    data object Default : StartingCredits
    /** 实际金额；0 是零资金，不是原版的默认档位编号。 */
    data class Amount(val credits: Int) : StartingCredits
}

sealed interface LobbyTeam {
    data object Auto : LobbyTeam
    /** 逻辑队伍索引从 0 开始；A/B、1/2 与原版特殊编号由适配器翻译。 */
    data class Fixed(val index: Int) : LobbyTeam
}

sealed interface LobbyPosition {
    data class Slot(val index: Int) : LobbyPosition
    /** 观战是明确的语义，不让上层传 -2、-3 等协议数字。 */
    data object Spectator : LobbyPosition
}

/** null 表示该字段不修改；不是重置为默认。适配器必须先校验整批，再执行。 */
data class LobbySettingsPatch(
    val map: LobbyMapSelection? = null,
    val aiDifficulty: AiDifficulty? = null,
    val startingUnits: StartingUnitsId? = null,
    val fog: FogMode? = null,
    val startingCredits: StartingCredits? = null,
    val incomeMultiplier: Float? = null,
    val noNukes: Boolean? = null,
    val sharedControl: Boolean? = null,
)

sealed interface LobbyAction {
    data class UpdateSettings(val patch: LobbySettingsPatch) : LobbyAction
    data object AddAi : LobbyAction
    /** 目标是当前名册中的玩家或 AI；真人断开和 AI 清理交给官方执行器。 */
    data class RemovePlayer(val player: PlayerId) : LobbyAction
    data class MovePlayer(val player: PlayerId, val position: LobbyPosition) : LobbyAction
    data class SetTeam(val player: PlayerId, val team: LobbyTeam) : LobbyAction
}

/** 内部可信上下文，不是允许 HTTP、插件或聊天文本自行认领的角色字段。 */
sealed interface RoomActor {
    data object Server : RoomActor
    data class Player(val id: PlayerId) : RoomActor
}

data class LobbyRequest(
    val actor: RoomActor,
    val generation: MatchGeneration,
    val action: LobbyAction,
)
