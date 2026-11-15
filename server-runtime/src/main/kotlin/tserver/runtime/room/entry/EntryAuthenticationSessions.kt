package tserver.runtime.room.entry

import java.time.Duration
import tserver.api.AuthenticatedAccount
import tserver.api.room.RoomAuthenticationCapability
import tserver.room.ConnectionIdentity
import tserver.room.ConnectionRef
import tserver.room.RoomFailure
import tserver.room.RoomRef
import tserver.room.RoomResult

/**
 * Host-thread bindings for assertions from an already-authorized credential provider; not a verifier.
 * The host must restrict access to this capability using explicit consume grants.
 *
 * The first successful assertion fixes the connection lifetime. Forget permits deliberate rebinding
 * within that lifetime, not renewal. Records, including terminal/forgotten bindings, count toward
 * [maxSessions] while the connection remains live. A non-null connections snapshot must be complete:
 * records absent from it may be discarded because host ConnectionRefs are never reused or revived.
 * Unavailable (null) snapshots never justify removing records. No permanent connection history is kept.
 */
public class EntryAuthenticationSessions(
    private val room: RoomRef,
    private val connections: () -> List<ConnectionRef>?,
    private val identities: (ConnectionRef) -> ConnectionIdentity?,
    ttl: Duration = Duration.ofMinutes(5),
    private val maxSessions: Int = 128,
    private val nanoTime: () -> Long = System::nanoTime,
) : RoomAuthenticationCapability, AutoCloseable {
    private class Binding(
        val identity: ConnectionIdentity,
        val startedAt: Long,
        var account: AuthenticatedAccount?,
        var revoked: RoomFailure? = null,
    )

    private val ownerThread = Thread.currentThread()
    private val ttlNanos: Long
    private val bindings = linkedMapOf<ConnectionRef, Binding>()
    private var closed = false
    private var reading = false
    private var revision = 0L

    init {
        require(!ttl.isZero && !ttl.isNegative && ttl <= Duration.ofNanos(Long.MAX_VALUE)) {
            "Invalid authentication lifetime"
        }
        require(maxSessions > 0) { "Invalid authentication capacity" }
        ttlNanos = ttl.toNanos()
    }

    override fun authenticate(connection: ConnectionRef, account: AuthenticatedAccount): RoomResult<Unit> {
        if (Thread.currentThread() !== ownerThread) return rejected(RoomFailure.NOT_AUTHORIZED)
        if (closed || connection.room != room) return rejected(RoomFailure.STALE_ROOM)
        if (reading) return rejected(RoomFailure.INVALID_STATE)
        if (!valid(account.accountId, 128) || !valid(account.provider, 128) || !valid(account.subject, 256)) {
            return rejected(RoomFailure.INVALID_ARGUMENT)
        }
        reading = true
        val cut = revision
        try {
            val now = nanoTime()
            interruption(cut)?.let { return rejected(it) }
            val binding = bindings[connection]
            binding?.let { expire(it, now)?.let { failure -> return rejected(failure) } }
            val live = connections()?.toList()
            interruption(cut)?.let { return rejected(it) }
            if (live == null) return rejected(RoomFailure.NOT_READY)
            if (live.count { it == connection } != 1) {
                binding?.let { revoke(it, RoomFailure.STALE_CONNECTION) }
                return rejected(RoomFailure.STALE_CONNECTION)
            }
            val identity = identities(connection)
            interruption(cut)?.let { return rejected(it) }
            if (identity == null || binding != null && identity != binding.identity) {
                binding?.let { revoke(it, RoomFailure.STALE_CONNECTION) }
                return rejected(RoomFailure.STALE_CONNECTION)
            }
            val confirmedAt = nanoTime()
            interruption(cut)?.let { return rejected(it) }
            if (binding != null) {
                expire(binding, confirmedAt)?.let { return rejected(it) }
                if (binding.account != null && binding.account != account) return rejected(RoomFailure.KEY_CONFLICT)
                binding.account = account
            } else {
                // The already sampled complete live cut can release disconnected records without
                // invoking suppliers again or dropping tombstones for still-live connections.
                discardDisconnected(live)
                if (bindings.size >= maxSessions) return rejected(RoomFailure.LIMIT_REACHED)
                val accepted = Binding(identity, now, account)
                bindings[connection] = accepted
                expire(accepted, confirmedAt)?.let { return rejected(it) }
            }
            return RoomResult.Value(Unit)
        } catch (_: Exception) {
            // Provider diagnostics must not expose assertions or client metadata.
            return rejected(if (closed) RoomFailure.STALE_ROOM else RoomFailure.FAILED)
        } finally {
            reading = false
        }
    }

    override fun account(connection: ConnectionRef): AuthenticatedAccount? {
        if (Thread.currentThread() !== ownerThread || closed || connection.room != room || reading) return null
        val binding = bindings[connection] ?: return null
        reading = true
        val cut = revision
        try {
            val now = nanoTime()
            if (interruption(cut) != null || expire(binding, now) != null) return null
            val live = connections()?.toList()
            if (interruption(cut) != null || live == null) return null
            if (live.count { it == connection } != 1) {
                revoke(binding, RoomFailure.STALE_CONNECTION)
                return null
            }
            val identity = identities(connection)
            if (interruption(cut) != null) return null
            if (identity == null || identity != binding.identity) {
                revoke(binding, RoomFailure.STALE_CONNECTION)
                return null
            }
            val confirmedAt = nanoTime()
            if (interruption(cut) != null || expire(binding, confirmedAt) != null) return null
            return binding.account
        } catch (_: Exception) {
            return null
        } finally {
            reading = false
        }
    }

    override fun forget(connection: ConnectionRef) {
        owner()
        if (closed || connection.room != room) return
        // Also cancels an in-flight assertion if a fact supplier reenters before insertion.
        revision++
        bindings[connection]?.account = null
    }

    /** Called by the host step; unavailable facts do not fabricate a disconnect. */
    public fun prune() {
        owner()
        if (closed || reading) return
        reading = true
        val cut = revision
        try {
            val now = nanoTime()
            if (interruption(cut) != null) return
            bindings.values.forEach { expire(it, now) }
            val live = connections()?.toList()
            if (interruption(cut) != null || live == null) return
            discardDisconnected(live)
            for ((connection, binding) in bindings.toList()) {
                if (binding.revoked != null) continue
                if (live.count { it == connection } != 1) {
                    revoke(binding, RoomFailure.STALE_CONNECTION)
                    continue
                }
                val identity = identities(connection)
                if (interruption(cut) != null) return
                if (identity == null || identity != binding.identity) revoke(binding, RoomFailure.STALE_CONNECTION)
            }
        } catch (_: Exception) {
            // No authoritative absence fact; keep bindings, but reads must validate facts again.
        } finally {
            reading = false
        }
    }

    override fun close() {
        owner()
        closed = true
        revision++
        bindings.clear()
    }

    private fun discardDisconnected(live: List<ConnectionRef>) {
        val present = live.toHashSet()
        bindings.keys.removeAll { it !in present }
    }

    private fun owner() {
        check(Thread.currentThread() === ownerThread) { "Authentication sessions require host thread" }
    }

    private fun interruption(cut: Long): RoomFailure? = when {
        closed -> RoomFailure.STALE_ROOM
        revision != cut -> RoomFailure.INVALID_STATE
        else -> null
    }

    private fun expire(binding: Binding, now: Long): RoomFailure? {
        val elapsed = now - binding.startedAt
        if (binding.revoked == null && (elapsed < 0 || elapsed >= ttlNanos)) revoke(binding, RoomFailure.EXPIRED)
        return binding.revoked
    }

    private fun revoke(binding: Binding, failure: RoomFailure) {
        binding.account = null
        binding.revoked = failure
    }

    private fun valid(value: String, maximumLength: Int): Boolean = value.isNotBlank() && value.length <= maximumLength &&
        value.none { it.isISOControl() }

    private fun rejected(failure: RoomFailure): RoomResult<Unit> = RoomResult.Rejected(failure)
}
