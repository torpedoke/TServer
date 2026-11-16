package tserver.launcher.modsync

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.READ
import tserver.room.RoomResult
import tserver.room.RoomFailure
import tserver.runtime.room.RoomAdmissionLedger

internal data class DirectSyncRoom(
    val scope: String,
    val status: String,
    val gameVersion: String,
    val lobby: Boolean,
    val checksum: Long?,
    val mods: List<SyncArtifact>,
    val serverInstance: String = "",
    val phase: String = if (lobby) "lobby" else "unavailable",
    val capabilities: Int = 0,
)

/** TXJS Direct v1 wire format. Prefix is consumed by the game-port ingress, one frame per socket. */
internal object DirectModSyncProtocol {
    const val GET_MANIFEST = 1
    const val MANIFEST = 2
    const val GET_FILE = 3
    const val ERROR = 4
    const val FILE = 5
    const val RESERVE = 6
    const val LEASE = 7
    const val RENEW = 8
    const val RELEASE = 9
    const val RELEASED = 10
    const val ISSUE_RESUME = 11
    const val RESUME_GRANT = 12
    class ResumeGrant(val serverInstance: String, val secret: String) {
        override fun toString() = "ResumeGrant(<redacted>)"
    }
    fun interface ResumeAuthority {
        fun issue(scope: String, admittedSyncToken: String): RoomResult<ResumeGrant>
    }
    interface LeaseAuthority {
        fun reserve(scope: String, token: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot>
        fun renew(scope: String, token: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot>
        fun release(scope: String, token: String): RoomResult<Unit>
    }

    fun serve(socket: Socket, snapshot: () -> DirectSyncRoom?) = serveVersion(socket, snapshot, 1, null)
    fun serveV2(socket: Socket, snapshot: () -> DirectSyncRoom?, leases: LeaseAuthority) = serveVersion(socket, snapshot, 2, leases)
    fun serveV3(socket: Socket, snapshot: () -> DirectSyncRoom?, leases: LeaseAuthority, resumes: ResumeAuthority?) =
        serveVersion(socket, snapshot, 3, leases, resumes)
    private fun serveVersion(socket: Socket, snapshot: () -> DirectSyncRoom?, version: Int, leases: LeaseAuthority?, resumes: ResumeAuthority? = null) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        var started = false
        fun error(code: String) { started = true; output.write(frame(ERROR) { string(code) }); output.flush() }
        try {
            val length = input.readInt()
            val kind = input.readInt()
            if ((version >= 2 && kind in setOf(RESERVE, RENEW, RELEASE)) || (version == 3 && kind == ISSUE_RESUME)) {
                if (length !in 37..548) { error("BAD_REQUEST"); return }
                val scopeLength = input.readInt()
                if (scopeLength !in 1..512 || length != 4 + scopeLength + 32) { error("BAD_REQUEST"); return }
                val scopeBytes = ByteArray(scopeLength).also { input.readFully(it) }
                val scope = try {
                    Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(scopeBytes)).toString()
                } catch (_: java.nio.charset.CharacterCodingException) { error("BAD_REQUEST"); return }
                if (scope.isBlank() || scope.any(Char::isISOControl)) { error("BAD_REQUEST"); return }
                val token = ByteArray(32).also { input.readFully(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
                if (kind == ISSUE_RESUME) {
                    if (resumes == null) { error("RESUME_UNSUPPORTED"); return }
                    when (val grant = resumes.issue(scope, token)) {
                        is RoomResult.Value -> {
                            val bytes = frame(RESUME_GRANT) {
                                string(grant.value.serverInstance)
                                write(hashBytes(grant.value.secret))
                            }
                            started = true; output.write(bytes); output.flush()
                        }
                        is RoomResult.Rejected -> error(when (grant.reason) {
                            RoomFailure.NOT_READY, RoomFailure.LIMIT_REACHED -> "NOT_READY"
                            RoomFailure.UNSUPPORTED -> "RESUME_UNSUPPORTED"
                            else -> "RESUME_INVALID"
                        })
                        else -> error("INTERNAL_ERROR")
                    }
                    return
                }
                fun rejected(reason: RoomFailure) = error(when (reason) {
                    RoomFailure.FULL -> "ROOM_FULL"
                    RoomFailure.EXPIRED -> "LEASE_EXPIRED"
                    RoomFailure.NOT_READY, RoomFailure.LIMIT_REACHED -> "BUSY"
                    else -> "LEASE_INVALID"
                })
                if (kind == RELEASE) {
                    when (val result = requireNotNull(leases).release(scope, token)) {
                        is RoomResult.Value -> { started = true; output.write(frame(RELEASED) {}); output.flush() }
                        is RoomResult.Rejected -> if (result.reason == RoomFailure.NOT_FOUND || result.reason == RoomFailure.STALE_ROOM) {
                            started = true; output.write(frame(RELEASED) {}); output.flush()
                        } else rejected(result.reason)
                        else -> error("INTERNAL_ERROR")
                    }
                    return
                }
                val result = if (kind == RESERVE) requireNotNull(leases).reserve(scope, token) else requireNotNull(leases).renew(scope, token)
                when (result) {
                    is RoomResult.Value -> {
                        val lease = result.value
                        if (lease.remainingMillis < 1_000) { error("LEASE_EXPIRED"); return }
                        started = true
                        output.write(frame(LEASE) {
                            string(lease.scope)
                            writeLong(lease.remainingMillis)
                            writeLong(minOf(RoomAdmissionLedger.SYNC_RENEW_MILLIS, lease.remainingMillis / 3))
                            string(lease.state.name.lowercase())
                            writeInt(Math.toIntExact(lease.capacity.occupied.toLong() + lease.capacity.pending))
                            writeInt(lease.capacity.limit)
                            writeInt(lease.syncPending)
                        })
                        output.flush()
                    }
                    is RoomResult.Rejected -> rejected(result.reason)
                    else -> error("INTERNAL_ERROR")
                }
                return
            }
            if ((kind != GET_MANIFEST || length != 0) && (kind != GET_FILE || length != 40)) {
                error("BAD_REQUEST"); return
            }
            val request = if (kind == GET_FILE) {
                val hash = ByteArray(32).also { input.readFully(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
                hash to input.readLong()
            } else null
            val room = snapshot() ?: run { error("NO_ROOM"); return }
            if (request != null && !room.lobby) { error("NOT_LOBBY"); return }
            if (room.status == "error") { error("INTERNAL_ERROR"); return }
            if (room.status != "ready" || room.checksum == null) { error("PREPARING"); return }
            if (request == null) {
                val bytes = frame(MANIFEST) {
                    writeInt(version)
                    string(room.gameVersion)
                    string(room.scope)
                    string("ready")
                    writeBoolean(room.lobby)
                    writeLong(room.checksum)
                    writeInt(room.mods.size)
                    room.mods.forEach { mod ->
                        string(mod.name)
                        writeLong(mod.size)
                        write(hashBytes(mod.sha256))
                    }
                    if (version == 3) {
                        string(room.serverInstance)
                        string(room.phase)
                        writeInt(room.capabilities)
                    }
                }
                check(bytes.size <= 1024 * 1024 + 8)
                started = true
                output.write(bytes)
                output.flush()
                return
            }
            val (hash, offset) = request
            val mod = room.mods.firstOrNull { it.sha256 == hash } ?: run { error("NOT_FOUND"); return }
            if (offset !in 0..mod.size) { error("BAD_REQUEST"); return }
            // Only current manifest artifacts are addressable; paths never come from the client.
            FileChannel.open(mod.file, READ).use { channel ->
                check(channel.size() == mod.size)
                val remainingSize = mod.size - offset
                check(remainingSize <= 512L * 1024 * 1024)
                started = true
                output.writeInt(Math.toIntExact(48L + remainingSize))
                output.writeInt(FILE)
                output.writeLong(mod.size)
                output.writeLong(offset)
                output.write(hashBytes(hash))
                channel.position(offset)
                val buffer = ByteBuffer.allocate(64 * 1024)
                var remaining = remainingSize
                while (remaining > 0) {
                    if (socket.isClosed || Thread.currentThread().isInterrupted) throw EOFException("Transfer cancelled")
                    buffer.clear().limit(minOf(buffer.capacity().toLong(), remaining).toInt())
                    val count = channel.read(buffer)
                    if (count < 0) throw EOFException("Artifact truncated")
                    output.write(buffer.array(), 0, count)
                    remaining -= count
                }
                output.flush()
            }
        } catch (_: EOFException) {
            if (!started) runCatching { error("BAD_REQUEST") }
        } catch (_: java.net.SocketTimeoutException) {
            if (!started) runCatching { error("BAD_REQUEST") }
        } catch (_: Exception) {
            if (!started) runCatching { error("INTERNAL_ERROR") }
        }
    }

    private fun frame(kind: Int, body: DataOutputStream.() -> Unit): ByteArray {
        val payload = ByteArrayOutputStream().also { bytes -> DataOutputStream(bytes).use(body) }.toByteArray()
        return ByteArrayOutputStream(payload.size + 8).also { bytes ->
            DataOutputStream(bytes).use { it.writeInt(payload.size); it.writeInt(kind); it.write(payload) }
        }.toByteArray()
    }

    private fun DataOutputStream.string(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 64 * 1024)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun hashBytes(hash: String): ByteArray {
        require(hash.matches(Regex("[0-9a-f]{64}")))
        return ByteArray(32) { hash.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
