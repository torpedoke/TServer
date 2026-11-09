package tserver.runtime.room

import tserver.api.LobbyChange
import tserver.api.LobbyMemberRef
import tserver.api.MessageScope
import tserver.game.LobbyAction
import tserver.game.LobbyMemberPrecondition
import tserver.game.LobbyMemberReference
import tserver.game.LobbyPosition
import tserver.game.LobbySettings
import tserver.game.LobbySettingsPatch
import tserver.game.LobbyTeam
import tserver.game.MatchSnapshot
import tserver.game.PlayerId
import tserver.game.PlayerKickRequest
import tserver.game.PlayerView
import tserver.game.RoomActor
import tserver.game.StartingCredits

/**
 * Pure value rules for a lobby plan: prediction, detached action resolution, preconditions and
 * observed-effect comparison. Predictions are never backend evidence or a new authoritative roster.
 *
 * The coordinator still owns admission, frozen input cuts, leases, FIFO, budgets, live sampling,
 * final guarded submission and receipts. No engine, session, callback or operation history is held here.
 * Simulation and resolution consume changes already validated by that owner.
 */
internal object LobbyPlanModel {
    /** A detached description only; deciding when to execute it belongs to the coordinator. */
    data class Execution(val action: LobbyAction?, val kick: PlayerKickRequest?)

    fun member(raw: MatchSnapshot, ref: LobbyMemberRef): PlayerView? = raw.players.singleOrNull {
        it.id.value == ref.id && it.joinSequence == ref.joinSequence && it.generation == raw.generation
    }

    fun simulate(raw: MatchSnapshot, change: LobbyChange): MatchSnapshot = when (change) {
        is LobbyChange.SetTeam -> raw.copy(players = raw.players.map {
            if (it.id.value == change.member.id) it.copy(team = LobbyTeam.Fixed(change.team)) else it
        })
        is LobbyChange.Move -> raw.copy(players = raw.players.map {
            val slot = change.slot
            if (it.id.value != change.member.id) it else it.copy(slot = slot ?: it.slot,
                spectator = slot == null,
                team = when {
                    slot == null -> null
                    raw.lobbyRules?.fixedTeams == true -> LobbyTeam.Fixed(slot % 2)
                    change.team != null -> LobbyTeam.Fixed(requireNotNull(change.team))
                    it.spectator == true -> LobbyTeam.Fixed(slot % 2)
                    else -> it.team
                })
        })
        is LobbyChange.SettingsPatch -> patched(raw, LobbyFactsProjector.settingsPatch(change))
        is LobbyChange.RemoveAi -> raw.copy(players = raw.players.filterNot { it.id.value == change.member.id })
        is LobbyChange.KickPlayer -> raw.copy(players = raw.players.filterNot { it.id.value == change.member.id })
        is LobbyChange.SwapPlayers -> {
            val first = requireNotNull(member(raw, change.first)); val second = requireNotNull(member(raw, change.second))
            raw.copy(players = raw.players.map {
                when (it.id) { first.id -> it.copy(slot = second.slot); second.id -> it.copy(slot = first.slot); else -> it }
            })
        }
        LobbyChange.AddAi -> raw
    }

    fun resolve(change: LobbyChange, raw: MatchSnapshot, scope: MessageScope?): Execution? {
        fun ref(value: LobbyMemberRef): LobbyMemberReference? = member(raw, value)?.let {
            LobbyMemberReference(it.id, it.joinSequence, it.slot)
        }
        return when (change) {
            is LobbyChange.SetTeam -> ref(change.member)?.let { Execution(LobbyAction.SetTeam(it.player,
                LobbyTeam.Fixed(change.team), it.slot, it.joinSequence), null) }
            is LobbyChange.Move -> ref(change.member)?.let { Execution(LobbyAction.MovePlayer(it.player,
                change.slot?.let { LobbyPosition.Slot(it) } ?: LobbyPosition.Spectator,
                change.team?.let(LobbyTeam::Fixed), it.slot, allowSwap = false, expectedJoinSequence = it.joinSequence), null) }
            is LobbyChange.SettingsPatch -> Execution(LobbyAction.UpdateSettings(LobbyFactsProjector.settingsPatch(change)), null)
            LobbyChange.AddAi -> Execution(LobbyAction.AddAi, null)
            is LobbyChange.RemoveAi -> ref(change.member)?.let { Execution(LobbyAction.RemoveAi(it), null) }
            is LobbyChange.KickPlayer -> if (scope == null) null else ref(change.member)?.let { Execution(null,
                PlayerKickRequest(RoomActor.Server, raw.sessionId, raw.generation, it.player, change.reason)) }
            is LobbyChange.SwapPlayers -> {
                val first = ref(change.first) ?: return null; val second = ref(change.second) ?: return null
                Execution(LobbyAction.SwapPlayers(first, second), null)
            }
        }
    }

    fun compatibleFixedTeam(raw: MatchSnapshot, action: LobbyAction.MovePlayer): Boolean {
        val destination = action.position as? LobbyPosition.Slot ?: return true
        return raw.lobbyRules?.fixedTeams != true || action.team == null || action.team == LobbyTeam.Fixed(destination.index % 2)
    }

    fun preconditionsHold(raw: MatchSnapshot, execution: Execution): Boolean {
        fun matches(id: PlayerId, slot: Int?, join: Long?): Boolean = raw.players.singleOrNull {
            it.id == id && it.generation == raw.generation && it.connected &&
                (slot == null || it.slot == slot) && (join == null || it.joinSequence == join)
        } != null
        return when (val action = execution.action) {
            is LobbyAction.SetTeam -> matches(action.player, action.expectedSlot, action.expectedJoinSequence) && raw.lobbyRules?.fixedTeams != true
            is LobbyAction.MovePlayer -> matches(action.player, action.expectedSlot, action.expectedJoinSequence) && compatibleFixedTeam(raw, action) &&
                ((action.position as? LobbyPosition.Slot)?.let { dest -> raw.players.none { it.id != action.player && it.slot == dest.index } } ?: true)
            is LobbyAction.RemoveAi -> raw.players.singleOrNull {
                it.id == action.target.player && it.slot == action.target.slot && it.joinSequence == action.target.joinSequence &&
                    it.ai == true && !it.remoteHuman && it.generation == raw.generation
            } != null
            is LobbyAction.SwapPlayers -> matches(action.first.player, action.first.slot, action.first.joinSequence) &&
                matches(action.second.player, action.second.slot, action.second.joinSequence)
            is LobbyAction.RemovePlayer -> false
            else -> execution.kick?.let { kick -> raw.players.singleOrNull {
                it.id == kick.target && it.connected && it.remoteHuman && it.ai == false
            } != null } ?: true
        }
    }

    fun confirmed(before: MatchSnapshot, after: MatchSnapshot, execution: Execution): Boolean {
        if (before.sessionId != after.sessionId || before.generation != after.generation) return false
        execution.kick?.let { return removed(before, after, it.target, false) }
        return when (val action = execution.action) {
            is LobbyAction.SetTeam -> sameFacts(before.copy(players = before.players.map {
                if (it.id == action.player) it.copy(team = action.team) else it
            }), after)
            is LobbyAction.MovePlayer -> {
                val original = before.players.singleOrNull { it.id == action.player } ?: return false
                val moved = after.players.singleOrNull { it.id == action.player && it.joinSequence == original.joinSequence } ?: return false
                val destination = action.position as? LobbyPosition.Slot
                val locationMatches = if (destination == null) moved.spectator == true
                    else moved.slot == destination.index && moved.spectator == false
                val teamMatches = destination == null || action.team == null || moved.team == action.team
                locationMatches && teamMatches && sameFacts(before.copy(players = before.players.map {
                    if (it.id == action.player) it.copy(slot = moved.slot, team = moved.team, spectator = moved.spectator) else it
                }), after)
            }
            is LobbyAction.UpdateSettings -> sameFacts(patched(before, action.patch), after)
            LobbyAction.AddAi -> {
                val added = after.players.filter { next -> before.players.none { it.id == next.id && it.joinSequence == next.joinSequence } }
                val ai = added.singleOrNull() ?: return false
                val capacity = before.lobbyRules?.capacity ?: return false
                ai.ai == true && !ai.remoteHuman && ai.connected && ai.spectator == false &&
                    ai.generation == before.generation && ai.slot in 0 until capacity &&
                    before.players.none { it.id == ai.id || it.slot == ai.slot } &&
                    sameFacts(before.copy(players = before.players + ai), after)
            }
            is LobbyAction.RemoveAi -> removed(before, after, action.target.player, true)
            is LobbyAction.SwapPlayers -> sameFacts(before.copy(players = before.players.map {
                when (it.id) { action.first.player -> it.copy(slot = action.second.slot)
                    action.second.player -> it.copy(slot = action.first.slot); else -> it }
            }), after)
            else -> false
        }
    }

    private fun removed(before: MatchSnapshot, after: MatchSnapshot, id: PlayerId, ai: Boolean): Boolean {
        val target = before.players.singleOrNull { it.id == id } ?: return false
        if (target.ai != ai) return false
        if (ai) return after.players.none { it.id == id } &&
            sameFacts(before.copy(players = before.players.filterNot { it.id == id }), after)
        val remaining = after.players.singleOrNull { it.id == id }
        return if (remaining == null) sameFacts(before.copy(players = before.players.filterNot { it.id == id }), after)
        else !remaining.connected && remaining.joinSequence == target.joinSequence &&
            sameFacts(before.copy(players = before.players.map {
                // Official observations make remoteHuman false while this same connection is disconnecting.
                // Only this connection-state-derived flag may change; slot/join/type/team and all other facts remain guarded.
                if (it.id == id) it.copy(connected = false, remoteHuman = remaining.remoteHuman) else it
            }), after)
    }

    fun affected(before: MatchSnapshot, after: MatchSnapshot, execution: Execution): List<LobbyMemberRef> {
        fun public(player: PlayerView) = LobbyMemberRef(player.id.value, player.joinSequence, player.slot)
        return when (val action = execution.action) {
            LobbyAction.AddAi -> after.players.filter { next -> before.players.none { it.id == next.id && it.joinSequence == next.joinSequence } }.map(::public)
            is LobbyAction.SetTeam -> after.players.filter { it.id == action.player }.map(::public)
            is LobbyAction.MovePlayer -> after.players.filter { it.id == action.player }.map(::public)
            is LobbyAction.SwapPlayers -> listOfNotNull(after.players.singleOrNull { it.id == action.first.player },
                after.players.singleOrNull { it.id == action.second.player }).map(::public)
            is LobbyAction.RemoveAi -> before.players.filter { it.id == action.target.player }.map(::public)
            else -> execution.kick?.let { kick -> before.players.filter { it.id == kick.target }.map(::public) } ?: emptyList()
        }
    }

    private fun patched(before: MatchSnapshot, patch: LobbySettingsPatch): MatchSnapshot {
        val settings = before.lobbySettings?.let { old -> old.copy(
            map = patch.map ?: old.map, aiDifficulty = patch.aiDifficulty ?: old.aiDifficulty,
            startingUnits = patch.startingUnits ?: old.startingUnits, fog = patch.fog ?: old.fog,
            startingCredits = when (patch.startingCredits) {
                StartingCredits.Default -> StartingCredits.Preset(0)
                else -> patch.startingCredits ?: old.startingCredits
            },
            incomeMultiplier = patch.incomeMultiplier ?: old.incomeMultiplier,
            noNukes = patch.noNukes ?: old.noNukes, sharedControl = patch.sharedControl ?: old.sharedControl,
        ) }
        val rules = before.lobbyRules?.let { old -> old.copy(fixedTeams = patch.fixedTeams ?: old.fixedTeams,
            allowSpectators = patch.allowSpectators ?: old.allowSpectators,
            revealedMap = patch.revealedMap ?: old.revealedMap, roomLocked = patch.roomLocked ?: old.roomLocked,
            unitCap = patch.unitCap ?: old.unitCap) }
        return before.copy(lobbySettings = settings, teamsLocked = patch.teamsLocked ?: before.teamsLocked, lobbyRules = rules)
    }

    fun sameFacts(a: MatchSnapshot, b: MatchSnapshot): Boolean = a.sessionId == b.sessionId && a.generation == b.generation &&
        a.controller == b.controller && normalizedSettings(a.lobbySettings) == normalizedSettings(b.lobbySettings) &&
        a.teamsLocked == b.teamsLocked && a.lobbyRules == b.lobbyRules && a.startAttempt == b.startAttempt && members(a) == members(b)
    private fun normalizedSettings(settings: LobbySettings?) = settings?.let {
        if (it.startingCredits == StartingCredits.Default) it.copy(startingCredits = StartingCredits.Preset(0)) else it
    }
    fun members(snapshot: MatchSnapshot) = snapshot.players.map {
        LobbyMemberPrecondition(it.id, it.generation, it.joinSequence, it.slot, it.connected, it.remoteHuman, it.ai, it.spectator, it.team)
    }.sortedWith(compareBy({ it.player.value }, { it.joinSequence }, { it.slot }))
}
