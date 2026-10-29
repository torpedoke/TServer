package tserver.room

sealed interface JoinTarget {
    data class Room(val ref: RoomRef) : JoinTarget
    data class Pool(val ref: PoolRef) : JoinTarget
    /** 对方不提供受管准入协议，只能确认重定向提交。 */
    data class External(val endpoint: RedirectEndpoint) : JoinTarget
}

data class RouteRequest(val target: JoinTarget, val compatibility: CompatibilityKey)

sealed interface SelectedTarget {
    data class Managed(val room: RoomRef) : SelectedTarget
    data class External(val endpoint: RedirectEndpoint) : SelectedTarget
}

/** 只读最近发布的目录，不同步采样引擎或做网络 IO。 */
interface RoomDirectory {
    fun find(ref: RoomRef): RoomDescriptor?
    fun rooms(): List<RoomDescriptor>
}

/** 可替换的选房策略；本地可立即完成，跨集群选择可异步等待。返回候选不代表已获得容量。 */
fun interface TargetSelector {
    fun select(request: RouteRequest): RoomCall<SelectedTarget>
}

/** 列表登记是显示元数据，不是运行房间或实际容量。 */
data class RoomAdvertisement(
    val id: AdvertisementId,
    val name: String,
    val endpoint: RedirectEndpoint,
    val target: JoinTarget,
    val displayedPlayers: Int,
    val displayedCapacity: Int,
) {
    init { require(name.isNotBlank() && displayedPlayers >= 0 && displayedCapacity >= 0) }
}

/** 宿主 SPI；同一登记项的重复发布更新已有登记，不创建另一条。 */
interface DiscoveryPublisher {
    fun publish(advertisement: RoomAdvertisement): RoomCall<Unit>
    fun withdraw(id: AdvertisementId): RoomCall<Unit>
}

/** 跨管理域适配点；目标集群仍自己选房和裁决容量。 */
interface ClusterGateway {
    val cluster: ClusterId
    fun select(request: RouteRequest): RoomCall<SelectedTarget.Managed>
    val admissions: AdmissionClient
}
