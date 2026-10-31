package tserver.runtime.room.entry

import tserver.room.ConnectionRef
import tserver.room.PoolId
import tserver.room.RoomFailure

/**
 * 入口流程到宿主转移服务的窄端口；只由可信组装入口注入内建流程组件，插件拿不到。
 * 只在所属房间编排线程调用，不阻塞。目标准入账本仍是容量的最终裁决。
 */
interface EntryRouting {
    /** 为连接提交一次选池转移；该连接已有在途或结果未知的转移时不重复提交，直接返回其状态。 */
    fun route(connection: ConnectionRef, pool: PoolId): EntryRouteState

    /** 该连接最近一次转移的状态；从未提交或已 forget 时为 [EntryRouteState.Idle]。 */
    fun state(connection: ConnectionRef): EntryRouteState

    /** 连接结束或流程放弃后释放本地记录；可能已发包的转移仍按原 TransferId 对账，不撤回。 */
    fun forget(connection: ConnectionRef)
}

sealed interface EntryRouteState {
    data object Idle : EntryRouteState

    /** 选房、预留、跳转发包或等待目标接纳中。 */
    data object InFlight : EntryRouteState

    data object Admitted : EntryRouteState

    /** 本次转移确定没有生效；failure 为 null 表示原因未分类。可以在退避后重新提交。 */
    data class Rejected(val failure: RoomFailure?) : EntryRouteState

    /** 跳转可能已发出：禁止重新提交，继续查询直到对账得出结论。 */
    data object Unknown : EntryRouteState
}
