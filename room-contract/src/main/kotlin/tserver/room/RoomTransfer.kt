package tserver.room

data class TransferRequest(
    val id: TransferId,
    val source: ConnectionRef,
    val route: RouteRequest,
    val budget: RequestBudget,
)

enum class TransferState {
    SELECTING, RESERVING, REDIRECTING, AWAITING_ADMISSION, ADMITTED, REDIRECT_SUBMITTED, REJECTED, UNKNOWN, ABANDONED,
}

data class TransferSnapshot(
    val id: TransferId,
    val source: ConnectionRef,
    val state: TransferState,
    val target: RoomRef? = null,
    val failure: RoomFailure? = null,
)

/** 宿主 SPI。插件/HTTP 必须经过租约与权限封装，不能直接取得它来提交任意 ConnectionRef。 */
interface TransferService {
    fun submit(request: TransferRequest): RoomResult<TransferSnapshot>
    fun find(id: TransferId): TransferSnapshot?
}

/** 根据宿主采样的真实来源判断；调用者填写的来源字段不能创造授权。 */
fun interface TransferPolicy {
    fun check(request: TransferRequest, source: ConnectionState): RoomFailure?
}

data class EntryArrival(val connection: ConnectionRef)
data class EntryAnswer(val connection: ConnectionRef, val questionId: String, val text: String)

/** 入口交互只依赖入口能力；没有开局、单位写入或 GameSession。回调必须短且非阻塞。 */
interface EntryFlow {
    val mode: EntryMode
    val requiredCapabilities: Set<RoomCapability>
    fun connected(arrival: EntryArrival)
    fun answered(answer: EntryAnswer) {}
    fun disconnected(connection: ConnectionRef) {}
    fun step() {}
}
