package tserver.room

private fun checkId(value: String) {
    require(value.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}"))) { "Invalid room-domain identifier" }
}

@JvmInline value class ClusterId(val value: String) { init { checkId(value) } }
@JvmInline value class ServerId(val value: String) { init { checkId(value) } }
@JvmInline value class RoomSpecId(val value: String) { init { checkId(value) } }
@JvmInline value class RoomInstanceId(val value: String) { init { checkId(value) } }
@JvmInline value class ConnectionId(val value: String) { init { checkId(value) } }
@JvmInline value class TransferId(val value: String) { init { checkId(value) } }
@JvmInline value class ReservationId(val value: String) { init { checkId(value) } }
@JvmInline value class PoolId(val value: String) { init { checkId(value) } }
@JvmInline value class AdvertisementId(val value: String) { init { checkId(value) } }

data class ServerRef(val cluster: ClusterId, val server: ServerId)

/** instance 每次创建重新生成；稳定配置 ID 不用于寻址正在运行的房间。 */
data class RoomRef(val server: ServerRef, val instance: RoomInstanceId)

data class PoolRef(val cluster: ClusterId, val pool: PoolId)

/** 只标识一次连接，不是账号或授权凭据；重连必须使用新的 id。 */
data class ConnectionRef(val room: RoomRef, val id: ConnectionId)
