package tserver.headless.official115

import tserver.game.*
import tserver.room.ConnectionId
import java.util.IdentityHashMap
import java.util.concurrent.TimeUnit

/** Internal only. A retained packet never escapes to plugins or becomes a reusable resume authority. */
internal class Official115DeferredRegistrations(
    private val owner: Any,
    private val codec: Official115RegistrationCodec,
    private val admission: DeferredRegistrationAdmission,
    private val identity: (Any) -> ConnectionId?,
    private val scope: () -> Long,
    private val offer: (Runnable) -> Boolean,
    private val reject: (Any) -> Unit,
    private val abort: (Any) -> Unit,
    private val resume: (Any) -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val timeoutNanos: Long = TimeUnit.SECONDS.toNanos(5),
    private val maxRecords: Int = 128,
    private val maxBytes: Int = 1024 * 1024,
) {
    private class Record(val packet: Any, val bytes: ByteArray, val metadata: Official115RegistrationCodec.Metadata,
        val scope: Long, val created: Long, val ticket: DeferredRegistrationTicket) {
        var queued = false
        var running = false
        var registered = false
        var committing = false
        @Volatile var cancelled = false
    }
    private val records = IdentityHashMap<Any, Record>()
    private val admittedConnections = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val deniedConnections = java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private var retainedBytes = 0
    @Volatile private var closed = false
    private val watchdog = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "official-registration-expiry").apply { isDaemon = true }
    }
    private val expiry = watchdog.scheduleWithFixedDelay({ expireOnly() }, 100, 100, TimeUnit.MILLISECONDS)

    init { require(timeoutNanos > 0 && maxRecords > 0 && maxBytes > 0) }

    /** Called before either official packet body and therefore outside its network monitor. */
    fun intercept(packet: Any): Boolean {
        Official115RawChatCapture.clear()
        val type = codec.type(packet)
        val connection = codec.connection(packet) ?: return type == 110
        val state = synchronized(this) {
            when {
                closed || connection in deniedConnections -> 0
                connection in admittedConnections -> 1
                records.containsKey(connection) -> 2
                else -> 3
            }
        }
        if (state == 0) {
            if (type == 111) return false // let native disconnect converge
            scheduleReject(connection); return true
        }
        if (type != 110) {
            if (state == 1 && type == 140) {
                try { Official115RawChatCapture.capture(connection, codec.payload(packet)) }
                catch (_: Exception) { Official115RawChatCapture.capture(connection, byteArrayOf()) }
            }
            if (state == 1 || type in setOf(108, 109, 111)) return false
            // Before packet 110 only native server-info / preregistration are permitted. The
            // original server-role/version/filter checks still run; this is not authentication.
            if (state == 3 && type in setOf(105, 160)) return false
            deny(connection)
            return true
        }
        if (state == 1) return true // admitted retransmission is not a new applicant
        val receivedAt = nanoTime()
        val bytes = try { codec.payload(packet) } catch (_: Exception) { deny(connection); return true }
        if (bytes.size !in 1..Official115RegistrationCodec.MAX_PACKET_BYTES || !codec.live(connection)) {
            deny(connection); return true
        }
        try {
            val metadata = codec.metadata(connection)
            require(metadata.query == null || metadata.query.length <= 512)
            synchronized(this) {
                if (closed || connection in deniedConnections) { scheduleReject(connection); return true }
                if (connection in admittedConnections) return true
                records[connection]?.let { record ->
                    if (record.bytes.contentEquals(bytes) && record.metadata == metadata && valid(record, connection)) return true
                    deny(connection); return true
                }
                if (records.size >= maxRecords || retainedBytes + bytes.size > maxBytes) {
                    scheduleReject(connection); return true
                }
                val decoded = Official115RegistrationCodec.decode(bytes)
                val id = identity(connection) ?: run { scheduleReject(connection); return true }
                // The SPI explicitly permits only bounded enqueue/local atomics, never plugin callbacks.
                val ticket = admission.enqueue(RegistrationAttempt(id, metadata.query, decoded.claimedName,
                    decoded.clientFingerprint, metadata.remoteAddress))
                val ownedBytes = bytes.copyOf()
                records[connection] = Record(codec.copy(connection, ownedBytes), ownedBytes, metadata,
                    scope(), receivedAt, ticket)
                retainedBytes += ownedBytes.size
            }
        } catch (_: Exception) { deny(connection) }
        return true
    }

    /** Host-loop call: bounded traversal and nonblocking offer, not onGameThread/Future.get. */
    fun poll(): Int {
        val snapshot = synchronized(this) { records.entries.map { it.key to it.value } }
        var offered = 0
        for ((connection, record) in snapshot) synchronized(this) {
            // Rejection shares the commit monitor: a stale host-loop snapshot must not remove
            // a player whose ledger admission has already committed.
            if (records[connection] !== record || record.registered) return@synchronized
            try {
                if (!valid(record, connection)) { deny(connection, record); return@synchronized }
                when (record.ticket.poll()) {
                    DeferredRegistrationDecision.Pending -> Unit
                    is DeferredRegistrationDecision.Deny -> deny(connection, record)
                    DeferredRegistrationDecision.Allow -> {
                        if (record.queued) return@synchronized
                        if (!record.ticket.validateAllow()) { deny(connection, record); return@synchronized }
                        record.queued = true
                        if (offer(Runnable { run(connection, record) })) offered++
                        else { record.queued = false; deny(connection, record) }
                    }
                }
            } catch (_: Exception) { deny(connection, record) }
        }
        return offered
    }

    private fun valid(record: Record, connection: Any): Boolean = !closed && !record.cancelled &&
        record.scope == scope() && nanoTime() - record.created < timeoutNanos && codec.live(connection) &&
        record.metadata == codec.metadata(connection)

    private fun run(connection: Any, record: Record) {
        try {
            synchronized(this) {
                if (records[connection] !== record || record.running || !valid(record, connection) ||
                    record.ticket.poll() != DeferredRegistrationDecision.Allow || !record.ticket.validateAllow()) {
                    deny(connection, record); return
                }
                record.running = true
            }
            // Calls the preserved ORIGINAL synchronized system packet method exactly once.
            resume(record.packet)
        } catch (_: Exception) { deny(connection, record) }
        finally {
            val succeeded = synchronized(this) { record.registered }
            if (!succeeded) deny(connection, record)
            remove(connection, record)
        }
    }

    /** Original name check / pre-player-bind / pre-admit check: local host state only. */
    fun validate(connection: Any): Boolean = try {
        synchronized(this) {
            val record = records[connection] ?: return false
            record.running && valid(record, connection) &&
                record.ticket.poll() == DeferredRegistrationDecision.Allow && record.ticket.validateAllow()
        }
    } catch (_: Exception) { false }

    /**
     * Host-only atomic commit boundary. The callback is the adapter's local ledger/event path,
     * NEVER plugin policy evaluation. Watchdog/close/disconnect cannot remove the record between
     * the final pre-admit check and the adapter's deferredRegistrationSucceeded notification.
     */
    fun commitRegistration(connection: Any, callback: () -> Unit): Boolean = synchronized(this) {
        val record = records[connection] ?: return false
        if (!validate(connection) || record.committing || record.registered) return false
        record.committing = true
        try {
            callback()
            record.registered
        } finally { record.committing = false }
    }

    fun registered(connection: Any): Boolean = synchronized(this) {
        val record = records[connection] ?: return false
        if (!record.running || !record.committing || record.cancelled) return false
        // Ledger.admit just committed and may have consumed/deleted its ticket. Revalidating the
        // ticket here is wrong: the commit was authorized at entry, and the ledger rechecks admit.
        record.registered = true
        admittedConnections.add(connection)
        true
    }

    fun left(connection: Any) = synchronized(this) {
        remove(connection)
        deniedConnections.remove(connection)
        admittedConnections.remove(connection)
        Unit
    }
    fun invalidate() = synchronized(this) {
        records.entries.filter { !it.value.registered }.map { it.key to it.value }
            .forEach { (connection, record) -> deny(connection, record) }
    }
    fun rejectFinal(connection: Any) { deny(connection) }
    private fun expireOnly() {
        val snapshot = synchronized(this) { records.entries.map { it.key to it.value } }
        snapshot.forEach { (connection, record) ->
            synchronized(this) {
                if (records[connection] !== record || record.registered) return@synchronized
                val valid = try { valid(record, connection) } catch (_: Exception) { false }
                if (!valid) deny(connection)
            }
        }
    }
    fun close() {
        synchronized(this) { closed = true }
        expiry.cancel(false)
        watchdog.shutdownNow()
        synchronized(this) {
            records.keys.toList().forEach { connection ->
                val committed = records[connection]?.registered == true
                remove(connection)
                if (!committed) scheduleReject(connection)
            }
            deniedConnections.clear()
            admittedConnections.clear()
        }
    }
    private fun deny(connection: Any, expected: Record? = null) = synchronized(this) {
        if (connection in admittedConnections || records[connection]?.registered == true) return@synchronized
        if (expected != null && records[connection] !== expected) return@synchronized
        remove(connection, expected)
        scheduleReject(connection)
    }
    private fun remove(connection: Any, expected: Record? = null) {
        val removed = synchronized(this) {
            val record = records[connection] ?: return
            if (expected != null && record !== expected) return
            records.remove(connection)
            retainedBytes -= record.bytes.size
            record.cancelled = true
            record
        }
        try { removed.ticket.cancel() } catch (_: Exception) { /* target is already invalid */ }
    }
    private fun scheduleReject(connection: Any) {
        // Offer may fail during shutdown; no wait or retry queue with unbounded ownership.
        val first = synchronized(this) {
            if (connection in deniedConnections) return
            if (deniedConnections.size >= 512) false
            else { deniedConnections.add(connection); true }
        }
        if (!first || !offer(Runnable { reject(connection) })) {
            try { abort(connection) } catch (_: Exception) { /* shutdown/closed socket */ }
        }
    }
}

/** Per-engine installation, removed BEFORE shutdown. No global fallback from deferred to sync. */
internal object Official115RegistrationBridge {
    private val bindings = IdentityHashMap<Any, Official115DeferredRegistrations>()
    fun install(owner: Any, controller: Official115DeferredRegistrations) = synchronized(bindings) {
        check(!bindings.containsKey(owner)); bindings[owner] = controller
    }
    fun clear(owner: Any) {
        val controller = synchronized(bindings) { bindings.remove(owner) }
        controller?.close()
    }
    @JvmStatic fun intercept(owner: Any, packet: Any): Boolean =
        synchronized(bindings) { bindings[owner] }?.intercept(packet) ?: false
    @JvmStatic fun validateFinal(owner: Any, connection: Any): Boolean {
        val controller = synchronized(bindings) { bindings[owner] } ?: return true
        val accepted = controller.validate(connection)
        if (!accepted) controller.rejectFinal(connection)
        return accepted
    }
}
