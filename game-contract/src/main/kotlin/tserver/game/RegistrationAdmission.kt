package tserver.game

import tserver.room.ConnectionId

/** 在网络接收线程调用；必须仅访问本地原子状态，禁止等待游戏线程或远程 IO。 */
interface RegistrationAdmission {
    fun beforeRegister(connection: ConnectionId, query: String?): String?
    fun registered(connection: ConnectionId): Boolean
    fun closed(connection: ConnectionId)
}
