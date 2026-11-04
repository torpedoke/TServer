package tserver.api.policy

import tserver.api.LobbyAiDifficulty
import tserver.api.LobbyFogMode
import tserver.api.LobbyMapSelection
import tserver.api.LobbyStartingCredits
import tserver.api.MessageScope
import tserver.room.RoomRef
import java.util.Collections

/** Bound by the host entry point, never read from a plugin-supplied action or claimed role. */
enum class LobbyActionSource { PLAYER, TRUSTED_HOST, PLUGIN }

/** An identity at the sampled position; an id or slot alone cannot authorize a replacement member. */
data class LobbyActionMemberRef(val id: String, val joinSequence: Long, val slot: Int)

sealed interface LobbyActionActor {
    data class Player(val member: LobbyActionMemberRef) : LobbyActionActor
    data object TrustedHost : LobbyActionActor
    /** null means a legacy plugin-facing entry lacked a host-bound owner; it is NOT a host identity. */
    data class Plugin(val owner: String?) : LobbyActionActor
}

sealed interface LobbyActionTeam {
    data object Auto : LobbyActionTeam
    data class Fixed(val index: Int) : LobbyActionTeam
}

sealed interface LobbyActionPosition {
    data class Slot(val index: Int) : LobbyActionPosition
    data object Spectator : LobbyActionPosition
}

/** Only fields revalidated together at the final engine write boundary are exposed. No live objects. */
data class LobbyActionMember(
    val ref: LobbyActionMemberRef,
    val generation: Long,
    val connected: Boolean,
    val remoteHuman: Boolean,
    val ai: Boolean?,
    val spectator: Boolean?,
    val team: LobbyActionTeam?,
)

data class LobbyActionSettings(
    val map: LobbyMapSelection,
    val aiDifficulty: LobbyAiDifficulty,
    val startingUnits: String,
    val fog: LobbyFogMode,
    val startingCredits: LobbyStartingCredits,
    val incomeMultiplier: Float,
    val noNukes: Boolean,
    val sharedControl: Boolean,
)

data class LobbyActionRules(
    val teamsLocked: Boolean,
    val fixedTeams: Boolean,
    val allowSpectators: Boolean,
    val capacity: Int,
    /** Optional, independently sampled rules. Missing facts must not be fabricated for older backends. */
    val revealedMap: Boolean? = null,
    val roomLocked: Boolean? = null,
    val unitCap: Int? = null,
)

/** null means unchanged, including for boolean rules; this is a typed patch, not an arbitrary map. */
data class LobbyActionSettingsPatch(
    val map: LobbyMapSelection? = null,
    val aiDifficulty: LobbyAiDifficulty? = null,
    val startingUnits: String? = null,
    val fog: LobbyFogMode? = null,
    val startingCredits: LobbyStartingCredits? = null,
    val incomeMultiplier: Float? = null,
    val noNukes: Boolean? = null,
    val sharedControl: Boolean? = null,
    val teamsLocked: Boolean? = null,
    val fixedTeams: Boolean? = null,
    val allowSpectators: Boolean? = null,
    val revealedMap: Boolean? = null,
    val roomLocked: Boolean? = null,
    /** Requested per-team unit limit, in 1..1_000_000; not the member capacity. */
    val unitCap: Int? = null,
)

/** Every operation is an intent, not a statement that it has executed or passed engine hard rules. */
sealed interface LobbyActionIntent {
    data class UpdateSettings(val patch: LobbyActionSettingsPatch) : LobbyActionIntent
    data object AddAi : LobbyActionIntent
    /** Legacy removal may be an AI or human; inspect the authoritative roster, not a guessed type. */
    data class RemovePlayer(val target: LobbyActionMemberRef) : LobbyActionIntent
    data class RemoveAi(val target: LobbyActionMemberRef) : LobbyActionIntent
    data class KickPlayer(val target: LobbyActionMemberRef, val reason: String) : LobbyActionIntent
    data class SetTeam(
        val target: LobbyActionMemberRef,
        val team: LobbyActionTeam,
        val expectedSlot: Int?,
        val expectedJoinSequence: Long?,
        val selfService: Boolean,
    ) : LobbyActionIntent
    /**
     * Native moves can swap an occupied position under official permission rules. Policies MUST
     * consider destinationOccupant (and the full roster), not just target. allowSwap is permission
     * to attempt that behavior, never permission to bypass locked/fixed teams or actor authority.
     * Spectator allocation may choose a free engine slot; it is not a caller-selected second actor.
     */
    data class MovePlayer(
        val target: LobbyActionMemberRef,
        val position: LobbyActionPosition,
        val team: LobbyActionTeam?,
        val allowSwap: Boolean,
        val destinationOccupant: LobbyActionMemberRef?,
        val expectedSlot: Int?,
        val expectedJoinSequence: Long?,
        val selfService: Boolean,
    ) : LobbyActionIntent
    data class SwapPlayers(val first: LobbyActionMemberRef, val second: LobbyActionMemberRef) : LobbyActionIntent
}

/**
 * Host-created, detached, immutable write-before facts, confined to LOBBY. revision is a sample
 * ordinal, not a backend version promise. The full roster, controller, settings and rules must be
 * compared again atomically at the final engine write; a post-callback runtime read alone is not
 * sufficient. Catalogs, names, latency, client fingerprints and match state are intentionally absent.
 *
 * Callbacks are read-only, invoked once per selected provider in deterministic order, with a
 * cooperative elapsed-time budget checked after return. They are not forcibly interrupted or
 * sandboxed JVM code. Allow never overrides host authentication or official engine hard rules.
 */
class LobbyActionFacts(
    val room: RoomRef,
    val scope: MessageScope,
    val revision: Long,
    val configurationRevision: Long,
    val source: LobbyActionSource,
    val actor: LobbyActionActor,
    val request: LobbyActionIntent,
    roster: List<LobbyActionMember>,
    val controller: LobbyActionMemberRef?,
    val settings: LobbyActionSettings,
    val rules: LobbyActionRules,
) {
    val roster: List<LobbyActionMember> = Collections.unmodifiableList(ArrayList(roster))

    init {
        require(when (source) {
            LobbyActionSource.PLAYER -> actor is LobbyActionActor.Player
            LobbyActionSource.TRUSTED_HOST -> actor == LobbyActionActor.TrustedHost
            LobbyActionSource.PLUGIN -> actor is LobbyActionActor.Plugin
        }) { "Lobby action actor does not match its host-bound source" }
    }
}

/** Selected finite gates are conjunctive: every selected gate must Allow; any denial wins. */
fun interface LobbyActionGatePolicy { fun decide(facts: LobbyActionFacts): GateDecision }
