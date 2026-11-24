package tserver.runtime.room

import java.security.SecureRandom
import java.time.Duration
import java.util.UUID
import tserver.game.*
import tserver.room.*

/** Lock order: admission gate, authority, ledger. Ledger does not call back. */
class SessionResumeAuthority(private val ledger: RoomAdmissionLedger,
    private val nanoTime: () -> Long = System::nanoTime, private val maxRecords: Int = 512) {
    data class Status(val scope: String?, val phase: String, val available: Boolean)
    class Grant(val incarnation: String, val secret: String) {
        override fun toString() = "Grant(<redacted>)"
    }
    private class Record(val scope: String, val proof: String, val secret: String,
        val original: ConnectionId, var connection: ConnectionId?, var slot: Int,
        var participant: MatchParticipantId? = null, var pending: Boolean = false,
        val contentRevision: String? = null, var attemptNonce: String? = null)
    val incarnation: String = UUID.randomUUID().toString()
    private val random = SecureRandom()
    private val records = linkedMapOf<String, Record>()
    private var publication = Status(null, "unavailable", false)
    private var deadline = 0L
    private var session: SessionId? = null
    private var match: MatchTimeOrigin? = null
    private var matchGeneration: MatchGeneration? = null
    private var closed = false
    private var currentPlayers: Map<ConnectionId, Int> = emptyMap()
    private var frozenPlayers: Map<ConnectionId, Pair<Int, MatchParticipantId>> = emptyMap()
    init { require(maxRecords in 1..4096) }
    internal fun belongsTo(other: RoomAdmissionLedger) = ledger === other
    private fun fresh() = !closed && publication.available && nanoTime() - deadline < 0
    @Synchronized fun status() = if (fresh()) publication else Status(publication.scope, "unavailable", false)

    @Synchronized fun issue(scope: String, syncToken: String): RoomResult<Grant> {
        if (!fresh()) return RoomResult.Rejected(RoomFailure.NOT_READY)
        val owner = ledger.admittedSyncConnection(scope, syncToken) ?: return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        records.values.firstOrNull { it.scope == scope && it.proof == syncToken }?.let {
            if (it.original != owner.id || it.connection != owner.id || it.pending) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
            return RoomResult.Value(Grant(incarnation, it.secret))
        }
        val slot = currentPlayers[owner.id] ?: return RoomResult.Rejected(RoomFailure.NOT_READY)
        val frozen = if (publication.phase == "match") frozenPlayers[owner.id] else null
        if (publication.phase == "lobby" && scope != publication.scope ||
            publication.phase == "match" && (frozen == null || frozen.first != slot) ||
            publication.phase !in setOf("lobby", "match")) return RoomResult.Rejected(RoomFailure.NOT_READY)
        if (records.size >= maxRecords) return RoomResult.Rejected(RoomFailure.LIMIT_REACHED)
        if (records.values.any { it.original == owner.id }) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        var secret: String
        do { secret = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) } } while (secret in records)
        records[secret] = Record(scope, syncToken, secret, owner.id, owner.id, slot, frozen?.second, contentRevision = ledger.requiredContentRevision)
        return RoomResult.Value(Grant(incarnation, secret))
    }

    @Synchronized internal fun publish(report: EngineReport, snapshot: MatchSnapshot, validFor: Duration,
        sampledAtNanos: Long = nanoTime()) {
        if (closed) return
        val age = nanoTime() - sampledAtNanos
        if (age < 0 || age >= validFor.toNanos()) { invalidate(); return }
        val scope = "${report.sessionId.value}:${report.generation.value}"
        if (session != null && session != report.sessionId) clearRecords()
        session = report.sessionId
        val phase = when (report.phase) { EnginePhase.LOBBY -> "lobby"; EnginePhase.IN_MATCH -> "match"; else -> "unavailable" }
        if (phase == "unavailable") { invalidate(); return }
        if (phase == "lobby" && match != null) clearRecords()
        val players = snapshot.players.filter { it.connected && it.remoteHuman }
        val ids = players.map { it.registrationConnection }
        if (ids.any { it == null } || ids.filterNotNull().distinct().size != ids.size ||
            players.map { it.slot }.distinct().size != players.size) { invalidate(); return }
        val live = players.associate { it.registrationConnection!! to it.slot }
        if (phase == "match") {
            val facts = snapshot.startFacts
            val roster = snapshot.startParticipants
            if (facts == null || roster == null || facts.generation != report.generation || facts.origin != report.matchTimeOrigin) { invalidate(); return }
            val humans = roster.filter { it.remoteHuman }
            if (humans.any { it.participantId == null || it.connected && it.registrationConnection == null } ||
                humans.distinctBy { it.participantId }.size != humans.size ||
                roster.map { it.slot }.distinct().size != roster.size) { invalidate(); return }
            // An offline entrant may have no original registration. Only a proven binding can own a grant.
            val boundStarters = humans.filter { it.registrationConnection != null }
            val frozen = boundStarters.associate { it.registrationConnection!! to (it.slot to it.participantId!!) }
            if (frozen.size != boundStarters.size || (humans.isNotEmpty() && frozen.isEmpty())) { invalidate(); return }
            if (match != null && (match != facts.origin || matchGeneration != facts.generation)) clearRecords()
            if (match != null && frozenPlayers != frozen) { invalidate(); return }
            if (match == null) {
                records.entries.removeIf { (_, record) -> record.original !in frozen }
                records.values.forEach { record ->
                    val start = frozen.getValue(record.original)
                    record.slot = start.first; record.participant = start.second
                }
                match = facts.origin; matchGeneration = facts.generation
            }
            frozenPlayers = frozen
            if (records.values.any { r -> humans.none { it.slot == r.slot && it.participantId == r.participant && it.registrationConnection == r.original } ||
                    r.connection?.let { id -> !r.pending && live[id] != r.slot } == true }) { invalidate(); return }
        } else {
            records.entries.removeIf { it.value.connection == null }
            records.values.forEach { record -> live[record.original]?.let { record.slot = it } }
        }
        currentPlayers = live
        publication = Status(scope, phase, true)
        deadline = sampledAtNanos + validFor.toNanos()
    }
    @Synchronized internal fun invalidate() { publication = Status(publication.scope, "unavailable", false); currentPlayers = emptyMap() }
    @Synchronized internal fun close() { closed = true; clearRecords(); invalidate() }
    private fun clearRecords() { records.clear(); currentPlayers = emptyMap(); frozenPlayers = emptyMap(); match = null; matchGeneration = null }
    @Synchronized internal fun claim(secret: String, connection: ConnectionId, existingSlot: Int?, protocolVersion: Int = 3, attemptNonce: String? = null): RoomResult<Unit> {
        if (!fresh() || publication.phase != "match") return RoomResult.Rejected(RoomFailure.NOT_READY)
        val record = records[secret] ?: return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (protocolVersion == 4 && attemptNonce?.matches(Regex("[0-9a-f]{32}")) != true) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (record.contentRevision != ledger.requiredContentRevision || ledger.requiredContentRevision != null && protocolVersion != 4)
            return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (record.participant == null || existingSlot != record.slot || record.connection != null) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        val result = ledger.claimResume(ConnectionRef(ledger.room, connection))
        if (result is RoomResult.Value) { record.connection = connection; record.pending = true; record.attemptNonce = attemptNonce }
        return result
    }

    /** Read-only confirmation for this exact native reconnect, never a seat allocation or lease extension. */
    @Synchronized fun checkResume(scope: String, secret: String, attemptNonce: String): RoomResult<RoomAdmissionLedger.SyncLeaseSnapshot> {
        if (!fresh() || publication.phase != "match" || publication.scope != scope) return RoomResult.Rejected(RoomFailure.NOT_READY)
        val record = records[secret] ?: return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        if (record.attemptNonce != attemptNonce || record.contentRevision != ledger.requiredContentRevision) return RoomResult.Rejected(RoomFailure.NOT_AUTHORIZED)
        val connection = record.connection ?: return RoomResult.Rejected(RoomFailure.NOT_READY)
        val remaining = ((deadline - nanoTime()) / 1_000_000).coerceIn(1_000, 5_000)
        val snapshot = ledger.resumeSnapshot(scope, connection, remaining) ?: return RoomResult.Rejected(RoomFailure.NOT_READY)
        return RoomResult.Value(snapshot)
    }
    @Synchronized internal fun validateSlot(connection: ConnectionId, slot: Int?): Boolean =
        fresh() && publication.phase == "match" && records.values.any { it.connection == connection && it.pending && it.slot == slot && it.contentRevision == ledger.requiredContentRevision }
    @Synchronized internal fun complete(connection: ConnectionId, slot: Int?): Boolean {
        if (!validateSlot(connection, slot)) return false
        if (ledger.admit(ConnectionRef(ledger.room, connection)) !is RoomResult.Value) return false
        records.values.first { it.connection == connection && it.pending }.pending = false
        return true
    }
    @Synchronized internal fun closed(connection: ConnectionId) {
        val record = records.values.firstOrNull { it.connection == connection }
        if (record != null) {
            if (match == null && !ledger.startInProgress()) records.remove(record.secret)
            else { record.connection = null; record.pending = false }
        }
        ledger.left(ConnectionRef(ledger.room, connection))
    }
    companion object {
        const val QUERY_PREFIX = "txjsmd3r_"
        const val CONTENT_QUERY_PREFIX = "txjsmd4r_"
        fun isResumeQuery(query: String?) = query?.let { it.startsWith(QUERY_PREFIX) || it.startsWith(CONTENT_QUERY_PREFIX) } == true
    }
}
