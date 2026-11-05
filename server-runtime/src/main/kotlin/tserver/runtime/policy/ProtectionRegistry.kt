package tserver.runtime.policy

import tserver.api.application.ProtectionDiagnostic
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.policy.*
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** Room-local, bounded protection ledger. Only the monotonic clock decides expiry. */
internal class ProtectionRegistry(
    private val clock: Clock,
    private val nanoTime: () -> Long,
    private val limit: Duration,
) {
    private data class Context(val scope: MessageScope, val matchId: String?, val key: Long)
    private data class Key(val owner: PolicyId, val match: Long, val kind: AutomaticEndProtectionKind)
    private data class Ledger(val startedNanos: Long, val deadline: Instant)
    private data class Interval(val scope: MessageScope, var start: Long, var end: Long)
    private data class Handle(val key: Key, val protection: AutomaticEndProtection, val expires: Long, val interval: Interval)
    private data class Held(val key: Key, val protection: AutomaticEndProtection, val expires: Long, var interval: Interval? = null)

    private var context: Context? = null
    private var nextMatch = 0L
    private var nextHandle = 0L
    private val active = linkedMapOf<Long, Handle>()
    private val ledger = linkedMapOf<Key, Ledger>()
    private val ambiguous = mutableSetOf<Key>()
    private val held = mutableListOf<Held>()
    private val history = mutableListOf<Interval>()
    private val limitNanos = limit.toNanos().also { require(it > 0 && limit <= Duration.ofHours(1)) }

    @Synchronized fun observeScope(scope: MessageScope, matchId: String?) {
        val previous = context
        if (previous?.scope == scope && (matchId == null || previous.matchId == matchId)) return
        val now = nanoTime()
        expire(now)
        if (previous?.scope == scope && previous.matchId == null && matchId != null) {
            context = previous.copy(matchId = matchId) // Improve evidence without renewing any budget.
            return
        }
        val sameRoom = previous?.scope?.let { it.sessionId == scope.sessionId && it.instanceId == scope.instanceId } == true
        val bothInMatch = previous?.scope?.phase == RoomPhase.IN_MATCH && scope.phase == RoomPhase.IN_MATCH
        val sameMatch = sameRoom && bothInMatch && matchId != null && previous.matchId == matchId
        val unknownContinuation = sameRoom && bothInMatch && (matchId == null || previous.matchId == null)
        if (sameMatch || unknownContinuation) {
            // Retirement revokes execution authority, not an already signed protection obligation.
            held += active.values.map { Held(it.key, it.protection, it.expires) }
            if (unknownContinuation) ambiguous += ledger.keys
        }
        val previousHistoryStart = history.minOfOrNull { (it.start - now).coerceAtMost(0) }?.let { now + it }
        active.values.forEach { finish(it.interval, now) }
        history.clear() // Prior execution scopes will never contribute to a new empty interval.
        active.clear()
        if (!sameMatch && !unknownContinuation) {
            held.clear()
            ambiguous.clear()
            ledger.clear()
        }
        val key = if (sameMatch) requireNotNull(previous).key else ++nextMatch
        context = Context(scope, matchId, key)
        // Carry signed obligations across scope retirement, never a usable old lease.
        held.filter { it.expires - now > 0 }.forEach { hold ->
            val since = if (previous?.scope == scope) previousHistoryStart ?: now else now
            val interval = Interval(scope, since, hold.expires)
            hold.interval = interval
            history += interval
        }

    }

    @Synchronized fun acquire(owner: PolicyId, request: AutomaticEndProtectionRequest): ProtectionLease {
        require(request.kind != AutomaticEndProtectionKind.ORDINARY_RECLAIM) {
            "ORDINARY_RECLAIM is unsupported until a Supervisor/allocator consumer is installed"
        }
        val current = requireNotNull(context) { "Protection scope is unavailable" }
        check(current.scope == request.scope && request.scope.phase == RoomPhase.IN_MATCH) { "Protection scope is not active" }
        val now = nanoTime()
        expire(now)
        val unresolved = ambiguous.any { key ->
            key.owner == owner && key.kind == request.kind && ledger[key]?.let { now - it.startedNanos < limitNanos } == true
        }
        check(!unresolved) { "Logical match continuity is unknown; original protection budget has not expired" }
        val key = Key(owner, current.key, request.kind)
        val replaced = held.filter { it.key == key }
        val remainingHeld = held.size - replaced.size
        val ownedHeld = held.count { it.key.owner == owner && it.key != key }
        check(active.size + remainingHeld < MAX_ROOM && active.values.count { it.key.owner == owner } + ownedHeld < MAX_OWNER) {
            "Automatic-end protection handle limit reached"
        }
        check(history.size < MAX_HISTORY) { "Automatic-end protection history limit reached" }
        check(key in ledger || (ledger.size < MAX_ROOM && ledger.keys.count { it.owner == owner } < MAX_OWNER)) {
            "Automatic-end protection ledger limit reached"
        }
        val wall = clock.instant()
        val budget = ledger.getOrPut(key) { Ledger(now, wall.plus(limit)) }
        val remaining = (limitNanos - (now - budget.startedNanos).coerceAtLeast(0)).coerceAtLeast(0)
        val granted = minOf(request.requestedFor.toNanos(), remaining)
        check(granted > 0) { "Automatic-end protection limit reached for $owner" }
        val protection = AutomaticEndProtection(owner, request.scope, request.kind, request.reasonCode,
            request.requestId, wall, minOf(wall.plusNanos(granted), budget.deadline))
        // A fresh authorized lease in the same proven match takes over its retired obligations.
        // Unknown continuity cannot reach here until its original hard budget has expired.
        held.filter { it.key == key }.forEach { it.interval?.let { interval -> finish(interval, now) } }
        held.removeIf { it.key == key }
        val interval = Interval(request.scope, now, now + granted)
        val id = ++nextHandle
        active[id] = Handle(key, protection, now + granted, interval)
        history += interval
        return object : ProtectionLease {
            override val protection = protection
            override fun close() { synchronized(this@ProtectionRegistry) {
                active.remove(id)?.let { finish(it.interval, nanoTime()) }
            } }
        }
    }

    @Synchronized fun snapshot(): List<AutomaticEndProtection> {
        expire(nanoTime())
        return active.values.map { it.protection } + held.map { it.protection }
    }

    @Synchronized fun diagnostics(): List<ProtectionDiagnostic> {
        val now = nanoTime()
        expire(now)
        fun project(protection: AutomaticEndProtection, expires: Long) = ProtectionDiagnostic(
            protection.owner.toString(), protection.kind.name,
            protection.scope.phase.name + ":" + protection.scope.generation,
            protection.deadline, (expires - now).coerceAtLeast(0) / 1_000_000,
        )
        return active.values.map { project(it.protection, it.expires) } + held.map { project(it.protection, it.expires) }
    }

    /** Union of overlapping protected intervals, including an acquire/close entirely between observations. */
    @Synchronized fun unprotectedNanos(scope: MessageScope, since: Long, until: Long): Long {
        val duration = (until - since).coerceAtLeast(0)
        val covered = history.asSequence().filter { it.scope == scope }.mapNotNull { interval ->
            val start = (interval.start - since).coerceIn(0, duration)
            val end = (interval.end - since).coerceIn(0, duration)
            if (end > start) start to end else null
        }.sortedBy { it.first }.toList()
        var total = 0L
        var end = 0L
        for ((start, nextEnd) in covered) {
            if (nextEnd > end) { total += nextEnd - maxOf(end, start); end = nextEnd }
        }
        return duration - total
    }

    @Synchronized fun acknowledge(until: Long) {
        history.removeIf { it.end - until <= 0 }
        history.forEach { if (until - it.start > 0) it.start = until }
    }

    @Synchronized fun clear() {
        active.clear(); held.clear(); ledger.clear(); ambiguous.clear(); history.clear(); context = null
    }

    private fun finish(interval: Interval, now: Long) { if (interval.end - now > 0) interval.end = now }
    private fun expire(now: Long) {
        active.entries.removeIf { it.value.expires - now <= 0 }
        held.removeIf { it.expires - now <= 0 }
        val expired = ambiguous.filter { key -> ledger[key]?.let { now - it.startedNanos >= limitNanos } != false }
        expired.forEach { key -> ambiguous.remove(key); if (key.match != context?.key) ledger.remove(key) }
    }

    private companion object {
        const val MAX_OWNER = 32
        const val MAX_ROOM = 256
        const val MAX_HISTORY = 1024
    }
}
