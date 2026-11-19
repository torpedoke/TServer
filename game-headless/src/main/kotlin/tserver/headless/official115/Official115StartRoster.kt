package tserver.headless.official115

import tserver.game.*
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

/** Host-copied connection identities, never a callback into the adapter while holding official locks. */
internal data class Official115StartIdentity(
    val connection: Any,
    val id: PlayerId,
    val joinSequence: Long,
    val authenticatedAccount: AuthenticatedPlayerAccount? = null,
    val registrationConnection: tserver.room.ConnectionId? = null,
)

internal class Official115StartContext(val generation: MatchGeneration, identities: List<Official115StartIdentity>) {
    val identities: List<Official115StartIdentity> = Collections.unmodifiableList(ArrayList(identities))
}

/** Published once, after successful map loading and before simulation readiness. No live Player escapes. */
internal class Official115MatchStart(
    val origin: MatchTimeOrigin,
    val facts: MatchStartFacts?,
    participants: List<PlayerView>?,
) {
    val participants: List<PlayerView>? = participants?.let { Collections.unmodifiableList(ArrayList(it)) }
}

/** Lightweight scalar facts copied together on the game thread. */
internal data class Official115ReportFacts(
    val inMatch: Boolean,
    val lobbyOpen: Boolean,
    val tick: Long?,
    val resyncCount: Int,
    val origin: MatchTimeOrigin?,
    val startAttempt: MatchStartAttempt?,
)

/** One game-thread observation, not a join of an earlier report and a later member sample. */
internal data class Official115Observation(
    val connections: List<Official115Connection>,
    val report: Official115ReportFacts,
    val start: Official115MatchStart? = null,
    val registrationCapacity: Int? = null,
    val teamsLocked: Boolean? = null,
    val lobbySettings: LobbySettings? = null,
    val lobbyRules: LobbyRulesObservation? = null,
    val matchRules: MatchRules? = null,
)

/**
 * PC 1.15: n.b(true) enumerates as[0,f), including the additional spectator range [c,f).
 * n.k(-1)/k(-2) are special, slot-less players, not entrants. The detached headless host is excluded.
 * Call ONLY at the confirmed load boundary on the game thread under network -> bC locks.
 * No later sample is allowed to repair a missing proof; null means incomplete for this whole match.
 */
internal class Official115StartRoster(
    private val playerType: Class<*>,
    private val humanType: Class<*>,
    private val aiType: Class<*>,
) {
    private val slots = playerType.getDeclaredField("as").apply {
        require(Modifier.isStatic(modifiers) && type.isArray && type.componentType == playerType)
        check(trySetAccessible())
    }
    private val total = playerType.getField("f").apply {
        require(Modifier.isStatic(modifiers) && type == Int::class.javaPrimitiveType)
    }
    private val ordinary = playerType.getField("c").apply {
        require(Modifier.isStatic(modifiers) && type == Int::class.javaPrimitiveType)
    }
    private val playerAt = playerType.getMethod("k", Int::class.javaPrimitiveType).apply {
        require(Modifier.isStatic(modifiers) && returnType == playerType)
    }
    private val all = playerType.getMethod("b", Boolean::class.javaPrimitiveType).apply {
        require(Modifier.isStatic(modifiers) && List::class.java.isAssignableFrom(returnType))
    }
    private val slot = playerType.getField("k")
    private val name = playerType.getField("v")
    private val team = playerType.getField("r")
    private val fingerprint = playerType.getField("O")
    private val spectator = playerType.getMethod("b").apply { require(returnType == Boolean::class.javaPrimitiveType) }

    fun freeze(context: Official115StartContext, origin: MatchTimeOrigin, connections: List<Official115Connection>): List<PlayerView>? {
        val count = total.getInt(null)
        val capacity = ordinary.getInt(null)
        val table = slots.get(null) as? Array<*> ?: return null
        if (capacity <= 0 || count < capacity || count > table.size || table.drop(count).any { it != null }) return null
        val listed = all.invoke(null, true) as? List<*> ?: return null
        val occupied = table.take(count).filterNotNull()
        if (occupied.isEmpty() || listed.size != occupied.size || listed.any { it == null || !playerType.isInstance(it) }) return null
        val distinct = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        if (!listed.all { distinct.add(requireNotNull(it)) } || occupied.any { it !in distinct }) return null
        val byPlayer = IdentityHashMap<Any, Official115Connection>()
        for (connection in connections) {
            val player = connection.player ?: continue
            if (connection.connected && byPlayer.put(player, connection) != null) return null
        }
        val identities = IdentityHashMap<Any, Official115StartIdentity>()
        context.identities.forEach { identities[it.connection] = it }
        val result = ArrayList<PlayerView>(occupied.size)
        for (index in 0 until count) {
            val player = table[index] ?: continue
            if (!playerType.isInstance(player) || slot.getInt(player) != index || playerAt.invoke(null, index) !== player) return null
            val ai = aiType.isInstance(player)
            if (!ai && !humanType.isInstance(player)) return null
            val watching = spectator.invoke(player) == true
            val teamIndex = team.getInt(player)
            if ((watching && teamIndex != -3) || (!watching && teamIndex !in 0..99)) return null
            val live = byPlayer[player]
            if (live != null && (live.slot != index || live.ai != ai || live.spectator != watching)) return null
            val identity = live?.let { identities[it.connection] } ?: identities[player]
            // An unobserved/disconnected human is still an entrant. A synthetic *start-only* PlayerId
            // deliberately cannot resolve to a message connection; participantId is the stable identity.
            result += PlayerView(
                id = identity?.id ?: PlayerId("start-${origin.matchId}-slot-$index"),
                generation = context.generation,
                slot = index,
                connected = live?.connected == true,
                remoteHuman = !ai,
                joinSequence = identity?.joinSequence ?: 0L,
                name = name.get(player) as? String,
                team = if (watching) null else LobbyTeam.Fixed(teamIndex),
                ai = ai,
                spectator = watching,
                participantId = MatchParticipantId("official-115-${origin.matchId}-slot-$index"),
                clientFingerprint = if (ai) null else (fingerprint.get(player) as? String)?.takeIf { it.isNotBlank() },
                authenticatedAccount = if (ai) null else identity?.authenticatedAccount,
                registrationConnection = if (!ai && live?.remoteHuman == true) identities[live.connection]?.registrationConnection else null,
            )
        }
        return Collections.unmodifiableList(result)
    }
}

/** Engine-private authorization proof, intentionally stricter than the read-only logical roster.
 * A resync/reconnect that replaces Player objects preserves roster identity but is not sufficient
 * evidence to authorize new writes: fail closed until a stronger rebinding proof is implemented. */
internal class Official115SpawnParticipants(
    private val start: Official115MatchStart,
    players: Map<Int, Any>,
) {
    private val players = players.toMap()

    fun rejection(request: GuardedUnitSpawnRequest, context: GameplayContext, currentStart: Official115MatchStart?,
        currentPlayer: Any?): UnitGameplayFailure? {
        val facts = currentStart?.facts ?: return UnitGameplayFailure.NOT_READY
        val roster = currentStart.participants ?: return UnitGameplayFailure.NOT_READY
        if (request.expectedContext != context || currentStart !== start || facts.generation != context.generation ||
            facts.origin != currentStart.origin) return UnitGameplayFailure.STALE_CONTEXT
        val entrant = roster.singleOrNull { it.slot == request.ownerSlot && it.participantId == request.expectedParticipantId }
            ?: return UnitGameplayFailure.STALE_CONTEXT
        if (entrant.spectator != false) return UnitGameplayFailure.NOT_AUTHORIZED
        if (currentPlayer == null) return UnitGameplayFailure.NOT_FOUND
        if (players[request.ownerSlot] !== currentPlayer) return UnitGameplayFailure.STALE_CONTEXT
        return null
    }
}
