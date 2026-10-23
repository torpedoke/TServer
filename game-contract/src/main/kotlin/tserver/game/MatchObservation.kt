package tserver.game

data class PlayerView(
    val id: PlayerId,
    val generation: MatchGeneration,
    val slot: Int,
    val connected: Boolean,
    /** 真实远程人类；AI 与内部宿主均为 false，观战者仍可管理房间。 */
    val remoteHuman: Boolean,
    /** 适配器在接纳连接时分配的严格递增序号，与 slot、列表排序无关。 */
    val joinSequence: Long,
    /** 附加字段未采样时为 null；不能据 remoteHuman=false 推断它是 AI。 */
    val name: String? = null,
    val team: LobbyTeam? = null,
    val pingMillis: Int? = null,
    val ai: Boolean? = null,
    val spectator: Boolean? = null,
)

data class MatchSnapshot(
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val tick: Long?,
    val players: List<PlayerView>,
    /** 已被引擎适配器确认授权的房间控制者；不是模拟主机。 */
    val controller: PlayerId? = null,
    /** null 表示尚未支持／未采样，不等于默认设置。 */
    val lobbySettings: LobbySettings? = null,
)

interface MatchObservation {
    /** 显式查询目录，不要求每个游戏 tick 扫描地图和 Mod；null 表示未提供目录能力。 */
    fun lobbyCatalog(): LobbyCatalog? = null

    /**
     * 返回一次不可变采样。玩家标识只在 [MatchSnapshot.generation] 内有效。
     * 快照不得持有活的引擎对象。
     */
    fun snapshot(): MatchSnapshot
}
