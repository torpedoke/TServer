package tserver.api

/** API 11. A connection/member incarnation, never just a reusable slot or display name. */
data class LobbyMemberRef(val id: String, val joinSequence: Long, val slot: Int)

data class LobbyMemberState(
    val id: String,
    val joinSequence: Long,
    val slot: Int,
    val connected: Boolean,
    val remoteHuman: Boolean,
    val ai: Boolean?,
    val spectator: Boolean?,
    val team: Int?,
) {
    val ref: LobbyMemberRef get() = LobbyMemberRef(id, joinSequence, slot)
}

/** Null means unknown/unobserved, never a fabricated default. */
data class LobbySettingsState(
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
    val capacity: Int? = null,
    val revealedMap: Boolean? = null,
    /** Room admission lock, independent of teamsLocked. */
    val roomLocked: Boolean? = null,
    /** Actual per-team unit limit, not the member/slot capacity; null means unobserved. */
    val unitCap: Int? = null,
)

data class LobbyMapOptionState(val selection: LobbyMapSelection, val title: String)
data class LobbyStartingUnitsOption(val id: String, val title: String)

/** Only a real, generation-matching cached catalogue is available. Null units means no reliable directory. */
class LobbyCatalogState(
    maps: List<LobbyMapOptionState>,
    startingUnits: List<LobbyStartingUnitsOption>? = null,
    disabledMapTypes: List<LobbyMapType> = emptyList(),
) {
    init {
        require(maps.size <= MAX_MAPS && (startingUnits?.size ?: 0) <= MAX_STARTING_UNITS) { "Lobby catalogue exceeds bounds" }
        require(maps.map { it.selection }.toSet().size == maps.size) { "Duplicate map selection" }
        require(startingUnits == null || startingUnits.map { it.id }.toSet().size == startingUnits.size) { "Duplicate starting units ID" }
        require(maps.all { it.selection.id.length in 1..1024 && it.title.length <= 512 })
        require(startingUnits == null || startingUnits.all { it.id.length in 1..256 && it.title.length <= 512 })
        require(disabledMapTypes.size <= LobbyMapType.entries.size && disabledMapTypes.distinct().size == disabledMapTypes.size)
    }
    val maps: List<LobbyMapOptionState> = immutableLobbyList(maps.sortedWith(compareBy({ it.selection.type.ordinal }, { it.selection.id })))
    val startingUnits: List<LobbyStartingUnitsOption>? = startingUnits?.sortedBy { it.id }?.let(::immutableLobbyList)
    val disabledMapTypes: List<LobbyMapType> = immutableLobbyList(disabledMapTypes.sortedBy { it.ordinal })
    companion object { const val MAX_MAPS: Int = 4096; const val MAX_STARTING_UNITS: Int = 256 }
}

/** Order is stable. Support is an actual backend promise, not inferred from a DTO's existence. */
enum class LobbyOperation {
    SET_TEAM, MOVE_PLAYER, UPDATE_SETTINGS, SET_TEAMS_LOCKED, SET_FIXED_TEAMS,
    SET_ALLOW_SPECTATORS, ADD_AI, REMOVE_AI, KICK_PLAYER, SWAP_PLAYERS,
}

class LobbyState(
    val scope: MessageScope,
    val revision: Long,
    val sampledTick: Long?,
    members: List<LobbyMemberState>,
    val settings: LobbySettingsState,
    val catalog: LobbyCatalogState?,
    supportedOperations: List<LobbyOperation>,
) {
    init {
        require(members.size <= MAX_MEMBERS && members.map { it.id }.toSet().size == members.size) { "Invalid lobby roster" }
        require(members.all { it.id.length in 1..256 && it.joinSequence >= 0 && it.slot >= 0 })
        require(members.map { it.slot }.distinct().size == members.size) { "Duplicate lobby slot" }
        require(supportedOperations.size <= LobbyOperation.entries.size && supportedOperations.distinct().size == supportedOperations.size)
    }
    val members: List<LobbyMemberState> = immutableLobbyList(members.sortedWith(compareBy({ it.joinSequence }, { it.slot }, { it.id })))
    val supportedOperations: List<LobbyOperation> = immutableLobbyList(supportedOperations.sortedBy { it.ordinal })
    companion object { const val MAX_MEMBERS: Int = 512 }
}

sealed interface LobbyStateResult {
    data class Available(val state: LobbyState) : LobbyStateResult
    data class Rejected(val reason: LobbyPlanCode) : LobbyStateResult
}

/** All refs name members of the submitted snapshot. Confirmed steps may advance their slots within this plan only. */
sealed interface LobbyChange {
    data class SetTeam(val member: LobbyMemberRef, val team: Int) : LobbyChange
    /** No implicit swap. slot=null requests spectator; team=null preserves backend rules. */
    data class Move(val member: LobbyMemberRef, val slot: Int? = null, val team: Int? = null) : LobbyChange
    /** Null means unchanged. Team locks/fixed teams and ordinary settings have separate owners. */
    data class SettingsPatch(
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
        /** Valid range 1..1_000_000. Uses the ordinary settings writer. */
        val unitCap: Int? = null,
    ) : LobbyChange
    data object AddAi : LobbyChange
    /** Must still be an AI. Never falls back to kicking a human. */
    data class RemoveAi(val member: LobbyMemberRef) : LobbyChange
    /** Nonblank, at most 256 UTF-16 characters, with no ISO control characters. */
    data class KickPlayer(val member: LobbyMemberRef, val reason: String = "管理员将你移出了房间。") : LobbyChange
    data class SwapPlayers(val first: LobbyMemberRef, val second: LobbyMemberRef) : LobbyChange
}

/** Bounded, detached request. Not an atomic transaction; confirmed effects are never rolled back. */
class LobbyPlan(val expectedRevision: Long, changes: List<LobbyChange>) {
    init { require(changes.size in 1..MAX_CHANGES) { "A lobby plan requires 1..$MAX_CHANGES changes" } }
    val changes: List<LobbyChange> = immutableLobbyList(changes)
    override fun equals(other: Any?): Boolean = other is LobbyPlan && expectedRevision == other.expectedRevision && changes == other.changes
    override fun hashCode(): Int = 31 * expectedRevision.hashCode() + changes.hashCode()
    companion object { const val MAX_CHANGES: Int = 32 }
}

/** Opaque, session-local receipt identity. No durability across process restart is promised. */
data class LobbyOperationId(val value: String)

enum class LobbyPlanCode {
    UNSUPPORTED, STALE, WRONG_PHASE, NOT_ALLOWED, INVALID_ARGUMENT, CONFLICT,
    FACTS_UNAVAILABLE, QUEUE_FULL, HISTORY_FULL, KEY_CAPACITY, SCOPE_UNCERTAIN,
    NOT_FOUND, OWNER_CLOSED, ALREADY_COMPLETE,
}

sealed interface LobbyPlanSubmission {
    data class Accepted(val id: LobbyOperationId, val duplicate: Boolean = false) : LobbyPlanSubmission
    data class Rejected(val reason: LobbyPlanCode, val changeIndex: Int? = null) : LobbyPlanSubmission
}

enum class LobbyPlanStatus { PENDING, RUNNING, CONFIRMED, REJECTED, PARTIAL, UNKNOWN, CANCELLED }
enum class LobbyChangeStatus { PENDING, RUNNING, CONFIRMED, REJECTED, UNKNOWN, CANCELLED }

class LobbyChangeResult(
    val index: Int,
    val status: LobbyChangeStatus,
    val code: String,
    affectedMembers: List<LobbyMemberRef> = emptyList(),
) {
    val affectedMembers: List<LobbyMemberRef> = immutableLobbyList(affectedMembers)
}

/** Immutable point-in-time query; polling does not drain or acknowledge results. */
class LobbyPlanResult(
    val id: LobbyOperationId,
    val scope: MessageScope,
    val expectedRevision: Long,
    val status: LobbyPlanStatus,
    changes: List<LobbyChangeResult>,
) {
    val changes: List<LobbyChangeResult> = immutableLobbyList(changes)
}

sealed interface LobbyPlanLookup {
    data class Available(val operation: LobbyPlanResult) : LobbyPlanLookup
    data class Rejected(val reason: LobbyPlanCode) : LobbyPlanLookup
}

sealed interface LobbyCancelResult {
    /** Only PENDING steps were cancelled. Already executed effects are not undone. */
    data class Cancelled(val operation: LobbyPlanResult) : LobbyCancelResult
    data class Rejected(val reason: LobbyPlanCode) : LobbyCancelResult
}

private fun <T> immutableLobbyList(values: List<T>): List<T> = java.util.Collections.unmodifiableList(ArrayList(values))
