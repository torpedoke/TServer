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

data class AutomationSnapshot(
    val scope: MessageScope,
    val players: List<AutomationPlayer>,
    /** 宿主快照中的当前房主；null 表示无房主。用于插件判断房主是否仍在场。 */
    val controller: String? = null,
)

fun interface RoomAutomationListener { fun observe(snapshot: AutomationSnapshot) }

enum class RoomStartResult { ACCEPTED, STALE, WRONG_PHASE, UNAVAILABLE, FAILED }

/** 自动结束原因；插件自定义模式只接收宿主已确认的触发事实。 */
enum class RoomLifecycleTrigger { MATCH_RESULT, EMPTY_ROOM }

/** 自定义模式只能从宿主内置动作中选择，不能直接取得引擎或 RoomHost。 */
enum class RoomLifecycleAction { RETURN_TO_LOBBY, CLOSE_ROOM, RESTART_ROOM, OPEN_ROOM }

data class RoomLifecycleModeContext(
    val trigger: RoomLifecycleTrigger,
    val generation: Long,
    val players: List<AutomationPlayer>,
)

/** 返回 null 表示本次暂不结束，宿主会在下一次成功房间循环中重新询问。 */
fun interface RoomLifecycleModeHandler {
    fun decide(context: RoomLifecycleModeContext): RoomLifecycleAction?
}

/**
 * 插件模式 ID 使用插件命名空间，配置中写作 `<plugin-id>:<name>`。
 * 名称限小写字母、数字、下划线和短横线，首字符必须是字母。
 */
data class RoomLifecycleModeDefinition(
    val name: String,
    val description: String,
    val handler: RoomLifecycleModeHandler,
)

/**
 * 房间级自动化窄接口。每租约最多一个观察者，由宿主驱动，不创建插件线程。
 * 开局只允许在观察回调内使用该次快照；宿主重新核对名册、阶段、代次和租约。
 * ACCEPTED 仅代表已提交，实际开局以之后的阶段事实为准。
 * 对局内消息快照短暂不可用时，宿主可沿用同会话/代次/阶段已确认的实例标识继续回调；
 * players 仍来自本轮引擎快照，该回调不证明消息收件人可用。大厅开局不使用此降级路径。
 */
interface PluginRoomAutomation {
    fun subscribe(listener: RoomAutomationListener): Registration
    fun requestStart(snapshot: AutomationSnapshot): RoomStartResult

    /**
     * 注册插件命名空间下的结束模式。注册随当前插件租约失效；
     * 插件热更新、停用或房间重建后必须重新注册。
     */
    fun registerLifecycleMode(mode: RoomLifecycleModeDefinition): Registration =
        error("宿主不支持可扩展房间生命周期模式")

    /**
     * 在本次对局观察回调内暂缓宿主的结果/空房自动返厅，供结算尚未持久化时使用。
     * 下次成功回调须再次声明；消息采样中断时保留上次声明，换代、退订或停用自动失效。
     * 不取消已提交的返厅，不阻止管理员操作；false 表示当前调用无效或宿主不支持。
     */
    fun deferAutomaticReturn(snapshot: AutomationSnapshot): Boolean = false

    /**
     * 从当前观察回调请求整局返回战役室。只允许使用同一次 observe 的快照；
     * 宿主持久化代次、阶段与租约校验，ACCEPTED 只代表已提交，完成以
     * [RoomEvent.ReturnedToLobby] 为准。
     * 内部构建新增接口：插件 JAR 须与提供本方法的宿主同包升级。
     */
    fun requestReturnToLobby(snapshot: AutomationSnapshot, delaySeconds: Int = 0): RoomReturnResult =
        RoomReturnResult.UNAVAILABLE

    /**
     * 在本次观察回调内把房主让给当前在线的真人（如 `.afk` 夺权到期）。
     * 只允许战役室；宿主重新校验阶段、代次与目标在线状态。
     * 成功后的手动房主优先于自动选主，直到该玩家离开，避免每轮刷新把房主改回。
     */
    fun requestControllerTransfer(snapshot: AutomationSnapshot, playerId: String): RoomHostTransferResult =
        RoomHostTransferResult.UNSUPPORTED
}
