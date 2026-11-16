package tserver.game

import tserver.room.ConnectionId

/** 在网络接收线程调用；必须仅访问本地原子状态，禁止等待游戏线程或远程 IO。 */
interface RegistrationAdmission {
    fun beforeRegister(connection: ConnectionId, query: String?): String?
    fun beforeRegisterExisting(connection: ConnectionId, query: String?, existingSlot: Int?): String? =
        beforeRegister(connection, query)
    fun registered(connection: ConnectionId): Boolean
    fun registeredSlot(connection: ConnectionId, slot: Int?): Boolean = registered(connection)
    fun authenticatedAccount(connection: ConnectionId): AuthenticatedPlayerAccount? = null
    fun closed(connection: ConnectionId)
    /** Only called on the official game thread, atomically against all reservation/handshake claims. */
    fun addExistingSlot(action: () -> Boolean): Boolean = action()
}
