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
    /** 引擎默认档位；具体金额由客户端按档位显示，不由服务端换算。 */
    data object Default : StartingCredits
    /**
     * 官方 0..8 预设档位索引。**不是现金金额**：官方规则字段存的就是档位，
     * 客户端发来的金额（如 200000）由适配器按档位表翻译，未知金额直接拒绝。
     */
    data class Preset(val index: Int) : StartingCredits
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
    val teamsLocked: Boolean? = null,
)

sealed interface LobbyAction {
    data class UpdateSettings(val patch: LobbySettingsPatch) : LobbyAction
    data object AddAi : LobbyAction
    /** 目标是当前名册中的玩家或 AI；真人断开和 AI 清理交给官方执行器。 */
    data class RemovePlayer(val player: PlayerId) : LobbyAction
    /** team=null 不显式指定队伍，由适配器按现有队伍及观战/固定队伍规则处理；expectedSlot 防止排队期间目标已换位。 */
    data class MovePlayer(val player: PlayerId, val position: LobbyPosition,
        val team: LobbyTeam? = null, val expectedSlot: Int? = null,
        /** Plugin single-player moves cannot silently swap an unrelated occupant. */
        val allowSwap: Boolean = true) : LobbyAction
    data class SetTeam(val player: PlayerId, val team: LobbyTeam, val expectedSlot: Int? = null) : LobbyAction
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
