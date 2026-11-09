package tserver.runtime.room

import tserver.api.policy.*
import tserver.api.MessageScope
import tserver.game.*
import tserver.room.RoomRef

/** Detached action/fact projection; never samples a session, grants authority or advances a revision. */
internal object LobbyActionProjection {
    data class PreparedFacts(
        val source: LobbyActionSource,
        val actor: LobbyActionActor,
        val members: List<LobbyActionMember>,
        val controller: LobbyActionMemberRef?,
        val settings: LobbySettings,
        val rules: LobbyRulesObservation,
        val teamsLocked: Boolean,
        val fixedTeams: Boolean,
        val allowSpectators: Boolean,
        val capacity: Int,
    ) {
        fun facts(room: RoomRef, scope: MessageScope, revision: Long, configurationRevision: Long,
                  intent: LobbyActionIntent): LobbyActionFacts = LobbyActionFacts(room, scope, revision,
            configurationRevision, source, actor, intent, members, controller,
            LobbyActionSettings(settings.map.publicMap(), tserver.api.LobbyAiDifficulty.valueOf(settings.aiDifficulty.name),
                settings.startingUnits.value, tserver.api.LobbyFogMode.valueOf(settings.fog.name),
                settings.startingCredits.publicCredits(), settings.incomeMultiplier, settings.noNukes, settings.sharedControl),
            LobbyActionRules(teamsLocked, fixedTeams, allowSpectators, capacity,
                rules.revealedMap, rules.roomLocked, rules.unitCap))
    }

    fun prepare(expected: LobbyWritePrecondition, source: LobbyActionSource, actor: RoomActor,
                owner: String?): PreparedFacts? {
        val settings = expected.settings ?: return null
        if (settings.map.id.value.isBlank() || settings.startingUnits.value.isBlank() ||
            !settings.incomeMultiplier.isFinite() || settings.incomeMultiplier <= 0 ||
            (settings.startingCredits as? StartingCredits.Preset)?.index?.let { it !in 0..8 } == true) return null
        val rules = expected.rules ?: return null
        val teamsLocked = expected.teamsLocked ?: return null
        val fixedTeams = rules.fixedTeams ?: return null
        val allowSpectators = rules.allowSpectators ?: return null
        val capacity = rules.capacity?.takeIf { it > 0 } ?: return null
        val members = expected.members.map { p -> LobbyActionMember(p.publicRef(), p.generation.value, p.connected,
            p.remoteHuman, p.ai, p.spectator, p.team?.publicTeam()) }
        val boundActor = when (source) {
            LobbyActionSource.PLAYER -> {
                val id = (actor as? RoomActor.Player)?.id ?: return null
                val p = expected.members.singleOrNull { it.player == id && it.connected && it.remoteHuman && it.ai != true }
                    ?: return null
                LobbyActionActor.Player(p.publicRef())
            }
            LobbyActionSource.TRUSTED_HOST -> LobbyActionActor.TrustedHost
            LobbyActionSource.PLUGIN -> LobbyActionActor.Plugin(owner)
        }
        val controller = expected.controller?.let { id -> expected.members.singleOrNull { it.player == id }?.publicRef() ?: return null }
        return PreparedFacts(source, boundActor, members, controller, settings, rules,
            teamsLocked, fixedTeams, allowSpectators, capacity)
    }

    fun LobbyMemberPrecondition.publicRef() = LobbyActionMemberRef(player.value, joinSequence, slot)
    private fun LobbyMemberReference.publicRef() = LobbyActionMemberRef(player.value, joinSequence, slot)
    private fun LobbyTeam.publicTeam(): LobbyActionTeam = when (this) {
        LobbyTeam.Auto -> LobbyActionTeam.Auto
        is LobbyTeam.Fixed -> LobbyActionTeam.Fixed(index)
    }
    private fun tserver.game.LobbyMapSelection.publicMap() = tserver.api.LobbyMapSelection(tserver.api.LobbyMapType.valueOf(type.name), id.value)
    private fun StartingCredits.publicCredits(): tserver.api.LobbyStartingCredits = when (this) {
        StartingCredits.Default -> tserver.api.LobbyStartingCredits.Default
        is StartingCredits.Preset -> tserver.api.LobbyStartingCredits.Preset(index)
    }

    fun intent(action: LobbyAction, expected: LobbyWritePrecondition): LobbyActionIntent {
        fun ref(player: PlayerId) = expected.members.single { it.player == player && it.connected }.publicRef()
        return when (action) {
            LobbyAction.AddAi -> LobbyActionIntent.AddAi
            is LobbyAction.RemovePlayer -> LobbyActionIntent.RemovePlayer(ref(action.player))
            is LobbyAction.RemoveAi -> LobbyActionIntent.RemoveAi(action.target.publicRef())
            is LobbyAction.SwapPlayers -> LobbyActionIntent.SwapPlayers(action.first.publicRef(), action.second.publicRef())
            is LobbyAction.SetTeam -> LobbyActionIntent.SetTeam(ref(action.player), action.team.publicTeam(),
                action.expectedSlot, action.expectedJoinSequence, action.selfService)
            is LobbyAction.MovePlayer -> {
                val position = when (val p = action.position) {
                    LobbyPosition.Spectator -> LobbyActionPosition.Spectator
                    is LobbyPosition.Slot -> LobbyActionPosition.Slot(p.index)
                }
                val occupant = (action.position as? LobbyPosition.Slot)?.let { destination ->
                    expected.members.singleOrNull { it.connected && it.slot == destination.index && it.player != action.player }?.publicRef()
                }
                LobbyActionIntent.MovePlayer(ref(action.player), position, action.team?.publicTeam(), action.allowSwap,
                    occupant, action.expectedSlot, action.expectedJoinSequence, action.selfService)
            }
            is LobbyAction.UpdateSettings -> with(action.patch) { LobbyActionIntent.UpdateSettings(LobbyActionSettingsPatch(
                map?.publicMap(), aiDifficulty?.let { tserver.api.LobbyAiDifficulty.valueOf(it.name) }, startingUnits?.value,
                fog?.let { tserver.api.LobbyFogMode.valueOf(it.name) }, startingCredits?.publicCredits(), incomeMultiplier,
                noNukes, sharedControl, teamsLocked, fixedTeams, allowSpectators, revealedMap, roomLocked, unitCap)) }
        }
    }

}
