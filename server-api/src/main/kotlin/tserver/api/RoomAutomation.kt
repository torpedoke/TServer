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

data class AutomationSnapshot(val scope: MessageScope, val players: List<AutomationPlayer>)

fun interface RoomAutomationListener { fun observe(snapshot: AutomationSnapshot) }

enum class RoomStartResult { ACCEPTED, STALE, WRONG_PHASE, UNAVAILABLE, FAILED }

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
}
