package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class RoomAutomationCoordinatorTest {
    private class Fixture(selection: RoomWriteSelection = RoomWriteSelection("writer", "settings")) {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1,
                team = LobbyTeam.Fixed(0), ai = false, spectator = false))
        }
        var lock: Boolean? = false
        var settings = LobbySettings(tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH, LobbyMapId("map")),
            AiDifficulty.EASY, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false)
        var onAction: ((LobbyAction) -> OperationResult)? = null
        val actions = mutableListOf<LobbyAction>()
        val pauseRequests = mutableListOf<GamePauseRequest>()
        val session = GameSession(game.ports().copy(
            observation = object : MatchObservation by game {
                override fun snapshot() = game.snapshot().copy(lobbySettings = settings, teamsLocked = lock)
            },
            room = object : RoomControl by game {
                override fun setGamePaused(request: GamePauseRequest): GamePauseResult { pauseRequests += request; return GamePauseResult.APPLIED }
                override fun lobbyOperationSupport() = setOf(LobbyOperationKind.SET_TEAM, LobbyOperationKind.MOVE_PLAYER, LobbyOperationKind.UPDATE_SETTINGS, LobbyOperationKind.SET_TEAMS_LOCKED)
                override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult {
                    val raw = game.snapshot().copy(lobbySettings = settings, teamsLocked = lock)
                    val scope = MessageScope(raw.sessionId.value, game.messageInstanceId, raw.generation.value, RoomPhase.LOBBY)
                    if (expected != LobbyFactsProjector.precondition(scope, raw)) return OperationResult.Rejected(RejectReason.STALE_GENERATION)
                    return applyLobbyAction(request)
                }
                override fun applyLobbyAction(request: LobbyRequest): OperationResult {
                    actions += request.action
                    onAction?.let { return it(request.action) }
                    when (val action = request.action) {
                        is LobbyAction.SetTeam -> game.players = game.players.map { if (it.id == action.player) it.copy(team = action.team) else it }
                        is LobbyAction.MovePlayer -> game.players = game.players.map {
                            if (it.id != action.player) it else it.copy(slot = (action.position as? LobbyPosition.Slot)?.index ?: 20,
                                spectator = action.position == LobbyPosition.Spectator,
                                team = action.team ?: if (action.position == LobbyPosition.Spectator) LobbyTeam.Auto else it.team)
                        }
                        is LobbyAction.UpdateSettings -> {
                            lock = action.patch.teamsLocked ?: lock
                            settings = settings.copy(map = action.patch.map ?: settings.map, noNukes = action.patch.noNukes ?: settings.noNukes)
                        }
                        else -> Unit
                    }
                    return OperationResult.Accepted
                }
            }))
        val coordinator get() = session.automationCoordinator
        init { coordinator.configure(selection) }
        fun adapter(id: String, active: () -> Boolean = { true }) = PluginRoomAutomationAdapter(id, session, active)
        fun run(vararg adapters: PluginRoomAutomationAdapter) {
            val snapshot = session.snapshot()
            coordinator.begin(snapshot)
            try {
                adapters.forEach { it.observe(snapshot) }
                coordinator.executeLobby()
                coordinator.executeLifecycle()
            } finally { if (!coordinator.idle) coordinator.abort() }
        }
    }

    @Test fun pauseIsDeferredAndScopedToBorrowedObservation() {
        val f = Fixture()
        f.game.phase = EnginePhase.IN_MATCH
        val adapter = f.adapter("pause")
        var retained: AutomationSnapshot? = null
        adapter.subscribe { snapshot ->
            retained = snapshot
            assertEquals(RoomStartResult.STALE, adapter.requestGamePause(snapshot.copy(), true))
            assertEquals(RoomStartResult.ACCEPTED, adapter.requestGamePause(snapshot, true))
            assertTrue(f.pauseRequests.isEmpty())
        }
        f.run(adapter)
        assertEquals(1, f.pauseRequests.size)
        assertTrue(f.pauseRequests.single().paused)
        assertEquals(AutomationExecutionState.SUBMITTED, adapter.drainExecutions().results.single().state)
        assertEquals(RoomStartResult.STALE, adapter.requestGamePause(retained!!, true))
    }

    private fun mapFixture(): Fixture = Fixture().also { f ->
        f.game.catalog = LobbyCatalog(f.game.generation, listOf(
            LobbyMapOption(f.settings.map, "Old map"),
            LobbyMapOption(tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.CUSTOM,
                LobbyMapId("基础-锈迹峡谷.tmx")), "Canyon")), emptyList())
        f.session.lobbyCatalog() // production open warms this cache before the first observation
    }
    private val canyon get() = tserver.api.LobbyMapSelection(tserver.api.LobbyMapType.CUSTOM, "基础-锈迹峡谷.tmx")

    @Test fun mapSelectionRequiresSettingsWriterAndConfirmsEffectAfterObservation() {
        val f = mapFixture()
        val writer = f.adapter("settings")
        val rival = f.adapter("writer")
        val old = f.settings.map
        var retained: AutomationSnapshot? = null
        rival.subscribe { assertEquals(LobbyAutomationResult.NOT_ALLOWED, rival.lobbyAutomation.setMap(it, canyon)) }
        writer.subscribe {
            retained = it
            assertEquals(LobbyAutomationResult.STALE, writer.lobbyAutomation.setMap(it.copy(), canyon))
            assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.setMap(it, canyon))
            assertEquals(old, f.settings.map, "queued is not applied inside the callback")
        }
        f.run(rival, writer)
        assertEquals(canyon.id, f.settings.map.id.value)
        assertEquals(1, f.actions.size)
        assertEquals(AutomationExecutionState.CONFIRMED, writer.drainExecutions().results.single().state)
        assertEquals(LobbyAutomationResult.STALE, writer.lobbyAutomation.setMap(retained!!, canyon))
    }

    @Test fun mapSelectionRejectsInvalidDisabledMissingAndStaleCataloguesBeforeWriting() {
        for (case in listOf("blank", "control", "too-long", "missing", "saved", "disabled", "no-catalog", "stale-catalog")) {
            val f = mapFixture()
            var selection = canyon
            val expected = when (case) {
                "blank" -> { selection = canyon.copy(id = " "); LobbyAutomationResult.INVALID_ARGUMENT }
                "control" -> { selection = canyon.copy(id = "bad\nmap"); LobbyAutomationResult.INVALID_ARGUMENT }
                "too-long" -> { selection = canyon.copy(id = "a".repeat(1025)); LobbyAutomationResult.INVALID_ARGUMENT }
                "missing" -> { selection = canyon.copy(id = "missing.tmx"); LobbyAutomationResult.INVALID_ARGUMENT }
                "saved" -> { selection = canyon.copy(type = tserver.api.LobbyMapType.SAVED_GAME); LobbyAutomationResult.UNAVAILABLE }
                "disabled" -> {
                    f.game.catalog = f.game.catalog!!.copy(disabledMapTypes = setOf(tserver.game.LobbyMapType.CUSTOM))
                    LobbyAutomationResult.INVALID_ARGUMENT
                }
                "no-catalog" -> { f.game.catalog = null; LobbyAutomationResult.UNAVAILABLE }
                else -> { f.game.catalog = f.game.catalog!!.copy(generation = MatchGeneration(999)); LobbyAutomationResult.UNAVAILABLE }
            }
            f.session.lobbyCatalog()
            val writer = f.adapter("settings")
            writer.subscribe { assertEquals(expected, writer.lobbyAutomation.setMap(it, selection), case) }
            f.run(writer)
            assertTrue(f.actions.isEmpty(), case)
        }
    }

    @Test fun mapSelectionNeverClaimsConfirmationOrStartsAfterAnUnobservedEffect() {
        val f = mapFixture()
        f.onAction = { OperationResult.Accepted }
        val writer = f.adapter("settings")
        val starter = f.adapter("starter")
        writer.subscribe { assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.setMap(it, canyon)) }
        starter.subscribe { assertEquals(RoomStartResult.ACCEPTED, starter.requestStart(it)) }
        f.run(writer, starter)
        assertEquals(AutomationExecutionState.UNKNOWN, writer.drainExecutions().results.single().state)
        assertEquals(0, f.game.startCalls)
        assertEquals(1, f.actions.size, "unconfirmed write executes only once")
    }

    @Test fun mapSelectionRechecksLeaseAndFactsBeforeEngineMutation() {
        for (case in listOf("lease", "generation", "map")) {
            val f = mapFixture()
            var active = true
            val writer = f.adapter("settings") { active }
            writer.subscribe { assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.setMap(it, canyon)) }
            f.coordinator.begin(f.session.snapshot())
            writer.observe(f.session.snapshot())
            when (case) {
                "lease" -> active = false
                "generation" -> f.game.generation = MatchGeneration(999)
                else -> f.settings = f.settings.copy(map = f.settings.map.copy(id = LobbyMapId("host-choice")))
            }
            f.coordinator.executeLobby(); f.coordinator.executeLifecycle()
            assertTrue(f.actions.isEmpty(), case)
            assertEquals(AutomationExecutionState.REJECTED, writer.drainExecutions().results.single().state)
        }
    }

    @Test fun uncertainNativeStartProducesUnknownAutomationReceiptNotRejected() {
        val f = Fixture()
        f.game.startResult = OperationResult.Rejected(RejectReason.LOAD_FAILED, OperationRejectionDetail(
            OperationFailureCode.START_EXECUTION_UNCERTAIN, "start-lifecycle"))
        val starter = f.adapter("starter")
        starter.subscribe { snapshot -> assertEquals(RoomStartResult.ACCEPTED, starter.requestStart(snapshot)) }
        f.run(starter)
        val result = starter.drainExecutions().results.single()
        assertEquals(AutomationExecutionState.UNKNOWN, result.state)
        assertEquals("START_EXECUTION_UNCERTAIN", result.code)
        assertEquals(1, f.game.startCalls)
    }

    @Test fun observersReadSameFactsAndCannotMutateEngineUntilExecution() {
        val f = Fixture()
        val writer = f.adapter("writer")
        val observer = f.adapter("observer")
        val seen = mutableListOf<Int?>()
        writer.subscribe { snap ->
            assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.setTeam(snap, "one", 1))
            seen += (writer.lobbyAutomation.players(snap) as LobbyPlayersResult.Available).players.single().team
            assertTrue(f.actions.isEmpty())
        }
        observer.subscribe { snap ->
            seen += (observer.lobbyAutomation.players(snap) as LobbyPlayersResult.Available).players.single().team
            assertTrue(f.actions.isEmpty())
        }
        f.run(writer, observer)
        assertEquals(listOf(0, 0), seen)
        assertEquals(LobbyTeam.Fixed(1), f.game.players.single().team)
        assertEquals(AutomationExecutionState.CONFIRMED, writer.drainExecutions().results.single().state)
        assertTrue(writer.drainExecutions().results.isEmpty())
    }

    @Test fun ownerSelectionDoesNotDependOnRegistrationOrCallbackOrderAcrossBoundaries() {
        for (reverse in listOf(false, true)) {
            val f = Fixture()
            val writer = f.adapter("writer")
            val rival = f.adapter("rival")
            writer.subscribe { assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.setTeam(it, "one", 1)) }
            rival.subscribe { assertEquals(LobbyAutomationResult.NOT_ALLOWED, rival.lobbyAutomation.setTeam(it, "one", 2)) }
            repeat(3) { f.run(*(if (reverse) arrayOf(rival, writer) else arrayOf(writer, rival))) }
            assertEquals(3, f.actions.size)
            assertEquals(LobbyTeam.Fixed(1), f.game.players.single().team)
        }
    }

    @Test fun teamsLockAndSettingsAreIndependentButMixedPatchNeedsBothOwners() {
        val f = Fixture()
        val teams = f.adapter("writer")
        val settings = f.adapter("settings")
        teams.subscribe { snap ->
            assertEquals(LobbyAutomationResult.NOT_ALLOWED, teams.lobbyAutomation.updateSettings(snap, teamsLocked = true, noNukes = true))
            assertEquals(LobbyAutomationResult.ACCEPTED, teams.lobbyAutomation.updateSettings(snap, teamsLocked = true))
        }
        settings.subscribe { snap ->
            assertEquals(LobbyAutomationResult.NOT_ALLOWED, settings.lobbyAutomation.updateSettings(snap, teamsLocked = false))
            assertEquals(LobbyAutomationResult.ACCEPTED, settings.lobbyAutomation.updateSettings(snap, noNukes = true))
        }
        f.run(settings, teams)
        assertEquals(true, f.lock)
        assertTrue(f.settings.noNukes)
        assertEquals(2, f.actions.size)
        assertEquals(AutomationExecutionState.CONFIRMED, teams.drainExecutions().results.single().state)
    }

    @Test fun executionBudgetStopsRemainingRequestsWithoutRollingBackOrHidingProgress() {
        val f = Fixture()
        var now = 0L
        val coordinator = RoomAutomationCoordinator(f.session, RoomWriteSelection("writer", null),
            executionBudgetNanos = 10, nanoTime = { now })
        val lease = coordinator.lease("writer") { true }
        val scope = MessageScope(f.game.report().sessionId.value, f.game.messageInstanceId, f.game.generation.value, RoomPhase.LOBBY)
        f.onAction = { action ->
            if (action is LobbyAction.SetTeam) f.game.players = f.game.players.map { it.copy(team = action.team) }
            now = 11
            OperationResult.Accepted
        }
        coordinator.begin(f.session.snapshot())
        assertEquals(LobbyAutomationResult.ACCEPTED, coordinator.submitLobby(lease, scope, LobbyAction.SetTeam(PlayerId("one"), LobbyTeam.Fixed(1))) { true })
        assertEquals(LobbyAutomationResult.ACCEPTED, coordinator.submitLobby(lease, scope, LobbyAction.UpdateSettings(LobbySettingsPatch(teamsLocked = true))) { true })
        coordinator.executeLobby(); coordinator.executeLifecycle()
        val receipts = lease.drain().results
        assertEquals(listOf(AutomationExecutionState.CONFIRMED, AutomationExecutionState.REJECTED), receipts.map { it.state })
        assertEquals("EXECUTION_BUDGET_EXCEEDED", receipts.last().code)
        assertEquals(1, f.actions.size)
    }

    @Test fun definiteStartRejectionPermitsNextBoundaryButNeverRepeatsWithinOneCallback() {
        val f = Fixture()
        f.game.startResult = OperationResult.Rejected(RejectReason.INVALID_STATE,
            OperationRejectionDetail(OperationFailureCode.HANDSHAKES_PENDING, "admission", mapOf(EXECUTION_NOT_STARTED to "true")))
        val starter = f.adapter("start")
        val submissions = mutableListOf<RoomStartResult>()
        starter.subscribe {
            submissions += starter.requestStart(it)
            assertEquals(RoomStartResult.STALE, starter.requestStart(it))
        }
        f.run(starter)
        assertEquals(AutomationExecutionState.REJECTED, starter.drainExecutions().results.single().state)
        f.game.startResult = OperationResult.Accepted
        f.run(starter)
        assertEquals(listOf(RoomStartResult.ACCEPTED, RoomStartResult.ACCEPTED), submissions)
        assertEquals(2, f.game.startCalls)
    }

    @Test fun startGateRevocationCannotAuthorizeAQueuedPluginRequest() {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1))
        }
        val ref = tserver.room.RoomRef(tserver.room.ServerRef(tserver.room.ClusterId("test"), tserver.room.ServerId("test")), tserver.room.RoomInstanceId("test"))
        val policies = tserver.runtime.policy.RoomPolicyRuntime(ref,
            tserver.api.policy.PolicySelection(startGates = setOf(tserver.api.policy.PolicyId("gate", "check"))))
        var active = true
        policies.forOwner("gate") { true }.registerStartGate("check") {
            active = false
            tserver.api.policy.GateDecision.Allow
        }
        val session = GameSession(game.ports(), policyRuntime = policies)
        val starter = PluginRoomAutomationAdapter("starter", session) { active }
        starter.subscribe { assertEquals(RoomStartResult.ACCEPTED, starter.requestStart(it)) }
        starter.observe(game.snapshot())
        assertEquals(0, game.startCalls)
        assertEquals(AutomationExecutionState.REJECTED, starter.drainExecutions().results.single().state)
    }

    @Test fun defaultHasNoImplicitWriterEvenWithOnlyOnePlugin() {
        val f = Fixture(RoomWriteSelection())
        val writer = f.adapter("writer")
        writer.subscribe { assertEquals(LobbyAutomationResult.NOT_ALLOWED, writer.lobbyAutomation.setTeam(it, "one", 1)) }
        f.run(writer)
        assertTrue(f.actions.isEmpty())
    }

    @Test fun startWaitsForAllLobbyWritersRegardlessOfOrderAndCoalescesEquivalentRequests() {
        for (reverse in listOf(false, true)) {
            val f = Fixture()
            val start1 = f.adapter("start-one")
            val start2 = f.adapter("start-two")
            val teams = f.adapter("writer")
            start1.subscribe { assertEquals(RoomStartResult.ACCEPTED, start1.requestStart(it)); assertEquals(0, f.game.startCalls) }
            start2.subscribe { assertEquals(RoomStartResult.ACCEPTED, start2.requestStart(it)); assertEquals(0, f.game.startCalls) }
            teams.subscribe { assertEquals(LobbyAutomationResult.ACCEPTED, teams.lobbyAutomation.setTeam(it, "one", 1)) }
            f.run(*(if (reverse) arrayOf(teams, start2, start1) else arrayOf(start1, start2, teams)))
            assertEquals(1, f.game.startCalls)
            assertEquals(LobbyTeam.Fixed(1), f.game.players.single().team)
            assertEquals(AutomationExecutionState.SUBMITTED, start1.drainExecutions().results.single().state)
            assertEquals(AutomationExecutionState.SUBMITTED, start2.drainExecutions().results.single().state)
        }
    }

    @Test fun staleIdentityAndRevocationDiscardBeforeEngineWrite() {
        for (change in listOf("identity", "lease", "instance", "generation")) {
            val f = Fixture()
            var active = true
            val writer = f.adapter("writer") { active }
            writer.subscribe { assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.setTeam(it, "one", 1)) }
            f.coordinator.begin(f.session.snapshot())
            writer.observe(f.session.snapshot())
            when (change) {
                "identity" -> f.game.players = f.game.players.map { it.copy(joinSequence = it.joinSequence + 1) }
                "lease" -> active = false
                "instance" -> f.game.messageInstanceId = "replacement"
                "generation" -> f.game.generation = MatchGeneration(2)
            }
            f.coordinator.executeLobby(); f.coordinator.executeLifecycle()
            assertTrue(f.actions.isEmpty(), change)
            assertEquals(AutomationExecutionState.REJECTED, writer.drainExecutions().results.single().state)
        }
    }

    @Test fun callbackFailureDiscardsItsRequestsWithoutPreventingOtherObserver() {
        val f = Fixture()
        val writer = f.adapter("writer")
        val observer = f.adapter("observer")
        var called = false
        writer.subscribe { writer.lobbyAutomation.setTeam(it, "one", 1); error("fixture") }
        observer.subscribe { called = true }
        f.run(writer, observer)
        assertTrue(called)
        assertTrue(f.actions.isEmpty())
        assertEquals("CALLBACK_FAILED", writer.drainExecutions().results.single().code)
    }

    @Test fun unconfirmedLobbyWriteStopsLaterActionsAndStartWithoutPretendingRollback() {
        val f = Fixture()
        f.onAction = { OperationResult.Accepted }
        val writer = f.adapter("writer")
        val start = f.adapter("start")
        writer.subscribe {
            writer.lobbyAutomation.setTeam(it, "one", 1)
            writer.lobbyAutomation.updateSettings(it, teamsLocked = true)
        }
        start.subscribe { assertEquals(RoomStartResult.ACCEPTED, start.requestStart(it)) }
        f.run(writer, start)
        assertEquals(1, f.actions.size)
        assertEquals(0, f.game.startCalls)
        assertEquals(listOf(AutomationExecutionState.UNKNOWN, AutomationExecutionState.REJECTED), writer.drainExecutions().results.map { it.state })
        assertEquals(AutomationExecutionState.REJECTED, start.drainExecutions().results.single().state)
    }

    @Test fun definiteLobbyFailureBlocksNativeStartForThisBoundaryButCanRecover() {
        val f = Fixture()
        f.onAction = { OperationResult.Rejected(RejectReason.INVALID_ARGUMENT) }
        val writer = f.adapter("writer")
        writer.subscribe { writer.lobbyAutomation.setTeam(it, "one", 1) }
        f.coordinator.begin(f.session.snapshot())
        writer.observe(f.session.snapshot())
        f.coordinator.executeLobby()
        val denied = f.session.startMatch() as OperationResult.Rejected
        assertEquals("LOBBY_WRITES_NOT_CONFIRMED", denied.detail!!.context["coordination"])
        assertEquals(0, f.game.startCalls)
        f.coordinator.executeLifecycle()
        assertEquals(OperationResult.Accepted, f.session.startMatch())
    }

    @Test fun earlierMoveMakesAnOldSlotRequestDefinitelyRejectedRatherThanUnknown() {
        val f = Fixture()
        val writer = f.adapter("writer")
        writer.subscribe {
            assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.movePlayer(it, "one", 2))
            assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.setTeam(it, "one", 1))
        }
        f.run(writer)
        val receipts = writer.drainExecutions().results
        assertEquals(listOf(AutomationExecutionState.CONFIRMED, AutomationExecutionState.REJECTED), receipts.map { it.state })
        assertEquals("REQUEST_PRECONDITION_CHANGED", receipts.last().code)
        assertEquals(1, f.actions.size)
        assertEquals(OperationResult.Accepted, f.session.startMatch(), "a known unsubmitted request cannot leave an UNKNOWN quarantine")
    }

    @Test fun partiallyAppliedBatchReportsEachItemAndNeverClaimsRollback() {
        val f = Fixture()
        f.onAction = { action ->
            if (action is LobbyAction.SetTeam) {
                f.game.players = f.game.players.map { it.copy(team = action.team) }
                OperationResult.Accepted
            } else OperationResult.Rejected(RejectReason.INVALID_ARGUMENT)
        }
        val writer = f.adapter("writer")
        writer.subscribe {
            writer.lobbyAutomation.setTeam(it, "one", 1)
            writer.lobbyAutomation.updateSettings(it, teamsLocked = true)
        }
        f.run(writer)
        assertEquals(listOf(AutomationExecutionState.CONFIRMED, AutomationExecutionState.REJECTED),
            writer.drainExecutions().results.map { it.state })
        assertEquals(LobbyTeam.Fixed(1), f.game.players.single().team)
        assertEquals(false, f.lock)
    }

    @Test fun oldSubscriptionCannotReviveQueuedRequestByResubscribing() {
        val f = Fixture()
        val writer = f.adapter("writer")
        var registration: Registration? = null
        registration = writer.subscribe {
            assertEquals(LobbyAutomationResult.ACCEPTED, writer.lobbyAutomation.setTeam(it, "one", 1))
            registration!!.close()
            writer.subscribe { }
        }
        f.run(writer)
        assertTrue(f.actions.isEmpty())
        assertEquals("CONTEXT_REVOKED", writer.drainExecutions().results.single().code)
    }

    @Test fun unknownResultBlocksLegacyResubmissionAndControllerStartUntilScopeChanges() {
        val f = Fixture()
        f.onAction = { OperationResult.Accepted }
        val writer = f.adapter("writer")
        val submissions = mutableListOf<LobbyAutomationResult>()
        writer.subscribe { submissions += writer.lobbyAutomation.setTeam(it, "one", 1) }
        f.run(writer)
        f.run(writer)
        assertEquals(listOf(LobbyAutomationResult.ACCEPTED, LobbyAutomationResult.CONFLICT), submissions)
        assertEquals(1, f.actions.size)
        val start = f.session.startMatch() as OperationResult.Rejected
        assertEquals("SCOPE_EXECUTION_UNCERTAIN", start.detail!!.context["coordination"])
        assertEquals(0, f.game.startCalls)
        f.game.generation = MatchGeneration(2)
        f.game.players = f.game.players.map { it.copy(generation = f.game.generation) }
        assertEquals(OperationResult.Accepted, f.session.startMatch())
    }

    @Test fun observationCannotBypassStagingUsingTrustedSessionEntry() {
        val f = Fixture()
        f.coordinator.begin(f.session.snapshot())
        val result = f.session.applyLobbyAction(LobbyRequest(RoomActor.Server, f.game.generation, LobbyAction.SetTeam(PlayerId("one"), LobbyTeam.Fixed(1))))
        assertTrue(result is OperationResult.Rejected)
        assertTrue(f.session.startMatch() is OperationResult.Rejected)
        assertTrue(f.actions.isEmpty())
        f.coordinator.abort()
    }

    @Test fun occupiedMoveCannotSilentlySwapAnotherPlayer() {
        val f = Fixture()
        f.game.players = f.game.players + f.game.players.first().copy(id = PlayerId("two"), slot = 1, joinSequence = 2)
        val writer = f.adapter("writer")
        writer.subscribe { assertEquals(LobbyAutomationResult.CONFLICT, writer.lobbyAutomation.movePlayer(it, "one", 1)) }
        f.run(writer)
        assertTrue(f.actions.isEmpty())
    }

    @Test fun queueAndReceiptBacklogsAreBoundedAndReportEviction() {
        val f = Fixture()
        val writer = f.adapter("writer")
        var rejected = 0
        writer.subscribe { snap -> repeat(140) {
            if (writer.lobbyAutomation.setTeam(snap, "one", 0) == LobbyAutomationResult.CONFLICT) rejected++
        } }
        repeat(3) { f.run(writer) }
        assertEquals(36, rejected)
        val batch = writer.drainExecutions()
        assertEquals(256, batch.results.size)
        assertNotNull(batch.droppedThroughSequence)
    }

    @Test fun registrationAndNestedBoundaryCannotInjectCurrentWork() {
        val f = Fixture()
        f.coordinator.begin(f.session.snapshot())
        assertThrows(IllegalStateException::class.java) { f.coordinator.begin(f.session.snapshot()) }
        assertThrows(IllegalStateException::class.java) { f.coordinator.configure(RoomWriteSelection()) }
        f.coordinator.abort()
        assertTrue(f.coordinator.idle)
    }

    @Test fun legacyStartAllowsNativeControllerElectionWithoutAnyNewLobbyFacts() {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1, ai = false, spectator = false))
        }
        val session = GameSession(game.ports()); val c = session.automationCoordinator
        val starter = PluginRoomAutomationAdapter("starter", session) { true }
        starter.subscribe { assertEquals(RoomStartResult.ACCEPTED, starter.requestStart(it)) }
        c.begin(session.snapshot()); starter.observe(session.snapshot()); c.executeLobby()
        assertEquals(OperationResult.Accepted, session.refreshRoomController())
        c.executeLifecycle()
        assertEquals(1, game.startCalls); assertEquals(EnginePhase.IN_MATCH, game.phase)
        assertEquals(AutomationExecutionState.SUBMITTED, starter.drainExecutions().results.single().state)
    }

    @Test fun allowingControllerElectionDoesNotAllowRosterOrRuleChangesBeforeStart() {
        for (mutation in listOf<(Fixture) -> Unit>(
            { f -> f.game.players = f.game.players.map { it.copy(joinSequence = 99) } },
            { f -> f.settings = f.settings.copy(noNukes = true) },
        )) {
            val f = Fixture(); val starter = f.adapter("starter")
            starter.subscribe { assertEquals(RoomStartResult.ACCEPTED, starter.requestStart(it)) }
            f.coordinator.begin(f.session.snapshot()); starter.observe(f.session.snapshot()); f.coordinator.executeLobby()
            f.session.refreshRoomController(); mutation(f); f.coordinator.executeLifecycle()
            assertEquals(0, f.game.startCalls)
            assertEquals("STALE_FACTS", starter.drainExecutions().results.single().code)
        }
    }

    @Test fun controllerChangeInsideOuterStartGuardIsStillRejectedAfterNativeElectionWasAccepted() {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1, ai = false, spectator = false))
        }
        var insideStart = false
        val session = GameSession(game.ports(), startGuard = { start ->
            insideStart = true; game.controller = null; start()
        })
        val c = session.automationCoordinator; val starter = PluginRoomAutomationAdapter("starter", session) { true }
        starter.subscribe { assertEquals(RoomStartResult.ACCEPTED, starter.requestStart(it)) }
        c.begin(session.snapshot()); starter.observe(session.snapshot()); c.executeLobby(); session.refreshRoomController()
        c.executeLifecycle()
        assertTrue(insideStart); assertEquals(0, game.startCalls)
        assertEquals(AutomationExecutionState.REJECTED, starter.drainExecutions().results.single().state)
    }

    @Test fun selectedStartGatePolicyChangingControllerRejectsBeforeBackendSubmission() {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1, ai = false, spectator = false))
        }
        val roomRef = tserver.room.RoomRef(tserver.room.ServerRef(tserver.room.ClusterId("test"),
            tserver.room.ServerId("test")), tserver.room.RoomInstanceId("test"))
        val policies = tserver.runtime.policy.RoomPolicyRuntime(roomRef,
            tserver.api.policy.PolicySelection(startGates = setOf(tserver.api.policy.PolicyId("gate", "change-controller"))))
        var invocations = 0
        policies.forOwner("gate") { true }.registerStartGate("change-controller") {
            invocations++
            assertEquals(PlayerId("one"), game.controller)
            game.controller = null
            tserver.api.policy.GateDecision.Allow
        }
        val session = GameSession(game.ports(), policyRuntime = policies)
        val c = session.automationCoordinator; val starter = PluginRoomAutomationAdapter("starter", session) { true }
        starter.subscribe { assertEquals(RoomStartResult.ACCEPTED, starter.requestStart(it)) }
        c.begin(session.snapshot()); starter.observe(session.snapshot()); c.executeLobby()
        assertEquals(OperationResult.Accepted, session.refreshRoomController())
        c.executeLifecycle()
        assertEquals(1, invocations, "the selected RoomPolicyRuntime callback must actually execute")
        assertEquals(0, game.startCalls); assertEquals(EnginePhase.LOBBY, game.phase)
        val receipt = starter.drainExecutions().results.single()
        assertEquals(AutomationExecutionState.REJECTED, receipt.state); assertEquals("STALE_FACTS", receipt.code)
    }
}
