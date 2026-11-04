package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.*

class LobbyFactsProjectorTest {
    private val scope = MessageScope("room", "instance", 1, RoomPhase.LOBBY)
    private fun raw(players: List<PlayerView> = emptyList()) = MatchSnapshot(SessionId("room"), MatchGeneration(1), 10, players)
    private fun map(id: String) = tserver.game.LobbyMapOption(
        tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH, LobbyMapId(id)), "title-$id")
    private fun player(id: String, slot: Int, join: Long) = PlayerView(PlayerId(id), MatchGeneration(1), slot,
        true, true, join, ai = null, spectator = null, team = null)

    @Test fun unknownFactsAreNullNotDefaultsAndSupportHasCanonicalOrder() {
        val facts = LobbyFactsProjector.project(scope, raw(listOf(player("second", 1, 2), player("first", 0, 1))), null,
            linkedSetOf(LobbyOperationKind.REMOVE_AI, LobbyOperationKind.SET_TEAM, LobbyOperationKind.ADD_AI), 77)
        assertEquals(77L, facts.revision); assertEquals(10L, facts.sampledTick)
        assertEquals(listOf("first", "second"), facts.members.map { it.id })
        assertNull(facts.settings.map); assertNull(facts.settings.fixedTeams); assertNull(facts.settings.allowSpectators)
        assertNull(facts.settings.capacity); assertNull(facts.settings.teamsLocked); assertNull(facts.catalog)
        assertNull(facts.settings.revealedMap); assertNull(facts.settings.roomLocked); assertNull(facts.settings.unitCap)
        assertNull(facts.members.first().ai); assertNull(facts.members.first().spectator); assertNull(facts.members.first().team)
        assertEquals(listOf(LobbyOperation.SET_TEAM, LobbyOperation.ADD_AI, LobbyOperation.REMOVE_AI), facts.supportedOperations)
    }

    @Test fun extendedRulesProjectAndTranslateWithoutAliasingSlotCapacityOrTeamLock() {
        val observed = raw().copy(teamsLocked = false,
            lobbyRules = LobbyRulesObservation(false, true, 8, true, true, 500))
        val state = LobbyFactsProjector.project(scope, observed, null, setOf(LobbyOperationKind.UPDATE_SETTINGS), 1)
        assertEquals(true, state.settings.revealedMap); assertEquals(true, state.settings.roomLocked)
        assertEquals(false, state.settings.teamsLocked)
        assertEquals(500, state.settings.unitCap); assertEquals(8, state.settings.capacity)
        assertEquals(LobbySettingsPatch(sharedControl = true, revealedMap = false, roomLocked = false, unitCap = 1_000_000),
            LobbyFactsProjector.settingsPatch(LobbyChange.SettingsPatch(sharedControl = true,
                revealedMap = false, roomLocked = false, unitCap = 1_000_000)))
        assertEquals(LobbySettingsPatch(), LobbyFactsProjector.settingsPatch(LobbyChange.SettingsPatch()))
    }

    @Test fun missingOrInvalidOptionalCapLeavesTheRemainingPublicSnapshotAvailable() {
        for (cap in listOf(null, 0, -1, 1_000_001)) {
            val observed = raw().copy(lobbyRules = LobbyRulesObservation(false, true, 8, false, false, cap))
            val settings = LobbyFactsProjector.project(scope, observed, null, emptySet(), 1).settings
            assertNull(settings.unitCap); assertEquals(8, settings.capacity)
            assertEquals(false, settings.revealedMap); assertEquals(false, settings.roomLocked)
        }
        val old = LobbyFactsProjector.project(scope, raw().copy(lobbyRules = LobbyRulesObservation(false, true, 8)),
            null, emptySet(), 1)
        assertNull(old.settings.revealedMap); assertNull(old.settings.roomLocked); assertNull(old.settings.unitCap)
        assertEquals(false, old.settings.fixedTeams); assertEquals(true, old.settings.allowSpectators)
    }

    @Test fun finalGuardIncludesEveryOptionalRuleIncludingKnownToUnknownChanges() {
        val rules = LobbyRulesObservation(false, true, 8, false, false, 500)
        val original = raw().copy(lobbyRules = rules)
        val baseline = LobbyFactsProjector.precondition(scope, original)
        assertEquals(baseline, LobbyFactsProjector.precondition(scope, original.copy(lobbyRules = rules.copy())))
        for (changed in listOf(rules.copy(revealedMap = true), rules.copy(roomLocked = true), rules.copy(unitCap = 600),
            rules.copy(revealedMap = null), rules.copy(roomLocked = null), rules.copy(unitCap = null))) {
            assertNotEquals(baseline, LobbyFactsProjector.precondition(scope, original.copy(lobbyRules = changed)))
        }
    }

    @Test fun catalogueMustBeRealGenerationMatchingDetachedAndNotInventStartingUnits() {
        val maps = mutableListOf(map("z"), map("a"))
        val units = mutableListOf(StartingUnitsOption(StartingUnitsId("1"), "fabricated-default"))
        val catalogue = LobbyCatalog(MatchGeneration(1), maps, units)
        val state = LobbyFactsProjector.project(scope, raw(), catalogue, emptySet(), 1)
        maps.clear(); units.clear()
        val publicCatalog = requireNotNull(state.catalog)
        assertEquals(listOf("a", "z"), publicCatalog.maps.map { it.selection.id })
        assertNull(publicCatalog.startingUnits)
        assertThrows(UnsupportedOperationException::class.java) { (publicCatalog.maps as MutableList<*>).clear() }
        assertNull(LobbyFactsProjector.project(scope, raw(), catalogue.copy(generation = MatchGeneration(2)), emptySet(), 1).catalog)
        val available = catalogue.copy(startingUnits = listOf(StartingUnitsOption(StartingUnitsId("u"), "real")), startingUnitsAvailable = true)
        assertEquals("u", LobbyFactsProjector.project(scope, raw(), available, emptySet(), 1).catalog!!.startingUnits!!.single().id)
    }

    @Test fun oversizedOrDuplicateRosterAndDirectoryRejectRatherThanTruncate() {
        assertThrows(IllegalArgumentException::class.java) {
            LobbyFactsProjector.project(scope, raw(List(LobbyState.MAX_MEMBERS + 1) { player("p$it", it, it.toLong()) }), null, emptySet(), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LobbyFactsProjector.project(scope, raw(listOf(player("p", 0, 1), player("p", 1, 2))), null, emptySet(), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LobbyFactsProjector.project(scope, raw(listOf(player("p", 0, 1), player("q", 0, 2))), null, emptySet(), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LobbyFactsProjector.project(scope, raw(), LobbyCatalog(MatchGeneration(1), listOf(map("same"), map("same")), emptyList()), emptySet(), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LobbyFactsProjector.project(scope, raw(), LobbyCatalog(MatchGeneration(1), List(LobbyCatalogState.MAX_MAPS + 1) { map("m$it") }, emptyList()), emptySet(), 1)
        }
    }

    @Test fun nonLobbyAndCrossGenerationScopesCannotProjectAuthority() {
        assertThrows(IllegalArgumentException::class.java) {
            LobbyFactsProjector.project(scope.copy(phase = RoomPhase.IN_MATCH), raw(), null, emptySet(), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LobbyFactsProjector.project(scope.copy(generation = 2), raw(), null, emptySet(), 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LobbyFactsProjector.project(scope, raw(listOf(player("p", 0, 1).copy(generation = MatchGeneration(2)))), null, emptySet(), 1)
        }
    }

    @Test fun finalPreconditionFreezesOnlyWriteRelevantFactsAndHasStructuralEquality() {
        val players = mutableListOf(player("p", 0, 1))
        val original = raw(players)
        val expected = LobbyFactsProjector.precondition(scope, original)
        players.clear()
        assertEquals(1, expected.members.size)
        assertThrows(UnsupportedOperationException::class.java) { (expected.members as MutableList<*>).clear() }
        val same = LobbyFactsProjector.precondition(scope, raw(listOf(player("p", 0, 1).copy(name = "private", pingMillis = 123))))
        assertEquals(expected, same); assertEquals(expected.hashCode(), same.hashCode())
        assertNotEquals(expected, LobbyFactsProjector.precondition(scope, raw(listOf(player("p", 0, 2)))))
    }
}
