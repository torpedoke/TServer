package tserver.runtime.notification

import tserver.runtime.toApiAuthenticatedAccount

import tserver.api.MessageScope
import tserver.api.MessageTarget
import tserver.api.Registration
import tserver.api.RoomPhase
import tserver.api.match.MatchId
import tserver.api.match.MatchRef
import tserver.api.room.*
import tserver.game.LobbyTeam
import tserver.game.MatchSnapshot
import tserver.game.MessageConnectionRef
import tserver.game.PlayerView
import tserver.runtime.plugin.rethrowFatalPluginError
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

/** 宿主单线程目录。完整开局名单只接受适配器明确提供的 startParticipants。 */
internal class SessionRoomView(
    private val clock: () -> Long = System::nanoTime,
    private val id: () -> String = { UUID.randomUUID().toString() },
    private val collectionTimeoutNanos: Long = 5_000_000_000L,
) : AutoCloseable {
    private val ownerThread = Thread.currentThread()
    private val logger = Logger.getLogger(javaClass.name)
    private val listeners = LinkedHashSet<Listener>()
    private var current: RoomViewSnapshot? = null
    private var summary: Summary? = null
    private var revision = 0L
    private var rosterRevision = 0L
    private var match: MatchRef? = null
    private var trustedMatchId: String? = null
    private var matchStartedAt = 0L
    private var frozen: List<MatchRosterEntry>? = null
    private val observed = LinkedHashMap<String, MatchRosterEntry>()
    private var conflict: RosterProblem? = null
    private var closed = false

    private class Listener(val active: () -> Boolean, val callback: RoomViewListener) {
        var closed = false
    }

    private data class Summary(
        val scope: MessageScope,
        val connections: List<ConnectionView>,
        val match: MatchRef?,
        val state: RosterState?,
        val entries: List<MatchRosterEntry>,
        val problems: List<RosterProblem>,
        val teamsLocked: Boolean?,
    )

    internal inner class Lease(private val active: () -> Boolean) : PluginRoomView, AutoCloseable {
        private var leaseClosed = false
        private val owned = LinkedHashSet<Listener>()

        override fun snapshot(): RoomViewResult {
            if (Thread.currentThread() !== ownerThread) return RoomViewResult.Rejected(RoomViewFailure.WRONG_THREAD)
            if (closed || leaseClosed || !active()) return RoomViewResult.Rejected(RoomViewFailure.OWNER_CLOSED)
            return current?.let(RoomViewResult::Available) ?: RoomViewResult.Rejected(RoomViewFailure.UNAVAILABLE)
        }

        override fun subscribe(listener: RoomViewListener): Registration {
            check(Thread.currentThread() === ownerThread && !closed && !leaseClosed && active()) { "玩家目录租约无效" }
            check(listeners.size < MAX_LISTENERS) { "玩家目录订阅数已达上限" }
            val subscription = Listener(active, listener)
            listeners += subscription
            owned += subscription
            return Registration {
                subscription.closed = true
                listeners.remove(subscription)
                owned.remove(subscription)
            }
        }

        override fun close() {
            leaseClosed = true
            owned.forEach { it.closed = true; listeners.remove(it) }
            owned.clear()
        }
    }

    fun lease(active: () -> Boolean): Lease = Lease(active)

    fun snapshotForHost(): RoomViewSnapshot? {
        check(Thread.currentThread() === ownerThread)
        return current
    }

    fun clear() {
        check(Thread.currentThread() === ownerThread)
        current = null
        summary = null
        resetMatch()
    }

    fun observe(snapshot: MatchSnapshot, scope: MessageScope, recipients: List<MessageConnectionRef>) {
        check(Thread.currentThread() === ownerThread)
        if (closed) return
        if (scope.sessionId != snapshot.sessionId.value || scope.generation != snapshot.generation.value) {
            clear()
            return
        }
        val refs = recipients.filter { it.sessionId == snapshot.sessionId && it.instanceId == scope.instanceId }
            .associateBy { it.player }
        val connections = snapshot.players.asSequence()
            .filter { it.connected && it.remoteHuman && it.generation == snapshot.generation }
            .map { player ->
                ConnectionView(player.id.value, refs[player.id]?.let(::target), player.name, player.slot, team(player), snapshot.controller == player.id,
                    player.remoteHuman, player.ai, player.spectator, player.participantId?.value,
                    authenticatedAccount = player.authenticatedAccount.toApiAuthenticatedAccount())
            }.sortedBy { it.playerId }.toList()

        if (scope.phase == RoomPhase.IN_MATCH) {
            val facts = snapshot.startFacts
            val validFacts = facts?.takeIf {
                it.generation == snapshot.generation && it.origin.matchId.isNotBlank()
            }
            val logicalId = validFacts?.origin?.matchId
            val sameLogicalMatch = logicalId != null && logicalId == trustedMatchId && match?.sessionId == scope.sessionId
            if (match == null || (!sameLogicalMatch &&
                    (match?.sessionId != scope.sessionId || match?.generation != scope.generation ||
                        (logicalId != null && logicalId != trustedMatchId)))) {
                resetMatch()
                trustedMatchId = logicalId
                match = MatchRef(MatchId(logicalId ?: id()), scope.sessionId, scope.generation)
                matchStartedAt = clock()
            } else if (sameLogicalMatch && match?.generation != scope.generation) {
                // Technical context changed with explicit same-match evidence, not a new roster.
                match = MatchRef(MatchId(logicalId!!), scope.sessionId, scope.generation)
            }
            if (facts != null && validFacts == null) conflict = RosterProblem.INVALID_PARTICIPANT
            val seenParticipants = HashSet<String>()
            val seenSlots = HashSet<Int>()
            snapshot.participants.filter { it.generation == snapshot.generation }.forEach { player ->
                val entry = entry(player, refs[player.id]) ?: return@forEach
                if (!seenParticipants.add(entry.participantId) || !seenSlots.add(entry.slotAtStart)) {
                    conflict = RosterProblem.DUPLICATE_PARTICIPANT
                }
                val previous = observed[entry.participantId]
                if (previous == null) observed[entry.participantId] = entry
                else if (previous.slotAtStart != entry.slotAtStart && conflict == null) conflict = RosterProblem.ROSTER_CHANGED
            }
            snapshot.startParticipants?.takeIf { facts == null || validFacts != null }?.let { start ->
                val entries = start.mapNotNull { entry(it, refs[it.id]) }
                val valid = start.isNotEmpty() && entries.size == start.size &&
                    start.all { it.generation == snapshot.generation && it.slot >= 0 &&
                        it.ai != null && it.spectator != null &&
                        (it.spectator == true || it.team is LobbyTeam.Fixed) } &&
                    entries.map { it.participantId }.distinct().size == entries.size &&
                    entries.map { it.slotAtStart }.distinct().size == entries.size
                if (!valid) conflict = RosterProblem.INVALID_PARTICIPANT
                else if (frozen == null) frozen = entries.sortedBy { it.participantId }
                else if (frozen!!.map(::identityFields) != entries.sortedBy { it.participantId }.map(::identityFields)) {
                    conflict = RosterProblem.ROSTER_CHANGED
                }
            }
            frozen?.let { roster ->
                val known = roster.associateBy { it.participantId }
                if (snapshot.participants.any { player ->
                        if (player.generation != snapshot.generation || player.spectator != false) false
                        else player.participantId?.value?.let { participant ->
                            val original = known[participant]
                            original == null || original.slotAtStart != player.slot ||
                                (team(player) != null && original.teamAtStart != team(player)) ||
                                (player.ai != null && original.ai != player.ai)
                        } == true
                    }) conflict = RosterProblem.ROSTER_CHANGED
            }
        } else {
            resetMatch()
        }

        val state = if (match == null) null else when {
            conflict != null -> RosterState.CONFLICT
            frozen != null -> RosterState.READY
            clock() - matchStartedAt >= collectionTimeoutNanos -> RosterState.INCOMPLETE
            else -> RosterState.COLLECTING
        }
        val entries = frozen ?: observed.values.sortedBy { it.participantId }
        val problems = when (state) {
            RosterState.COLLECTING, RosterState.INCOMPLETE -> listOf(RosterProblem.START_ROSTER_UNCONFIRMED)
            RosterState.CONFLICT -> listOf(requireNotNull(conflict))
            else -> emptyList()
        }
        val teamsLocked = snapshot.teamsLocked
        val next = Summary(scope, connections, match, state, entries, problems, teamsLocked)
        val previous = summary
        val changed = previous != next
        if (changed) {
            revision++
            if (previous?.match != next.match || previous?.state != next.state ||
                previous?.entries != next.entries || previous?.problems != next.problems) rosterRevision++
            summary = next
        }
        val roster = match?.let { MatchRoster(it, requireNotNull(state), rosterRevision, entries, problems) }
        val view = RoomViewSnapshot(scope, revision, snapshot.tick, connections, match, roster, teamsLocked)
        current = view
        if (changed) listeners.toList().forEach { listener ->
            if (!listener.closed && isActive(listener)) try {
                listener.callback.onChange(view)
            } catch (error: Throwable) {
                rethrowFatalPluginError(error)
                logger.log(Level.WARNING, "插件玩家目录监听异常", error)
            }
        }
    }

    private fun resetMatch() {
        match = null
        trustedMatchId = null
        rosterRevision = 0
        frozen = null
        observed.clear()
        conflict = null
    }

    private fun entry(player: PlayerView, ref: MessageConnectionRef?): MatchRosterEntry? =
        player.participantId?.value?.takeIf { it.isNotBlank() }?.let {
            MatchRosterEntry(it, player.name, player.slot, team(player), player.remoteHuman, player.ai, player.spectator,
                ref?.let(::target), authenticatedAccount = player.authenticatedAccount.toApiAuthenticatedAccount())
        }

    private fun target(ref: MessageConnectionRef) = MessageTarget(ref.sessionId.value, ref.instanceId, ref.player.value)
    private fun team(player: PlayerView) = (player.team as? LobbyTeam.Fixed)?.index
    private fun identityFields(entry: MatchRosterEntry) =
        listOf(entry.participantId, entry.slotAtStart, entry.teamAtStart, entry.remoteHuman, entry.ai, entry.spectator,
            entry.authenticatedAccount)
    private fun isActive(listener: Listener): Boolean = try { listener.active() } catch (_: Exception) { false }

    override fun close() {
        closed = true
        listeners.forEach { it.closed = true }
        listeners.clear()
        current = null
        summary = null
        resetMatch()
    }

    private companion object { const val MAX_LISTENERS = 64 }
}
