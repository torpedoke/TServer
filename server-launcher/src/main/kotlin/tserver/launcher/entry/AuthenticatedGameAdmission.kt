package tserver.launcher.entry

import tserver.game.*
import tserver.room.*
import tserver.runtime.auth.RegistrationAuthentication
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.UUID

/** Worker-local authority. Only authenticated loopback control can issue tickets. Never plugin writable. */
internal class AuthenticatedGameAdmission(private val nanoTime: () -> Long = System::nanoTime) : RegistrationAuthentication {
    private data class Participant(val id: String, val slot: Int, val fingerprint: String?, val connected: Boolean,
        val account: AuthenticatedPlayerAccount)
    private class Grant(val token: String, val account: AuthenticatedPlayerAccount, val identity: ConnectionIdentity,
        val epoch: String, val match: String?, val participant: Participant?, val expires: Long) {
        var admitted = false
    }
    private val random = SecureRandom()
    private val tickets = linkedMapOf<String, Grant>()
    private val claims = mutableMapOf<ConnectionId, Grant>()
    private var epoch = UUID.randomUUID().toString()
    private var match: String? = null
    private var lobby = false
    private var ready = false
    private var publishedAt = 0L
    private var publicationNanos = 0L
    private var joinInMatch = false
    private var reconnectInMatch = false
    private var participants = emptyMap<String, Participant>()
    private var originalAccounts = emptySet<String>()
    private var originalSlots = emptySet<Int>()
    private var connectedSlots = emptyMap<Int, Set<String?>>()
    private var connectedAccounts = emptySet<String>()
    private var fingerprintOwners = emptyMap<String, Set<String>>()
    private val ttl = Duration.ofSeconds(30).toNanos()
    private val freshness = Duration.ofSeconds(5)
    private fun fresh() = ready && nanoTime() - publishedAt < publicationNanos
    @Synchronized fun reset() {
        epoch = UUID.randomUUID().toString(); tickets.clear(); claims.clear(); participants = emptyMap()
        connectedSlots = emptyMap(); connectedAccounts = emptySet(); fingerprintOwners = emptyMap()
        originalAccounts = emptySet(); originalSlots = emptySet()
        ready = false; lobby = false; match = null
    }
    @Synchronized fun invalidate() { ready = false }
    @Synchronized fun publish(snapshot: MatchSnapshot, inLobby: Boolean, admitting: Boolean,
        joinInMatch: Boolean = false, reconnectInMatch: Boolean = false,
        publicationLifetime: Duration = freshness, publishedAtNanos: Long = nanoTime(),
    ) {
        val next = if (inLobby) null else snapshot.startFacts?.origin?.matchId
        if (match != next || lobby != inLobby) tickets.clear()
        match = next; lobby = inLobby
        this.joinInMatch = joinInMatch; this.reconnectInMatch = reconnectInMatch
        publicationNanos = publicationLifetime.coerceAtMost(freshness).coerceAtLeast(Duration.ZERO).toNanos()
        ready = admitting && (inLobby || next != null); publishedAt = publishedAtNanos
        connectedSlots = snapshot.players.filter { it.connected }.groupBy { it.slot }
            .mapValues { (_, players) -> players.map { it.authenticatedAccount?.accountId }.toSet() }
        connectedAccounts = snapshot.players.filter { it.connected }.mapNotNull { it.authenticatedAccount?.accountId }.toSet()
        // Include newcomers as well as originals; conflicting fingerprint ownership fails closed.
        fingerprintOwners = (snapshot.players.filter { it.connected } + if (inLobby) emptyList() else snapshot.participants)
            .mapNotNull { p -> p.authenticatedAccount?.accountId?.let { id -> p.clientFingerprint?.let { it to id } } }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
        originalAccounts = if (inLobby) emptySet() else snapshot.participants.mapNotNull { it.authenticatedAccount?.accountId }.toSet()
        originalSlots = if (inLobby) emptySet() else snapshot.participants.map { it.slot }.toSet()
        // Duplicate account evidence is not proof of a unique original participant.
        val originals = if (inLobby) emptyList() else snapshot.participants
        val slotCounts = originals.groupingBy { it.slot }.eachCount()
        val participantCounts = originals.mapNotNull { it.participantId }.groupingBy { it }.eachCount()
        val accountCounts = originals.mapNotNull { it.authenticatedAccount?.accountId }.groupingBy { it }.eachCount()
        participants = originals.mapNotNull { p ->
            val account = p.authenticatedAccount ?: return@mapNotNull null
            if (accountCounts[account.accountId] != 1) return@mapNotNull null
            val id = p.participantId?.value ?: return@mapNotNull null
            if (p.slot < 0 || slotCounts[p.slot] != 1 || participantCounts[p.participantId] != 1) return@mapNotNull null
            account.accountId to Participant(id, p.slot, p.clientFingerprint, p.connected, account)
        }.toMap()
        expire()
    }
    private fun expire() {
        val now = nanoTime()
        tickets.entries.removeIf { now >= it.value.expires || it.value.epoch != epoch }
        claims.entries.removeIf { !it.value.admitted && now >= it.value.expires }
    }
    private fun fingerprintAllowed(account: AuthenticatedPlayerAccount, identity: ConnectionIdentity): Boolean =
        identity.clientFingerprint?.let { fp -> fingerprintOwners[fp]?.any { it != account.accountId } } != true
    private fun route(account: AuthenticatedPlayerAccount, identity: ConnectionIdentity): String? {
        if (!fresh() || !fingerprintAllowed(account, identity) || account.accountId in connectedAccounts) return null
        if (lobby) return "NEW"
        if (account.accountId in originalAccounts) {
            val p = participants[account.accountId] ?: return null
            return if (reconnectInMatch && p.account == account && !p.connected &&
                connectedSlots[p.slot]?.any { it != account.accountId } != true &&
                !p.fingerprint.isNullOrBlank() && p.fingerprint == identity.clientFingerprint) "RECONNECT" else null
        }
        return if (joinInMatch) "NEW" else null
    }
    /** Fresh room association only, not permission to reconnect or join. Never mutates grants or deadlines. */
    @Synchronized fun hasParticipation(accountId: String): Boolean =
        fresh() && (accountId in originalAccounts || accountId in connectedAccounts)

    /** Read-only probe: no ticket, claim, deadline refresh or expiry mutation. */
    @Synchronized fun routeKind(account: AuthenticatedPlayerAccount, identity: ConnectionIdentity): String? {
        val kind = route(account, identity) ?: return null
        val now = nanoTime()
        val liveTickets = tickets.values.filter { it.epoch == epoch && now < it.expires }
        val liveClaims = claims.values.filter { it.admitted || now < it.expires }
        if (liveTickets.size >= 128 || liveClaims.size >= 128 ||
            liveTickets.any { it.account.accountId == account.accountId } ||
            liveClaims.any { it.account.accountId == account.accountId }) return null
        val fingerprint = identity.clientFingerprint
        if (fingerprint != null && (liveClaims.any { it.identity.clientFingerprint == fingerprint && it.account.accountId != account.accountId } ||
            liveTickets.any { it.identity.clientFingerprint == fingerprint && it.account.accountId != account.accountId })) return null
        return kind
    }
    /** Null route + !isReady denotes transient unavailability, not failed authentication. */
    @Synchronized fun isReady(): Boolean = fresh()
    @Synchronized fun issue(account: AuthenticatedPlayerAccount, identity: ConnectionIdentity): String? {
        expire()
        val kind = routeKind(account, identity) ?: return null
        val participant = if (kind == "RECONNECT") participants[account.accountId] else null
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        tickets[token] = Grant(token, account, identity, epoch, match, participant, nanoTime() + ttl)
        return token
    }
    private fun pendingValid(g: Grant): Boolean {
        if (g.epoch != epoch || g.match != match || nanoTime() >= g.expires) return false
        val kind = route(g.account, g.identity) ?: return false
        return if (g.participant == null) kind == "NEW" else kind == "RECONNECT" && participants[g.account.accountId] == g.participant
    }
    @Synchronized override fun claim(attempt: RegistrationAttempt): String? {
        expire()
        if (!fresh()) return "Authenticated room is not ready"
        val ticket = attempt.query?.let(tickets::get) ?: return "Connect through an authenticated Entry"
        if (ticket.identity.name != attempt.claimedName || ticket.identity.clientFingerprint != attempt.clientFingerprint)
            return "Login ticket identity changed"
        if (!pendingValid(ticket)) return "Authenticated route changed or original participant unavailable"
        if (claims.containsKey(attempt.connection) || claims.values.any { it.account.accountId == ticket.account.accountId })
            return "Account already connected"
        tickets.remove(ticket.token)
        claims[attempt.connection] = ticket
        return null
    }
    @Synchronized override fun valid(connection: ConnectionId): Boolean {
        val g = claims[connection] ?: return false
        return fresh() && g.epoch == epoch && fingerprintAllowed(g.account, g.identity) && (g.admitted || pendingValid(g))
    }
    @Synchronized override fun validateSlot(connection: ConnectionId, slot: Int?): Boolean {
        val g = claims[connection] ?: return false
        return valid(connection) && slot != null && connectedSlots[slot]?.any { it != g.account.accountId } != true &&
            (if (g.participant == null) slot !in originalSlots else g.participant.slot == slot)
    }
    @Synchronized override fun reconnect(connection: ConnectionId) = claims[connection]?.participant != null
    @Synchronized override fun account(connection: ConnectionId): AuthenticatedPlayerAccount? = claims[connection]?.account
    @Synchronized override fun registered(connection: ConnectionId): Boolean {
        if (!valid(connection)) return false
        claims[connection]?.admitted = true
        return true
    }
    @Synchronized override fun closed(connection: ConnectionId) { claims.remove(connection) }
}
