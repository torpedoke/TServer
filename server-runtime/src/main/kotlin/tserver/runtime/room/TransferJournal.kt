package tserver.runtime.room

import tserver.room.*

/** No reservation grant or handoff token is part of a source checkpoint. */
data class TransferCheckpoint(
    val request: TransferRequest,
    val snapshot: TransferSnapshot,
    val reserveAttempted: Boolean,
    val redirectAttempted: Boolean,
    val createdAtMillis: Long,
)

/** load is startup-only; save publishes completion only after a durable local commit. */
interface TransferJournal {
    fun load(): List<TransferCheckpoint>
    fun save(checkpoint: TransferCheckpoint): RoomCall<Unit>

    companion object {
        val Volatile = object : TransferJournal {
            override fun load() = emptyList<TransferCheckpoint>()
            override fun save(checkpoint: TransferCheckpoint) = RoomCall.completed(RoomResult.Value(Unit))
        }
    }
}
