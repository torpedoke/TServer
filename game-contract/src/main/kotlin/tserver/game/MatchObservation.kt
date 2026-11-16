package tserver.game

/** 本代次参赛身份；跨重连／重同步稳定，不用作连接授权或消息目标。 */
@JvmInline
value class MatchParticipantId(val value: String)

data class MatchRules(val sharedControl: Boolean)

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
    /** 对局内的官方玩家状态；战役室或未支持的实现为 null。 */
    val matchState: PlayerMatchState? = null,
    val participantId: MatchParticipantId? = null,
    /**
     * packet 110 携带的客户端指纹（客户端 preferences 里的 networkClientId）。
     * 仅是客户端声明的重连线索：会变化且可伪造，不能作为认证凭据、资产归属或权限依据。
     * AI、内部宿主、旧客户端或未采样时为 null。
     */
    val clientFingerprint: String? = null,
    val authenticatedAccount: AuthenticatedPlayerAccount? = null,
    /** Exact admitted remote connection; never inferred from slot or fingerprint. */
    val registrationConnection: tserver.room.ConnectionId? = null,
)

/** 单次游戏线程采样的玩家结果字段，不包含任何官方引擎对象。 */
data class PlayerMatchState(
    /** 官方宣布胜利的标记；不保证所有对局结束路径都会设置。 */
    val victory: Boolean,
    val defeatedByTech: Boolean,
    val wipedOut: Boolean,
    /** 投降已经执行；单位可能尚未清除，不能直接视为单位全灭。 */
    val surrendered: Boolean = false,
    val sharedControlManual: Boolean = false,
    /** 断线／挂机等官方自动共享控制状态，不代表失败。 */
    val sharedControlAutomatic: Boolean = false,
    /** 这组字段在游戏线程上实际采样时的 tick；缓存快照可能早于当前 tick。 */
    val sampledTick: Long? = null,
)

/**
 * 已确认的真实开局边界。origin 与 EngineReport.matchTimeOrigin 是同一个逻辑比赛；
 * generation 是该开局所属的技术代次，重连/quick resync 不得重新生成 origin 或名册。
 * sampledTick 取自开局冻结的游戏线程，不是宿主首次观察时刻。此事实本身不证明名单完整。
 */
data class MatchStartFacts(
    val origin: MatchTimeOrigin,
    val generation: MatchGeneration,
    val sampledTick: Long?,
)

data class MatchSnapshot(
    val sessionId: SessionId,
    val generation: MatchGeneration,
    val tick: Long?,
    val players: List<PlayerView>,
    /** 本代次已观察到的参赛玩家，包含已断开者；普通名册仍使用 [players]。 */
    val participants: List<PlayerView> = players,
    /** 已被引擎适配器确认授权的房间控制者；不是模拟主机。 */
    val controller: PlayerId? = null,
    /** null 表示尚未支持／未采样，不等于默认设置。 */
    val lobbySettings: LobbySettings? = null,
    /** 与最近一次参赛状态一同采样；null 时不能假定未开启共享控制。 */
    val matchRules: MatchRules? = null,
    /**
     * 适配器能够证明的开局参赛名单。null 代表没有完整性证据，不表示空名单。
     * 不得用首次采样的 participants 或消息收件人猜成完整名单。
     */
    val startParticipants: List<PlayerView>? = null,
    /** 官方房间队伍锁；null 表示尚未支持或未成功采样。 */
    val teamsLocked: Boolean? = null,
    /** 与本次采样匹配的真实开局；不支持或无法确认关联的后端保持 null。 */
    val startFacts: MatchStartFacts? = null,
    /** 与成员同一游戏线程边界的大厅限制；未知不等于 false/无限容量。 */
    val lobbyRules: LobbyRulesObservation? = null,
    /** Same observation boundary as the roster; failure stays visible until engine replacement. */
    val startAttempt: MatchStartAttempt? = null,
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
