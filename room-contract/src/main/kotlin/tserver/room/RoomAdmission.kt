package tserver.room

data class ReservationRequest(
    val transfer: TransferId,
    val source: ConnectionRef,
    val target: RoomRef,
    val compatibility: CompatibilityKey,
    val budget: RequestBudget,
)

data class ReservationGrant(
    val id: ReservationId,
    val transfer: TransferId,
    val target: RoomRef,
    /** 只允许干净的目标地址；凭据在发包时由宿主附加。 */
    val endpoint: RedirectEndpoint,
    val token: HandoffToken,
) { init { require(endpoint.query == null) } }

enum class ReservationState { RESERVED, CLAIMED, ADMITTED, CANCELLED, EXPIRED, FAILED }

data class ReservationSnapshot(
    val id: ReservationId,
    val transfer: TransferId,
    val target: RoomRef,
    val state: ReservationState,
    val connection: ConnectionRef? = null,
)

/** 源方可访问的准入控制面；没有“宣告目标已接纳”操作。 */
interface AdmissionClient {
    fun reserve(request: ReservationRequest): RoomCall<ReservationGrant>
    fun lookup(target: RoomRef, transfer: TransferId): RoomCall<ReservationSnapshot>
    /** 只取消尚未认领的预留；CLAIMED 后由目标握手的事实驱动清理。 */
    fun cancel(target: RoomRef, transfer: TransferId): RoomCall<Unit>
}
