package tserver.launcher.cluster

import com.google.gson.JsonObject
import tserver.room.*
import java.nio.file.*
import java.sql.DriverManager

/** Network registration callbacks never perform IO. Only committed facts are exposed as ADMITTED. */
internal class AdmissionArchive(private val store: DurableControlStore) {
    private val saved = store.rows("admission-fact").toMutableMap()
    private val pending = mutableMapOf<String, Pair<ReservationSnapshot,RoomCall<Unit>>>()
    @Synchronized fun capture(snapshots: List<ReservationSnapshot>) {
        pending.entries.removeIf { (key, pair) ->
            when (pair.second.poll()) {
                is RoomResult.Value -> { saved[key] = encode(pair.first); true }
                null -> false
                else -> true // retain the live ledger fact and retry the local commit on the next step
            }
        }
        snapshots.filter { it.state in setOf(ReservationState.ADMITTED,ReservationState.CANCELLED,ReservationState.EXPIRED,ReservationState.FAILED) }.forEach { s ->
            val key = key(s.target,s.transfer)
            if (key !in saved && key !in pending) pending[key] = s to store.asyncPut("admission-fact",key,encode(s))
        }
    }
    @Synchronized fun confirmed(s: ReservationSnapshot): Boolean = s.state != ReservationState.ADMITTED || saved[key(s.target,s.transfer)]?.str("state") == "ADMITTED"
    companion object {
        fun key(target: RoomRef, transfer: TransferId) = "${target.instance.value}:${transfer.value}"
        fun encode(s: ReservationSnapshot) = RoomWire.obj("id" to s.id.value,"transfer" to s.transfer.value,"state" to s.state.name).apply {
            add("target",RoomWire.ref(s.target)); s.connection?.let { add("connection",RoomWire.connection(it)) }
        }
        fun read(path: Path, target: RoomRef, transfer: TransferId): JsonObject? {
            if (!Files.isRegularFile(path)) return null
            return DriverManager.getConnection("jdbc:sqlite:file:${path.toAbsolutePath().toString().replace('\\','/')}?mode=ro").use { db ->
                db.prepareStatement("SELECT value FROM control_state WHERE kind='admission-fact' AND id=?").use { q ->
                    q.setString(1,key(target,transfer)); q.executeQuery().use { result ->
                        if (result.next()) com.google.gson.JsonParser.parseString(result.getString(1)).asJsonObject.also {
                            require(RoomWire.ref(it.getAsJsonObject("target")) == target && it.str("transfer") == transfer.value)
                        } else null
                    }
                }
            }
        }
    }
}
