package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

/** Exercises the real plan queue, projection, owner domains and confirmation barrier; no parser-only shortcuts. */
class LobbyRulesCoordinatorTest {
    private class Fixture(selection: RoomWriteSelection = RoomWriteSelection(settings = "settings", teams = "teams")) {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("human"), generation, 0, true, true, 1,
                team = LobbyTeam.Fixed(0), ai = false, spectator = false))
        }
        var lock: Boolean? = false
        var rules: LobbyRulesObservation? = LobbyRulesObservation(false, true, 8, false, false, 500)
        var settings = LobbySettings(tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH, LobbyMapId("map")),
            AiDifficulty.NORMAL, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Preset(0), 1f, false, false)
        var support = LobbyOperationKind.entries.toSet()
        var startAttempt: MatchStartAttempt? = null
        var tick = 0L
        var beforeGuard: (() -> Unit)? = null
        var afterWrite: (() -> Unit)? = null
        var applyEffect = true
        val actions = mutableListOf<LobbyAction>()
        val callbackErrors = mutableListOf<Throwable>()
        fun raw() = game.snapshot().copy(tick = tick, lobbySettings = settings, teamsLocked = lock,
            lobbyRules = rules, startAttempt = startAttempt)
        fun scope() = MessageScope("fake", game.messageInstanceId, game.generation.value, RoomPhase.LOBBY)
        val session = GameSession(game.ports().copy(
            lifecycle = object : HostLifecycle by game {
                override fun report() = game.report().copy(startAttempt = startAttempt)
            },
            observation = object : MatchObservation by game {
                override fun snapshot() = raw()
            },
            room = object : RoomControl by game {
                override fun lobbyOperationSupport() = support
                override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult {
                    beforeGuard?.invoke()
                    if (expected != LobbyFactsProjector.precondition(scope(), raw())) return OperationResult.Rejected(
                        RejectReason.INVALID_STATE, OperationRejectionDetail(OperationFailureCode.STALE_FACTS,
                            "rules-test-final-guard", mapOf(EXECUTION_NOT_STARTED to "true")))
                    actions += request.action
                    if (applyEffect) when (val action = request.action) {
                        is LobbyAction.UpdateSettings -> {
                            val p = action.patch
                            settings = settings.copy(map = p.map ?: settings.map,
                                aiDifficulty = p.aiDifficulty ?: settings.aiDifficulty,
                                startingUnits = p.startingUnits ?: settings.startingUnits, fog = p.fog ?: settings.fog,
                                startingCredits = p.startingCredits ?: settings.startingCredits,
                                incomeMultiplier = p.incomeMultiplier ?: settings.incomeMultiplier,
                                noNukes = p.noNukes ?: settings.noNukes, sharedControl = p.sharedControl ?: settings.sharedControl)
                            lock = p.teamsLocked ?: lock
                            rules = rules?.let { old -> old.copy(fixedTeams = p.fixedTeams ?: old.fixedTeams,
                                allowSpectators = p.allowSpectators ?: old.allowSpectators,
                                revealedMap = p.revealedMap ?: old.revealedMap, roomLocked = p.roomLocked ?: old.roomLocked,
                                unitCap = p.unitCap ?: old.unitCap) }
                        }
                        is LobbyAction.SetTeam -> game.players = game.players.map {
                            if (it.id == action.player) it.copy(team = action.team) else it
                        }
                        else -> error("Unexpected rule-test action: $action")
                    }
                    afterWrite?.invoke()
                    return OperationResult.Accepted
                }
            }))
        val coordinator get() = session.automationCoordinator
        init { coordinator.configure(selection) }
        val lease = coordinator.lease("settings") { true }
        fun begin(owner: RoomAutomationCoordinator.Lease = lease): LobbyState {
            coordinator.begin(raw())
            return (coordinator.snapshot(owner, scope()) as LobbyStateResult.Available).state
        }
        fun submit(facts: LobbyState, changes: List<LobbyChange>, key: String = "rules",
                   owner: RoomAutomationCoordinator.Lease = lease) =
            coordinator.submitPlan(owner, scope(), key, LobbyPlan(facts.revision, changes)) { true }
        fun finish() {
            try { coordinator.executeLobby(); coordinator.executeLifecycle() }
            finally { if (!coordinator.idle) coordinator.abort() }
        }
        fun result(id: LobbyOperationId, owner: RoomAutomationCoordinator.Lease = lease) =
            (coordinator.operation(owner, id) as LobbyPlanLookup.Available).operation
        fun adapter(owner: String = "settings") = PluginRoomAutomationAdapter(owner, session) { true }
        fun changes(adapter: PluginRoomAutomationAdapter, callback: (AutomationSnapshot) -> Unit) {
            adapter.subscribeChanges {
                try { callback(it) } catch (error: Throwable) { callbackErrors += error; throw error }
            }
        }
        fun observe(vararg adapters: PluginRoomAutomationAdapter) {
            val captured = adapters.mapNotNull { adapter -> adapter.captureObserver()?.let { adapter to it } }
            val snapshot = raw()
            coordinator.begin(snapshot)
            try {
                captured.forEach { (adapter, revision) -> adapter.observeCaptured(snapshot, null, revision) }
                coordinator.executeLobby(); coordinator.executeLifecycle()
            } finally { if (!coordinator.idle) coordinator.abort() }
            callbackErrors.firstOrNull()?.let { throw AssertionError("Rules observer callback failed", it) }
        }
    }

    private fun accepted(submission: LobbyPlanSubmission) = (submission as LobbyPlanSubmission.Accepted).id
    private fun rejected(submission: LobbyPlanSubmission) = submission as LobbyPlanSubmission.Rejected
    private fun state(adapter: PluginRoomAutomationAdapter, snapshot: AutomationSnapshot) =
        (adapter.lobbyAutomation.snapshot(snapshot) as LobbyStateResult.Available).state

    @Test fun mixedSettingsRoundTripAndSubsequentPlanStepsUseConfirmedShadowState() {
        val f = Fixture()
        val initial = f.begin()
        val first = LobbyChange.SettingsPatch(noNukes = true, incomeMultiplier = 2f,
            revealedMap = true, roomLocked = true, unitCap = 1_000_000)
        val second = LobbyChange.SettingsPatch(revealedMap = false, unitCap = 1)
        val id = accepted(f.submit(initial, listOf(first, second)))
        f.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, f.result(id).status)
        assertEquals(listOf(LobbyChangeStatus.CONFIRMED, LobbyChangeStatus.CONFIRMED), f.result(id).changes.map { it.status })
        assertEquals(listOf(LobbyAction.UpdateSettings(LobbyFactsProjector.settingsPatch(first)),
            LobbyAction.UpdateSettings(LobbyFactsProjector.settingsPatch(second))), f.actions)
        val after = f.begin()
        assertEquals(false, after.settings.revealedMap); assertEquals(true, after.settings.roomLocked)
        assertEquals(1, after.settings.unitCap); assertEquals(8, after.settings.capacity)
        assertEquals(false, after.settings.teamsLocked); assertEquals(true, after.settings.noNukes)
        assertEquals(2f, after.settings.incomeMultiplier); assertTrue(after.revision > initial.revision)
        f.finish()
    }

    @Test fun emptyInvalidAndMixedBatchRequestsAreRejectedBeforeAnyWrite() {
        val invalid = listOf(LobbyChange.SettingsPatch(),
            LobbyChange.SettingsPatch(unitCap = 0), LobbyChange.SettingsPatch(unitCap = -1),
            LobbyChange.SettingsPatch(unitCap = 1_000_001), LobbyChange.SettingsPatch(unitCap = Int.MAX_VALUE),
            LobbyChange.SettingsPatch(unitCap = Int.MIN_VALUE),
            LobbyChange.SettingsPatch(noNukes = true, revealedMap = true, unitCap = 0),
            LobbyChange.SettingsPatch(roomLocked = true, unitCap = 500, incomeMultiplier = Float.NaN))
        for (patch in invalid) {
            val f = Fixture(); val initial = f.begin()
            assertEquals(LobbyPlanCode.INVALID_ARGUMENT, rejected(f.submit(initial, listOf(patch))).reason, patch.toString())
            val mixed = rejected(f.submit(initial,
                listOf(LobbyChange.SettingsPatch(noNukes = true), patch), key = "mixed"))
            assertEquals(LobbyPlanCode.INVALID_ARGUMENT, mixed.reason); assertEquals(1, mixed.changeIndex)
            f.finish(); assertTrue(f.actions.isEmpty()); assertFalse(f.settings.noNukes)
            assertEquals(500, f.rules?.unitCap); assertEquals(false, f.rules?.revealedMap)
        }
    }

    @Test fun missingNewFieldsDoNotInvalidateOldSnapshotsOrUnrelatedWrites() {
        val f = Fixture(); f.rules = LobbyRulesObservation(false, true, 8)
        val initial = f.begin()
        assertNull(initial.settings.revealedMap); assertNull(initial.settings.roomLocked); assertNull(initial.settings.unitCap)
        for (patch in listOf(LobbyChange.SettingsPatch(revealedMap = true), LobbyChange.SettingsPatch(roomLocked = false),
            LobbyChange.SettingsPatch(unitCap = 500))) {
            assertEquals(LobbyPlanCode.FACTS_UNAVAILABLE, rejected(f.submit(initial, listOf(patch))).reason)
            val mixed = rejected(f.submit(initial, listOf(LobbyChange.SettingsPatch(noNukes = true), patch)))
            assertEquals(1, mixed.changeIndex); assertEquals(LobbyPlanCode.FACTS_UNAVAILABLE, mixed.reason)
        }
        // Rejected plans consume neither an idempotency key nor the writer's ability to use known fields.
        val id = accepted(f.submit(initial, listOf(LobbyChange.SettingsPatch(noNukes = true))))
        f.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, f.result(id).status); assertEquals(1, f.actions.size)
        assertTrue(f.settings.noNukes); assertNull(f.rules?.revealedMap); assertNull(f.rules?.roomLocked); assertNull(f.rules?.unitCap)
    }

    @Test fun missingEvidenceIsPerFieldAndAnInvalidObservedUnitCapCannotAuthorizeAWrite() {
        for (cap in listOf(null, 0, -1, 1_000_001)) {
            val f = Fixture(); f.rules = f.rules?.copy(roomLocked = null, unitCap = cap)
            val initial = f.begin(); assertNull(initial.settings.unitCap)
            assertEquals(LobbyPlanCode.FACTS_UNAVAILABLE,
                rejected(f.submit(initial, listOf(LobbyChange.SettingsPatch(unitCap = 500)))).reason)
            assertEquals(LobbyPlanCode.FACTS_UNAVAILABLE,
                rejected(f.submit(initial, listOf(LobbyChange.SettingsPatch(revealedMap = true, roomLocked = true)))).reason)
            val id = accepted(f.submit(initial, listOf(LobbyChange.SettingsPatch(revealedMap = true))))
            f.finish(); assertEquals(LobbyPlanStatus.CONFIRMED, f.result(id).status)
            assertEquals(cap, f.rules?.unitCap); assertNull(f.rules?.roomLocked)
        }
    }

    @Test fun allThreeFieldsUseOrdinarySettingsSupportAndWriterNotTheTeamWriter() {
        for (patch in listOf(LobbyChange.SettingsPatch(revealedMap = true), LobbyChange.SettingsPatch(roomLocked = true),
            LobbyChange.SettingsPatch(unitCap = 501))) {
            val f = Fixture(); val teams = f.coordinator.lease("teams") { true }; val initial = f.begin()
            assertEquals(LobbyPlanCode.NOT_ALLOWED, rejected(f.submit(initial, listOf(patch), owner = teams)).reason)
            val mixed = patch.copy(teamsLocked = true)
            assertEquals(LobbyPlanCode.NOT_ALLOWED, rejected(f.submit(initial, listOf(mixed))).reason)
            val id = accepted(f.submit(initial, listOf(patch)))
            f.finish(); assertEquals(LobbyPlanStatus.CONFIRMED, f.result(id).status)
            assertEquals(1, f.actions.size); assertEquals(false, f.lock)

            val unsupported = Fixture(); unsupported.support = setOf(LobbyOperationKind.SET_TEAMS_LOCKED)
            val facts = unsupported.begin()
            assertEquals(LobbyPlanCode.UNSUPPORTED, rejected(unsupported.submit(facts, listOf(patch))).reason)
            unsupported.finish(); assertTrue(unsupported.actions.isEmpty())
        }
    }

    @Test fun combinedOwnerCanPatchRoomAndTeamLocksIndependentlyInOneBatch() {
        val f = Fixture(RoomWriteSelection(settings = "settings", teams = "settings"))
        val initial = f.begin()
        val id = accepted(f.submit(initial, listOf(LobbyChange.SettingsPatch(teamsLocked = true,
            roomLocked = false, revealedMap = true, unitCap = 501))))
        f.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, f.result(id).status)
        assertEquals(true, f.lock); assertEquals(false, f.rules?.roomLocked)
    }

    @Test fun unconfirmedOrUnknownReadbackCannotClaimSuccessOrExecuteFollowingSteps() {
        val regressions: List<(LobbyRulesObservation) -> LobbyRulesObservation> = listOf(
            { it.copy(revealedMap = false) }, { it.copy(roomLocked = false) }, { it.copy(unitCap = 500) },
            { it.copy(revealedMap = null) }, { it.copy(roomLocked = null) }, { it.copy(unitCap = null) })
        for (regress in regressions) {
            val f = Fixture(); f.afterWrite = { f.rules = f.rules?.let(regress) }
            val initial = f.begin()
            val id = accepted(f.submit(initial, listOf(
                LobbyChange.SettingsPatch(revealedMap = true, roomLocked = true, unitCap = 600),
                LobbyChange.SettingsPatch(noNukes = true))))
            f.finish()
            val result = f.result(id)
            assertEquals(LobbyPlanStatus.UNKNOWN, result.status)
            assertEquals(LobbyChangeStatus.UNKNOWN, result.changes[0].status)
            assertEquals("LOBBY_EFFECT_UNCONFIRMED", result.changes[0].code)
            assertNotEquals(LobbyChangeStatus.CONFIRMED, result.changes[1].status)
            assertEquals(1, f.actions.size); assertFalse(f.settings.noNukes)
            assertTrue(f.coordinator.diagnosticSnapshot().unknownScope)
            val next = f.begin()
            assertEquals(LobbyPlanCode.SCOPE_UNCERTAIN,
                rejected(f.submit(next, listOf(LobbyChange.SettingsPatch(noNukes = true)), "retry")).reason)
            f.finish(); assertEquals(1, f.actions.size, "Unknown effects must not be blindly replayed")
        }
    }

    @Test fun acceptedButUnappliedNewRulesCannotBeMistakenForANoop() {
        val f = Fixture(); f.applyEffect = false
        val initial = f.begin()
        val id = accepted(f.submit(initial, listOf(LobbyChange.SettingsPatch(unitCap = 600))))
        f.finish()
        assertEquals(LobbyPlanStatus.UNKNOWN, f.result(id).status)
        assertEquals("LOBBY_EFFECT_UNCONFIRMED", f.result(id).changes.single().code)
    }

    @Test fun lateRuleMutationAtTheFinalGuardRejectsBeforeEngineWrite() {
        for (mutate in listOf<(LobbyRulesObservation) -> LobbyRulesObservation>(
            { it.copy(revealedMap = true) }, { it.copy(roomLocked = true) }, { it.copy(unitCap = 600) })) {
            val f = Fixture(); f.beforeGuard = { f.rules = f.rules?.let(mutate) }
            val initial = f.begin()
            val id = accepted(f.submit(initial, listOf(LobbyChange.SettingsPatch(noNukes = true))))
            f.finish()
            assertEquals(LobbyPlanStatus.REJECTED, f.result(id).status)
            assertTrue(f.actions.isEmpty()); assertFalse(f.settings.noNukes)
        }
    }

    @Test fun optionalRuleChangesIncludingUnknownRecoveryWakeChangesOnlyObservers() {
        val f = Fixture(); val adapter = f.adapter()
        val snapshots = mutableListOf<LobbySettingsState>(); val revisions = mutableListOf<Long>()
        f.changes(adapter) { snap -> val state = state(adapter, snap); snapshots += state.settings; revisions += state.revision }
        f.observe(adapter); repeat(3) { f.tick++; f.observe(adapter) }
        assertEquals(1, snapshots.size, "Stable ticks do not wake a changes-only observer")
        val changes: List<(LobbyRulesObservation) -> LobbyRulesObservation> = listOf(
            { it.copy(revealedMap = true) }, { it.copy(roomLocked = true) }, { it.copy(unitCap = 600) },
            { it.copy(revealedMap = null) }, { it.copy(roomLocked = null) }, { it.copy(unitCap = null) },
            { it.copy(revealedMap = false, roomLocked = false, unitCap = 500) })
        changes.forEachIndexed { index, change ->
            f.rules = f.rules?.let(change); f.observe(adapter)
            assertEquals(index + 2, snapshots.size)
            f.observe(adapter); assertEquals(index + 2, snapshots.size)
        }
        assertTrue(revisions.zipWithNext().all { (before, after) -> after > before })
        assertEquals(8, snapshots.last().capacity); assertEquals(500, snapshots.last().unitCap)
    }

    @Test fun confirmedPlanResultWakesChangesObserverWithoutRepeatingTheWrite() {
        val f = Fixture(); val adapter = f.adapter(); val statuses = mutableListOf<LobbyPlanStatus>()
        var calls = 0; var id: LobbyOperationId? = null
        f.changes(adapter) { snap ->
            calls++
            val facts = state(adapter, snap)
            if (id == null) id = accepted(adapter.lobbyAutomation.submit(snap, "wake", LobbyPlan(facts.revision,
                listOf(LobbyChange.SettingsPatch(revealedMap = true, roomLocked = true, unitCap = 600)))))
            else statuses += (adapter.lobbyAutomation.operation(requireNotNull(id)) as LobbyPlanLookup.Available).operation.status
        }
        f.observe(adapter); assertEquals(1, calls)
        f.observe(adapter); assertEquals(2, calls); assertEquals(listOf(LobbyPlanStatus.CONFIRMED), statuses)
        repeat(3) { f.observe(adapter) }; assertEquals(2, calls); assertEquals(1, f.actions.size)
    }

    @Test fun startAttemptChangesInvalidateAnEarlierPlanBeforeEffectsWithoutCoordinatorBusinessSpecialCases() {
        val f = Fixture(); val initial = f.begin()
        val id = accepted(f.submit(initial, listOf(LobbyChange.SettingsPatch(noNukes = true))))
        f.startAttempt = MatchStartAttempt(1, f.game.generation, MatchStartState.LOADING, "map")
        f.finish()
        assertEquals(LobbyPlanStatus.REJECTED, f.result(id).status)
        assertEquals("STALE_FACTS", f.result(id).changes.single().code)
        assertTrue(f.actions.isEmpty()); assertFalse(f.settings.noNukes)
    }

    @Test fun startAttemptTransitionsAreEffectiveObservationFactsAndFailureRemainsReadable() {
        for (terminal in listOf(MatchStartState.RUNNING, MatchStartState.FAILED)) {
            val f = Fixture(); val adapter = f.adapter()
            val observed = mutableListOf<MatchStartAttempt?>(); val revisions = mutableListOf<Long>()
            f.changes(adapter) { snap ->
                val facts = state(adapter, snap)
                observed += f.coordinator.observationFacts().startAttempt
                revisions += facts.revision
            }
            f.observe(adapter); f.observe(adapter); assertEquals(listOf<MatchStartAttempt?>(null), observed)
            val loading = MatchStartAttempt(1, f.game.generation, MatchStartState.LOADING, "map")
            val completed = if (terminal == MatchStartState.RUNNING) loading.copy(state = terminal)
                else MatchStartAttempt(1, f.game.generation, terminal, "map",
                    OperationFailureCode.START_LOAD_FAILED, "Unsupported map orientation")
            for (attempt in listOf(loading, completed)) {
                f.startAttempt = attempt; f.observe(adapter)
                assertEquals(attempt, observed.last())
                val delivered = observed.size
                f.tick++; f.observe(adapter); assertEquals(delivered, observed.size)
            }
            assertEquals(listOf(null, loading, completed), observed)
            assertTrue(revisions.zipWithNext().all { (before, after) -> after > before })
        }
    }
}
