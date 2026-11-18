package tserver.api

/** 宿主会话线程每轮发布；未知 AI/观战状态保留 null，不能当作参战真人。 */
data class AutomationPlayer(
    val id: String,
    val slot: Int,
    val connected: Boolean,
    val remoteHuman: Boolean,
    val ai: Boolean?,
    val spectator: Boolean?,
)

/**
 * 本轮自动化观察事实；同步占位参与复制、相等性和解构。
 * 操作只接受当前观察回调借出的原始快照，复制件或自行构造的等值快照不授予操作权限。
 */
data class AutomationSnapshot(
    val scope: MessageScope,
    val players: List<AutomationPlayer>,
    /** 宿主快照中的当前房主；null 表示无房主。用于插件判断房主是否仍在场。 */
    val controller: String? = null,
    /** 尚未完成游戏注册的有效模组同步占位；不能作为已经参战的真人计数。 */
    val syncPending: Int = 0,
    /** Current correlated attempt; FAILED requires explicit room reconstruction, never automatic retry. */
    val startAttempt: RoomStartAttempt? = null,
) {
    init {
        require(syncPending >= 0) { "syncPending must be non-negative" }
    }
}

fun interface RoomAutomationListener { fun observe(snapshot: AutomationSnapshot) }

enum class RoomStartResult { ACCEPTED, STALE, WRONG_PHASE, UNAVAILABLE, FAILED }

enum class LobbyAutomationResult {
    ACCEPTED,
    STALE,
    WRONG_PHASE,
    NOT_ALLOWED,
    INVALID_ARGUMENT,
    CONFLICT,
    UNAVAILABLE,
    FAILED,
}

/**
 * 房间级自动化窄接口。每租约最多一个观察者，由宿主驱动，不创建插件线程。
 * 开局只允许在观察回调内使用该次快照；宿主重新核对名册、阶段、代次、同步占位和租约。
 * ACCEPTED 仅代表进入本轮宿主执行队列，实际开局以执行回执及之后的阶段事实为准。
 * 对局内消息快照短暂不可用时，宿主可沿用同会话/代次/阶段已确认的实例标识继续回调；
 * players 仍来自本轮引擎快照，该回调不证明消息收件人可用。大厅开局不使用此降级路径。
 */
interface PluginRoomAutomation {
    /**
     * API 10. Drain this lease's bounded execution receipts on its host thread.
     * Requests accepted in observe are executed only after the observation boundary closes.
     * An empty batch does not prove execution completed.
     */
    fun drainExecutions(): AutomationExecutionBatch = AutomationExecutionBatch(supported = false)

    /** 每个可用的宿主观察边界都回调；需要时间推进的自动化继续使用此入口。 */
    fun subscribe(listener: RoomAutomationListener): Registration

    /**
     * 首个可用观察边界及后续有效事实、作用域或本租约执行结果变化时回调，不因 tick/ping 唤醒。
     * 事实包括完整名册（含 AI、观战、连接、槽位、队伍）、房主、同步占位、大厅设置/规则及能力/目录。
     * 采样不可用时不伪造空名册，恢复后重新回调。与 [subscribe] 共用每租约一个观察者的限制。
     * 每次仍只借出当前观察回调的原始快照，不授予事件或命令回调使用旧快照的权限。
     */
    fun subscribeChanges(listener: RoomAutomationListener): Registration =
        throw UnsupportedCapabilityException(HostCapability.ROOM_AUTOMATION)

    /**
     * 在下一可用的宿主观察边界唤醒现有观察者，不立即采样或重入回调。
     * 仅宿主线程上的有效租约且已有订阅时返回 true；多次请求合并，回调中的请求留待下一边界。
     */
    fun requestObservation(): Boolean = false

    /** Current borrowed observation only; ACCEPTED is queue admission, inspect execution receipts.
     * Applied pause does not acknowledge client readiness. UNKNOWN must not be retried blindly. */
    fun requestGamePause(snapshot: AutomationSnapshot, paused: Boolean): RoomStartResult = RoomStartResult.UNAVAILABLE

    fun requestStart(snapshot: AutomationSnapshot): RoomStartResult

    object Unsupported : PluginRoomAutomation {
        override fun subscribe(listener: RoomAutomationListener): Registration =
            throw UnsupportedCapabilityException(HostCapability.ROOM_AUTOMATION)
        override fun requestStart(snapshot: AutomationSnapshot): RoomStartResult = RoomStartResult.UNAVAILABLE
    }

    /**
     * 从当前观察回调请求整局返回战役室。只允许使用同一次 observe 的快照；
     * 宿主持久化代次、阶段与租约校验，ACCEPTED 只代表进入宿主执行队列，完成以
     * [RoomEvent.ReturnedToLobby] 为准。
     * 请求实际执行并被生命周期执行器受理后，延时倒计时内也会拒绝单位/资源读取；
     * 依赖最终样本的业务应在提交前取样，按恢复需要保存。
     * 内部构建新增接口：插件 JAR 须与提供本方法的宿主同包升级。
     */
    fun requestReturnToLobby(snapshot: AutomationSnapshot, delaySeconds: Int = 0): RoomReturnResult =
        RoomReturnResult.UNAVAILABLE

    /**
     * 大厅队伍编排写入口。默认不支持，API 9 插件可按宿主能力探测后使用。
     *
     * 每个请求都必须使用同一次 [RoomAutomationListener.observe] 收到的快照。
     * 宿主在执行前重新核对租约、执行线程、会话/代次/实例、阶段和真实名册。
     * [LobbyAutomationResult.ACCEPTED] 仅表示内部大厅动作已进入本轮宿主执行队列，不代表引擎已执行，也不代表
     * 所有客户端已经观察到新队伍或位置。
     */
    val lobbyAutomation: PluginLobbyAutomation get() = PluginLobbyAutomation.Unsupported
}

/** 大厅编排使用玩家、地图和规则的公共值类型，不泄漏引擎 actor 或协议数字。 */
interface PluginLobbyAutomation {
    /** API 11: frozen facts of this exact observe callback; never performs directory IO. */
    fun snapshot(snapshot: AutomationSnapshot): LobbyStateResult = LobbyStateResult.Rejected(LobbyPlanCode.UNSUPPORTED)

    /** API 11: all preconditions checked first, then bounded steps and authoritative readback; no rollback.
     * Budget-limited PENDING steps resume FIFO in later observation boundaries after full lease/scope/fact checks.
     * Confirmed steps are never repeated; a pending plan blocks start requests until it completes or is cancelled.
     * operationKey is lease/scope-local, 1..128 printable ASCII characters. Current-scope keys are never evicted to permit retries.
     * Identical full requests return the same ID; a full ledger rejects admission rather than silently executing again. Old-scope keys retire only after the host
     * observes a different valid session/generation; old snapshots are rejected. Results retain at most 1024 operations per session,
     * evicting only terminal old-scope/closed-lease results. No process-restart durability is promised. */
    fun submit(snapshot: AutomationSnapshot, operationKey: String, plan: LobbyPlan): LobbyPlanSubmission =
        LobbyPlanSubmission.Rejected(LobbyPlanCode.UNSUPPORTED)

    /** API 11: host-thread, lease-local, nondestructive query; independent of drainExecutions(). */
    fun operation(id: LobbyOperationId): LobbyPlanLookup = LobbyPlanLookup.Rejected(LobbyPlanCode.UNSUPPORTED)

    /** API 11: host-thread cancellation of not-yet-executing steps only. UNKNOWN is never cleared. */
    fun cancel(id: LobbyOperationId): LobbyCancelResult = LobbyCancelResult.Rejected(LobbyPlanCode.UNSUPPORTED)

    /** 同一轮真实名册的槽位、队伍和连接状态；不缓存旧回调中的事实。
     * 本回调排队的写入不会反映在返回值中，必须等后续观察/执行回执。 */
    fun players(snapshot: AutomationSnapshot): LobbyPlayersResult

    fun setTeam(snapshot: AutomationSnapshot, playerId: String, team: Int,
                expectedSlot: Int? = null): LobbyAutomationResult

    /**
     * 单玩家移动；slot=null请求观战，team=null不显式覆盖引擎的观战/普通队伍规则。
     * 不交换已占用位置。宿主绑定本轮原位置；换位后要再次定位请等下一轮事实。
     */
    fun movePlayer(snapshot: AutomationSnapshot, playerId: String, slot: Int? = null,
                   team: Int? = null, expectedSlot: Int? = null): LobbyAutomationResult

    /**
     * API 21: select a catalogue map in the current lobby. Requires the selected settings writer.
     * Use the original snapshot of the current observe callback; no command/IO callback may reuse it.
     * ACCEPTED means queued only. Drain executions and confirm the next lobby snapshot before starting.
     * NOT_ALLOWED means this plugin is not the selected room.spec.writers.settings owner.
     * INVALID_ARGUMENT includes malformed IDs, maps absent from the catalogue and disabled map types.
     * UNAVAILABLE includes missing catalogue/settings facts and unsupported saved-game selection.
     * This does not persist a server default: first-lobby and return-to-lobby policy belongs to the plugin.
     */
    fun setMap(snapshot: AutomationSnapshot, map: LobbyMapSelection): LobbyAutomationResult

    /** Map selection is separate from rule changes; use [setMap] for maps. */
    fun updateSettings(snapshot: AutomationSnapshot,
                       aiDifficulty: LobbyAiDifficulty? = null, startingUnits: String? = null,
                       fog: LobbyFogMode? = null, startingCredits: LobbyStartingCredits? = null,
                       incomeMultiplier: Float? = null, noNukes: Boolean? = null,
                       sharedControl: Boolean? = null, teamsLocked: Boolean? = null): LobbyAutomationResult

    object Unsupported : PluginLobbyAutomation {
        override fun players(snapshot: AutomationSnapshot): LobbyPlayersResult =
            LobbyPlayersResult.Rejected(LobbyAutomationResult.UNAVAILABLE)

        override fun setTeam(snapshot: AutomationSnapshot, playerId: String, team: Int,
                             expectedSlot: Int?): LobbyAutomationResult = LobbyAutomationResult.UNAVAILABLE

        override fun movePlayer(snapshot: AutomationSnapshot, playerId: String, slot: Int?,
                                team: Int?, expectedSlot: Int?): LobbyAutomationResult =
            LobbyAutomationResult.UNAVAILABLE

        override fun setMap(snapshot: AutomationSnapshot, map: LobbyMapSelection): LobbyAutomationResult =
            LobbyAutomationResult.UNAVAILABLE

        override fun updateSettings(
            snapshot: AutomationSnapshot,
            aiDifficulty: LobbyAiDifficulty?,
            startingUnits: String?,
            fog: LobbyFogMode?,
            startingCredits: LobbyStartingCredits?,
            incomeMultiplier: Float?,
            noNukes: Boolean?,
            sharedControl: Boolean?,
            teamsLocked: Boolean?,
        ): LobbyAutomationResult = LobbyAutomationResult.UNAVAILABLE
    }
}

data class LobbyPlayerState(
    val playerId: String,
    val slot: Int,
    val team: Int?,
    val connected: Boolean,
    val ai: Boolean?,
    val spectator: Boolean?,
)

sealed interface LobbyPlayersResult {
    data class Available(
        val players: List<LobbyPlayerState>,
        /** null 表示宿主尚未提供可信的锁定采样，不能当作未锁定或已锁定。 */
        val teamsLocked: Boolean? = null,
    ) : LobbyPlayersResult
    data class Rejected(val reason: LobbyAutomationResult) : LobbyPlayersResult
}

/** 与内部 lobby-contract 解耦的稳定配置值。 */
enum class LobbyMapType { SKIRMISH, CUSTOM, SAVED_GAME }
data class LobbyMapSelection(val type: LobbyMapType, val id: String)
enum class LobbyAiDifficulty { VERY_EASY, EASY, NORMAL, HARD, VERY_HARD, IMPOSSIBLE }
enum class LobbyFogMode { NONE, BASIC, LINE_OF_SIGHT }
sealed interface LobbyStartingCredits {
    data object Default : LobbyStartingCredits
    data class Preset(val index: Int) : LobbyStartingCredits
}
