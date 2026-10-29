package tserver.runtime.room

import tserver.game.RegistrationAdmission
import tserver.room.*

/** 网络回调和控制面共享同一个准入账本，不建立第二份 token/容量状态。 */
class LedgerRegistrationAdmission(private val ledger: RoomAdmissionLedger) : RegistrationAdmission {
    override fun beforeRegister(connection: ConnectionId, query: String?): String? {
        val ref = ConnectionRef(ledger.room, connection)
        val result = if (query == null) ledger.claimDirect(ref) else {
            val token = try { HandoffToken(query) } catch (_: IllegalArgumentException) { return "Invalid handoff token" }
            ledger.claim(token, ref)
        }
        return when (result) {
            is RoomResult.Value -> null
            is RoomResult.Rejected -> "Admission denied: ${result.reason}"
            RoomResult.Unknown -> "Admission unavailable"
        }
    }
    override fun registered(connection: ConnectionId): Boolean =
        ledger.admit(ConnectionRef(ledger.room, connection)) is RoomResult.Value
    override fun closed(connection: ConnectionId) = ledger.left(ConnectionRef(ledger.room, connection))
}
