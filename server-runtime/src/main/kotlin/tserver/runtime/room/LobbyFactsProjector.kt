package tserver.runtime.room

import tserver.api.LobbyAiDifficulty
import tserver.api.LobbyCatalogState
import tserver.api.LobbyChange
import tserver.api.LobbyFogMode
import tserver.api.LobbyMapOptionState
import tserver.api.LobbyMapSelection
import tserver.api.LobbyMapType
import tserver.api.LobbyMemberState
import tserver.api.LobbyOperation
import tserver.api.LobbySettingsState
import tserver.api.LobbyStartingCredits
import tserver.api.LobbyStartingUnitsOption
import tserver.api.LobbyState
import tserver.api.MessageScope
import tserver.game.LobbyCatalog
import tserver.game.LobbyMemberPrecondition
import tserver.game.LobbyOperationKind
import tserver.game.LobbySettingsPatch
import tserver.game.LobbyTeam
import tserver.game.LobbyWritePrecondition
import tserver.game.MatchSnapshot
import tserver.game.StartingCredits

/** Pure, shared plugin/native projection. No backend calls, directory scans, mutable engine references or synthetic options. */
internal object LobbyFactsProjector {
    fun project(
        scope: MessageScope,
        raw: MatchSnapshot,
        catalog: LobbyCatalog?,
        support: Set<LobbyOperationKind>,
        revision: Long,
    ): LobbyState {
        require(scope.phase == tserver.api.RoomPhase.LOBBY && scope.sessionId == raw.sessionId.value && scope.generation == raw.generation.value)
        require(raw.players.size <= LobbyState.MAX_MEMBERS && raw.players.all { it.generation == raw.generation }) { "Invalid lobby roster" }
        require(catalog == null || catalog.maps.size <= LobbyCatalogState.MAX_MAPS && catalog.startingUnits.size <= LobbyCatalogState.MAX_STARTING_UNITS) { "Lobby catalogue exceeds bounds" }
        val settings = raw.lobbySettings
        val publicSettings = LobbySettingsState(
            map = settings?.map?.let { LobbyMapSelection(LobbyMapType.valueOf(it.type.name), it.id.value) },
            aiDifficulty = settings?.aiDifficulty?.let { LobbyAiDifficulty.valueOf(it.name) },
            startingUnits = settings?.startingUnits?.value,
            fog = settings?.fog?.let { LobbyFogMode.valueOf(it.name) },
            startingCredits = settings?.startingCredits?.let {
                when (it) {
                    StartingCredits.Default -> LobbyStartingCredits.Default
                    is StartingCredits.Preset -> LobbyStartingCredits.Preset(it.index)
                }
            },
            incomeMultiplier = settings?.incomeMultiplier,
            noNukes = settings?.noNukes,
            sharedControl = settings?.sharedControl,
            teamsLocked = raw.teamsLocked,
            fixedTeams = raw.lobbyRules?.fixedTeams,
            allowSpectators = raw.lobbyRules?.allowSpectators,
            capacity = raw.lobbyRules?.capacity,
            revealedMap = raw.lobbyRules?.revealedMap,
            roomLocked = raw.lobbyRules?.roomLocked,
            unitCap = raw.lobbyRules?.unitCap?.takeIf { it in 1..1_000_000 },
        )
        val members = raw.players.map {
            LobbyMemberState(it.id.value, it.joinSequence, it.slot, it.connected, it.remoteHuman,
                it.ai, it.spectator, (it.team as? LobbyTeam.Fixed)?.index)
        }.sortedWith(compareBy({ it.joinSequence }, { it.slot }, { it.id }))
        val publicCatalog = catalog?.takeIf { it.generation == raw.generation }?.let {
            LobbyCatalogState(
                it.maps.map { option -> LobbyMapOptionState(LobbyMapSelection(
                    LobbyMapType.valueOf(option.selection.type.name), option.selection.id.value), option.title) },
                it.startingUnits.takeIf { _ -> it.startingUnitsAvailable }?.map { option ->
                    LobbyStartingUnitsOption(option.id.value, option.title)
                },
                LobbyMapType.entries.filter { type -> tserver.game.LobbyMapType.valueOf(type.name) in it.disabledMapTypes },
            )
        }
        return LobbyState(scope, revision, raw.tick, members, publicSettings, publicCatalog,
            LobbyOperation.entries.filter { LobbyOperationKind.valueOf(it.name) in support })
    }

    /** The same facts that are visible to a write gate, carried to the final backend lock. */
    fun precondition(scope: MessageScope, raw: MatchSnapshot): LobbyWritePrecondition = LobbyWritePrecondition(
        raw.sessionId, scope.instanceId, raw.generation, raw.controller,
        raw.players.map { LobbyMemberPrecondition(it.id, it.generation, it.joinSequence, it.slot, it.connected,
            it.remoteHuman, it.ai, it.spectator, it.team) }
            .sortedWith(compareBy({ it.player.value }, { it.joinSequence }, { it.slot })),
        raw.lobbySettings, raw.teamsLocked, raw.lobbyRules,
    )

    fun settingsPatch(change: LobbyChange.SettingsPatch): LobbySettingsPatch = LobbySettingsPatch(
        map = change.map?.let { tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.valueOf(it.type.name),
            tserver.game.LobbyMapId(it.id)) },
        aiDifficulty = change.aiDifficulty?.let { tserver.game.AiDifficulty.valueOf(it.name) },
        startingUnits = change.startingUnits?.let { tserver.game.StartingUnitsId(it) },
        fog = change.fog?.let { tserver.game.FogMode.valueOf(it.name) },
        startingCredits = change.startingCredits?.let {
            when (it) {
                LobbyStartingCredits.Default -> StartingCredits.Default
                is LobbyStartingCredits.Preset -> StartingCredits.Preset(it.index)
            }
        },
        incomeMultiplier = change.incomeMultiplier, noNukes = change.noNukes,
        sharedControl = change.sharedControl, teamsLocked = change.teamsLocked,
        fixedTeams = change.fixedTeams, allowSpectators = change.allowSpectators,
        revealedMap = change.revealedMap, roomLocked = change.roomLocked, unitCap = change.unitCap,
    )
}
