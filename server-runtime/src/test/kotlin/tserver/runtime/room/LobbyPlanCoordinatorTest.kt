package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession

class LobbyPlanCoordinatorTest {
    private class Fixture(selection: RoomWriteSelection = RoomWriteSelection("writer", "writer", "writer", "writer")) {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1,
                team = LobbyTeam.Fixed(0), ai = false, spectator = false))
        }
        var lock: Boolean? = false
        var rules: LobbyRulesObservation? = LobbyRulesObservation(false, true, 8)
        var settings: LobbySettings? = LobbySettings(tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH,
            LobbyMapId("map")), AiDifficulty.EASY, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false)
        var support = LobbyOperationKind.entries.toSet()
        var catalogReads = 0
        var nextAi = 20L
        var beforeGuard: (() -> Unit)? = null
        var onAction: ((LobbyAction) -> OperationResult?)? = null
        var afterAction: (() -> Unit)? = null
        var retainKickedRow = false
        var reportUnavailable = false
        var scopeUnavailable = false
        var observedPlanCoordinator: RoomAutomationCoordinator? = null
        val actions = mutableListOf<LobbyAction>()
        val kicks = mutableListOf<PlayerKickRequest>()
        val observation = object : MatchObservation by game {
            override fun snapshot() = raw()
            override fun lobbyCatalog(): LobbyCatalog? { catalogReads++; return game.catalog }
        }
        var rawTransform: (MatchSnapshot) -> MatchSnapshot = { it }
        fun raw() = rawTransform(game.snapshot().copy(lobbySettings = settings, teamsLocked = lock, lobbyRules = rules))
        fun scope() = MessageScope(game.report().sessionId.value, game.messageInstanceId, game.generation.value, RoomPhase.LOBBY)
        private fun stale() = OperationResult.Rejected(RejectReason.INVALID_STATE,
            OperationRejectionDetail(OperationFailureCode.STALE_FACTS, "test-guard", mapOf(EXECUTION_NOT_STARTED to "true")))
        val room = object : RoomControl by game {
            override fun messageSnapshot(): MessageRoomSnapshot? = if (scopeUnavailable) null else game.messageSnapshot()
            override fun lobbyOperationSupport() = support
            override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult {
                beforeGuard?.invoke()
                if (expected != LobbyFactsProjector.precondition(scope(), raw())) return stale()
                actions += request.action
                onAction?.invoke(request.action)?.let { return it }
                apply(request.action)
                afterAction?.invoke()
                return OperationResult.Accepted
            }
            override fun kickGuardedPlayer(request: PlayerKickRequest, expected: LobbyWritePrecondition): OperationResult {
                beforeGuard?.invoke()
                if (expected != LobbyFactsProjector.precondition(scope(), raw())) return stale()
                kicks += request
                game.players = if (retainKickedRow) game.players.map {
                    if (it.id == request.target) it.copy(connected = false, remoteHuman = false) else it
                } else game.players.filterNot { it.id == request.target }
                afterAction?.invoke()
                return OperationResult.Accepted
            }
        }
        val session = GameSession(game.ports().copy(room = room, observation = observation,
            lifecycle = object : HostLifecycle by game {
                override fun report(): EngineReport {
                    if (reportUnavailable) error("report temporarily unavailable")
                    return game.report()
                }
            }), startGuard = { start ->
                // Allows deterministic tests to exercise actual manual/native GameSession.start entry points
                // against the injected clock-coordinator, while production uses session.automationCoordinator.
                val blocked = observedPlanCoordinator?.startBlock(game.report())
                if (blocked == null) start() else OperationResult.Rejected(RejectReason.INVALID_STATE,
                    OperationRejectionDetail(OperationFailureCode.STALE_FACTS, "test-pending-plan",
                        mapOf(EXECUTION_NOT_STARTED to "true", "coordination" to blocked)))
            })
        val coordinator get() = session.automationCoordinator
        init { coordinator.configure(selection) }
        fun adapter(owner: String = "writer") = PluginRoomAutomationAdapter(owner, session) { true }
        fun run(vararg adapters: PluginRoomAutomationAdapter) {
            coordinator.begin(raw())
            try { adapters.forEach { it.observe(raw()) }; coordinator.executeLobby(); coordinator.executeLifecycle() }
            finally { if (!coordinator.idle) coordinator.abort() }
        }
        fun ai(id: String = "ai", slot: Int = 1, join: Long = 2) = PlayerView(PlayerId(id), game.generation,
            slot, true, false, join, team = LobbyTeam.Fixed(1), ai = true, spectator = false)
        private fun apply(action: LobbyAction) {
            when (action) {
                is LobbyAction.SetTeam -> game.players = game.players.map { if (it.id == action.player) it.copy(team = action.team) else it }
                is LobbyAction.MovePlayer -> game.players = game.players.map {
                    val slot = (action.position as? LobbyPosition.Slot)?.index
                    if (it.id != action.player) it else it.copy(slot = slot ?: 20,
                        spectator = slot == null,
                        team = when {
                            slot == null -> null
                            rules?.fixedTeams == true -> LobbyTeam.Fixed(slot % 2)
                            action.team != null -> action.team
                            it.spectator == true -> LobbyTeam.Fixed(slot % 2)
                            else -> it.team
                        })
                }
                is LobbyAction.UpdateSettings -> {
                    val p = action.patch
                    lock = p.teamsLocked ?: lock
                    rules = rules?.let { it.copy(fixedTeams = p.fixedTeams ?: it.fixedTeams, allowSpectators = p.allowSpectators ?: it.allowSpectators) }
                    settings = settings?.let { it.copy(map = p.map ?: it.map, noNukes = p.noNukes ?: it.noNukes,
                        sharedControl = p.sharedControl ?: it.sharedControl, incomeMultiplier = p.incomeMultiplier ?: it.incomeMultiplier) }
                }
                LobbyAction.AddAi -> {
                    val n = nextAi++
                    val slot = (0 until requireNotNull(rules?.capacity)).first { next -> game.players.none { it.slot == next } }
                    game.players = game.players + ai("new-$n", slot, n)
                }
                is LobbyAction.RemoveAi -> game.players = game.players.filterNot { it.id == action.target.player }
                is LobbyAction.SwapPlayers -> game.players = game.players.map {
                    when (it.id) { action.first.player -> it.copy(slot = action.second.slot)
                        action.second.player -> it.copy(slot = action.first.slot); else -> it }
                }
                is LobbyAction.RemovePlayer -> error("No generic removal allowed")
            }
        }
    }

    private fun state(adapter: PluginRoomAutomationAdapter, snapshot: AutomationSnapshot) =
        (adapter.lobbyAutomation.snapshot(snapshot) as LobbyStateResult.Available).state
    private fun accepted(value: LobbyPlanSubmission) = (value as LobbyPlanSubmission.Accepted).id
    private fun result(adapter: PluginRoomAutomationAdapter, id: LobbyOperationId) =
        (adapter.lobbyAutomation.operation(id) as LobbyPlanLookup.Available).operation

    @Test fun identicalKeyReturnsOriginalIdEvenAfterRevisionAdvancesAndQueriesNeverDrain() {
        val f = Fixture(); val a = f.adapter(); var original: LobbyPlan? = null; var id: LobbyOperationId? = null
        var oldRevision = -1L
        a.subscribe { snap ->
            val facts = state(a, snap)
            if (original == null) {
                oldRevision = facts.revision
                original = LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(facts.members.single().ref, 1)))
                id = accepted(a.lobbyAutomation.submit(snap, "team", requireNotNull(original)))
                val replay = a.lobbyAutomation.submit(snap, "team", requireNotNull(original)) as LobbyPlanSubmission.Accepted
                assertEquals(id, replay.id); assertTrue(replay.duplicate)
                assertEquals(LobbyPlanCode.CONFLICT, (a.lobbyAutomation.submit(snap, "team",
                    LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(facts.members.single().ref, 2)))) as LobbyPlanSubmission.Rejected).reason)
                assertEquals(LobbyPlanStatus.PENDING, result(a, requireNotNull(id)).status)
            } else {
                assertTrue(facts.revision > oldRevision)
                assertEquals(id, accepted(a.lobbyAutomation.submit(snap, "team", requireNotNull(original))))
            }
        }
        f.run(a); f.run(a)
        repeat(3) { assertEquals(LobbyPlanStatus.CONFIRMED, result(a, requireNotNull(id)).status) }
        assertEquals(1, f.actions.size)
        assertTrue(a.drainExecutions().results.isEmpty(), "API11 queries must not consume or extend API10 receipts")
    }

    @Test fun cancellationBeforeExecutionIsIdempotentAndCannotRecreateWithSameKey() {
        val f = Fixture(); val a = f.adapter(); var id: LobbyOperationId? = null
        a.subscribe { snap ->
            val facts = state(a, snap); val p = LobbyPlan(facts.revision, listOf(LobbyChange.AddAi))
            id = accepted(a.lobbyAutomation.submit(snap, "cancel", p))
            repeat(2) { assertTrue(a.lobbyAutomation.cancel(requireNotNull(id)) is LobbyCancelResult.Cancelled) }
            assertEquals(id, accepted(a.lobbyAutomation.submit(snap, "cancel", p)))
        }
        f.run(a)
        assertTrue(f.actions.isEmpty()); assertEquals(LobbyPlanStatus.CANCELLED, result(a, requireNotNull(id)).status)
    }

    @Test fun cancellationDuringExecutionCancelsOnlyFollowingItems() {
        val f = Fixture(); val a = f.adapter(); var id: LobbyOperationId? = null
        f.afterAction = { a.lobbyAutomation.cancel(requireNotNull(id)) }
        a.subscribe { snap ->
            val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "partial-cancel", LobbyPlan(facts.revision,
                listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi))))
        }
        f.run(a)
        val r = result(a, requireNotNull(id))
        assertEquals(LobbyPlanStatus.PARTIAL, r.status)
        assertEquals(listOf(LobbyChangeStatus.CONFIRMED, LobbyChangeStatus.CANCELLED), r.changes.map { it.status })
        assertEquals(1, f.actions.size)
        assertEquals(LobbyPlanCode.ALREADY_COMPLETE, (a.lobbyAutomation.cancel(requireNotNull(id)) as LobbyCancelResult.Rejected).reason)
    }

    @Test fun oldJoinReferenceAndUnauthorizedMixedDomainRejectBeforeAnyKeyOrQueueEntry() {
        val f = Fixture(RoomWriteSelection("writer", "settings", "writer", "moderator")); val a = f.adapter()
        a.subscribe { snap ->
            val facts = state(a, snap); val ref = facts.members.single().ref
            assertEquals(LobbyPlanCode.STALE, (a.lobbyAutomation.submit(snap, "same",
                LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(ref.copy(joinSequence = 99), 1)))) as LobbyPlanSubmission.Rejected).reason)
            assertEquals(LobbyPlanCode.NOT_ALLOWED, (a.lobbyAutomation.submit(snap, "mixed", LobbyPlan(facts.revision,
                listOf(LobbyChange.SetTeam(ref, 1), LobbyChange.SettingsPatch(noNukes = true)))) as LobbyPlanSubmission.Rejected).reason)
            assertEquals(0, f.coordinator.diagnosticSnapshot().pending)
            assertEquals(0, f.coordinator.diagnosticSnapshot().retainedKeys)
            assertTrue(a.lobbyAutomation.submit(snap, "same", LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(ref, 1)))) is LobbyPlanSubmission.Accepted)
        }
        f.run(a); assertEquals(1, f.actions.size)
    }

    @Test fun partialUnknownBlocksRemainingItemsOtherWritersNewKeysAndStartButNotNextGeneration() {
        val f = Fixture(); val a = f.adapter(); val starter = f.adapter("starter")
        var id: LobbyOperationId? = null; var attempt = 0
        f.onAction = { if (f.actions.size == 2) OperationResult.Accepted else null }
        a.subscribe { snap ->
            val facts = state(a, snap)
            val plan = LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(facts.members.single().ref, 1),
                LobbyChange.AddAi, LobbyChange.SettingsPatch(noNukes = true)))
            if (attempt++ == 0) id = accepted(a.lobbyAutomation.submit(snap, "uncertain", plan))
            else assertEquals(LobbyPlanCode.SCOPE_UNCERTAIN,
                (a.lobbyAutomation.submit(snap, "new-key", plan) as LobbyPlanSubmission.Rejected).reason)
        }
        starter.subscribe { if (attempt == 1) assertEquals(RoomStartResult.ACCEPTED, starter.requestStart(it)) }
        f.run(a, starter)
        val r = result(a, requireNotNull(id))
        assertEquals(LobbyPlanStatus.UNKNOWN, r.status)
        assertEquals(listOf(LobbyChangeStatus.CONFIRMED, LobbyChangeStatus.UNKNOWN, LobbyChangeStatus.REJECTED), r.changes.map { it.status })
        assertTrue(r.changes[1].affectedMembers.isEmpty())
        f.run(a)
        assertEquals(2, f.actions.size); assertEquals(0, f.game.startCalls)
        assertTrue(f.coordinator.diagnosticSnapshot().unknownScope)
        f.game.messageInstanceId = "changed-instance"; f.run(a)
        assertTrue(f.coordinator.diagnosticSnapshot().unknownScope, "instance-only change cannot resurrect uncertain generation")
        f.game.generation = MatchGeneration(2); f.game.players = f.game.players.map { it.copy(generation = f.game.generation) }
        f.coordinator.begin(f.raw()); f.coordinator.executeLobby(); f.coordinator.executeLifecycle()
        assertFalse(f.coordinator.diagnosticSnapshot().unknownScope)
    }

    @Test fun rejectedSecondItemStopsPlanWithoutRollbackOrUnknown() {
        val f = Fixture(); val a = f.adapter(); var id: LobbyOperationId? = null
        f.onAction = { if (f.actions.size == 2) OperationResult.Rejected(RejectReason.UNSUPPORTED) else null }
        a.subscribe { snap -> val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "partial", LobbyPlan(facts.revision,
                listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi, LobbyChange.AddAi)))) }
        f.run(a)
        assertEquals(LobbyPlanStatus.PARTIAL, result(a, requireNotNull(id)).status)
        assertEquals(LobbyTeam.Fixed(1), f.game.players.single().team)
        assertEquals(2, f.actions.size); assertFalse(f.coordinator.diagnosticSnapshot().unknownScope)
    }

    @Test fun twoAiCreationsReturnOnlyActuallyObservedNewReferences() {
        val f = Fixture(); val a = f.adapter(); var id: LobbyOperationId? = null
        a.subscribe { snap -> val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "add-two", LobbyPlan(facts.revision,
                listOf(LobbyChange.AddAi, LobbyChange.AddAi)))) }
        f.run(a)
        val r = result(a, requireNotNull(id)); assertEquals(LobbyPlanStatus.CONFIRMED, r.status)
        val refs = r.changes.flatMap { it.affectedMembers }; assertEquals(2, refs.size); assertEquals(2, refs.distinct().size)
        refs.forEach { ref -> assertTrue(f.game.players.any { it.id.value == ref.id && it.joinSequence == ref.joinSequence && it.slot == ref.slot && it.ai == true }) }
        assertThrows(UnsupportedOperationException::class.java) { (r.changes.first().affectedMembers as MutableList<*>).clear() }
    }

    @Test fun samePlanAdvancesRefsAfterConfirmedMoveAndExplicitSwap() {
        val f = Fixture(); f.game.players += f.ai(); val a = f.adapter(); var id: LobbyOperationId? = null
        a.subscribe { snap -> val facts = state(a, snap); val one = facts.members.first().ref; val ai = facts.members.last().ref
            id = accepted(a.lobbyAutomation.submit(snap, "chain", LobbyPlan(facts.revision,
                listOf(LobbyChange.Move(one, 3), LobbyChange.SetTeam(one, 2), LobbyChange.SwapPlayers(one, ai), LobbyChange.RemoveAi(ai))))) }
        f.run(a)
        assertEquals(LobbyPlanStatus.CONFIRMED, result(a, requireNotNull(id)).status)
        assertEquals(1, f.game.players.size); assertEquals(1, f.game.players.single().slot)
        val set = f.actions[1] as LobbyAction.SetTeam; assertEquals(3, set.expectedSlot)
        val remove = f.actions.last() as LobbyAction.RemoveAi; assertEquals(3, remove.target.slot)
    }

    @Test fun fixedTeamsCanBeDisabledEarlierInSamePlanButNeverIgnored() {
        val f = Fixture(); f.rules = f.rules?.copy(fixedTeams = true); f.game.players += f.ai(); val a = f.adapter()
        a.subscribe { snap -> val facts = state(a, snap); val swap = LobbyChange.SwapPlayers(facts.members[0].ref, facts.members[1].ref)
            assertEquals(LobbyPlanCode.CONFLICT, (a.lobbyAutomation.submit(snap, "fixed", LobbyPlan(facts.revision,
                listOf(swap))) as LobbyPlanSubmission.Rejected).reason)
            assertTrue(a.lobbyAutomation.submit(snap, "unlock", LobbyPlan(facts.revision,
                listOf(LobbyChange.SettingsPatch(fixedTeams = false), swap))) is LobbyPlanSubmission.Accepted)
        }
        f.run(a); assertEquals(2, f.actions.size); assertEquals(false, f.rules?.fixedTeams)
    }

    @Test fun aiMissingOrReplacedByHumanNeverFallsThroughToRemovePlayer() {
        for (mutation in listOf<(Fixture) -> Unit>(
            { it.game.players = it.game.players.filterNot { p -> p.ai == true } },
            { it.game.players = it.game.players.map { p -> if (p.ai == true) p.copy(ai = false, remoteHuman = true) else p } },
        )) {
            val f = Fixture(); f.game.players += f.ai(); val a = f.adapter(); var id: LobbyOperationId? = null
            a.subscribe { snap -> val facts = state(a, snap)
                id = accepted(a.lobbyAutomation.submit(snap, "remove", LobbyPlan(facts.revision,
                    listOf(LobbyChange.RemoveAi(facts.members.last().ref))))) }
            f.beforeGuard = { mutation(f) }
            f.run(a)
            assertTrue(f.actions.isEmpty()); assertEquals(LobbyPlanStatus.REJECTED, result(a, requireNotNull(id)).status)
            assertFalse(f.coordinator.diagnosticSnapshot().unknownScope)
        }
    }

    @Test fun kickRefCannotTargetANewConnectionAndSwapRejectsChangedOccupancyAtFinalGuard() {
        val f = Fixture(); f.game.players += f.ai(); val a = f.adapter(); var id: LobbyOperationId? = null
        a.subscribe { snap -> val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "kick", LobbyPlan(facts.revision,
                listOf(LobbyChange.KickPlayer(facts.members.first().ref))))) }
        f.beforeGuard = { f.game.players = f.game.players.map { if (it.remoteHuman) it.copy(joinSequence = 500) else it } }
        f.run(a); assertTrue(f.kicks.isEmpty()); assertEquals(LobbyPlanStatus.REJECTED, result(a, requireNotNull(id)).status)
        val g = Fixture(); g.game.players += g.ai(); val b = g.adapter()
        b.subscribe { snap -> val facts = state(b, snap)
            id = accepted(b.lobbyAutomation.submit(snap, "swap", LobbyPlan(facts.revision,
                listOf(LobbyChange.SwapPlayers(facts.members[0].ref, facts.members[1].ref))))) }
        g.beforeGuard = { g.game.players = g.game.players.map { if (it.ai == true) it.copy(slot = 4) else it } }
        g.run(b); assertTrue(g.actions.isEmpty()); assertEquals(LobbyPlanStatus.REJECTED, result(b, requireNotNull(id)).status)
    }

    @Test fun externalChangeBetweenStepsIsNotAdoptedAsThePlansOwnExpectedState() {
        val f = Fixture(); val a = f.adapter(); var id: LobbyOperationId? = null
        f.afterAction = { f.game.players += f.ai("outside", 4, 500) }
        a.subscribe { snap -> val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "external", LobbyPlan(facts.revision,
                listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi)))) }
        f.run(a)
        assertEquals(LobbyPlanStatus.UNKNOWN, result(a, requireNotNull(id)).status); assertEquals(1, f.actions.size)
    }

    @Test fun unsupportedCatalogAndMapCombinationRejectWholePlanAndReadsNeverScan() {
        val f = Fixture(); val a = f.adapter()
        f.support = emptySet()
        a.subscribe { snap -> val facts = state(a, snap)
            assertTrue(facts.supportedOperations.isEmpty()); assertNull(facts.catalog)
            assertEquals(LobbyPlanCode.UNSUPPORTED, (a.lobbyAutomation.submit(snap, "no", LobbyPlan(facts.revision,
                listOf(LobbyChange.AddAi))) as LobbyPlanSubmission.Rejected).reason) }
        f.run(a); assertEquals(0, f.catalogReads); assertTrue(f.actions.isEmpty())
        val g = Fixture(); val b = g.adapter()
        b.subscribe { snap -> val facts = state(b, snap)
            assertEquals(LobbyPlanCode.UNSUPPORTED, (b.lobbyAutomation.submit(snap, "map-mixed", LobbyPlan(facts.revision,
                listOf(LobbyChange.SettingsPatch(map = tserver.api.LobbyMapSelection(tserver.api.LobbyMapType.SKIRMISH, "map"), noNukes = true)))) as LobbyPlanSubmission.Rejected).reason)
            assertEquals(LobbyPlanCode.FACTS_UNAVAILABLE, (b.lobbyAutomation.submit(snap, "unknown-units", LobbyPlan(facts.revision,
                listOf(LobbyChange.SettingsPatch(startingUnits = "1")))) as LobbyPlanSubmission.Rejected).reason)
        }
        g.run(b); assertTrue(g.actions.isEmpty()); assertEquals(0, g.catalogReads)
    }

    @Test fun factsAreDetachedRevisionStableAndLateCallbacksDoNotBorrowAuthority() {
        val f = Fixture(); val a = f.adapter(); var retained: AutomationSnapshot? = null; var frozen: LobbyState? = null
        val revisions = mutableListOf<Long>()
        a.subscribe { snap ->
            retained = snap; val first = state(a, snap); val second = state(a, snap)
            assertEquals(first.revision, second.revision); revisions += first.revision
            if (frozen == null) frozen = first
            assertThrows(UnsupportedOperationException::class.java) { (first.members as MutableList<*>).clear() }
        }
        f.run(a); f.run(a); assertEquals(revisions[0], revisions[1])
        f.game.players = f.game.players.map { it.copy(team = LobbyTeam.Fixed(2)) }; f.run(a)
        assertTrue(revisions.last() > revisions.first()); assertEquals(0, frozen?.members?.single()?.team)
        assertEquals(LobbyPlanCode.STALE, (a.lobbyAutomation.snapshot(requireNotNull(retained)) as LobbyStateResult.Rejected).reason)
        assertEquals(LobbyPlanCode.STALE, (a.lobbyAutomation.submit(requireNotNull(retained), "late",
            LobbyPlan(revisions.last(), listOf(LobbyChange.AddAi))) as LobbyPlanSubmission.Rejected).reason)
    }

    @Test fun boundedQueueChecksWholePlanAndDoesNotConsumeRejectedKeys() {
        val f = Fixture(); val c = RoomAutomationCoordinator(f.session, RoomWriteSelection(members = "writer"), maxRequests = 3,
            perLeaseRequests = 3, maxOperations = 8, maxKeys = 8)
        val lease = c.lease("writer") { true }; val scope = f.scope()
        c.begin(f.raw())
        val facts = (c.snapshot(lease, scope) as LobbyStateResult.Available).state
        assertEquals(LobbyPlanCode.QUEUE_FULL, (c.submitPlan(lease, scope, "too-many",
            LobbyPlan(facts.revision, List(4) { LobbyChange.AddAi })) { true } as LobbyPlanSubmission.Rejected).reason)
        assertEquals(0, c.diagnosticSnapshot().pending); assertEquals(0, c.diagnosticSnapshot().retainedKeys)
        c.abort()
    }

    @Test fun keysNeverEvictWithinScopeAndOldScopeResultsHaveAnExplicitBoundedWindow() {
        val f = Fixture(); val c = RoomAutomationCoordinator(f.session, RoomWriteSelection(members = "writer"), maxOperations = 1, maxKeys = 1)
        val lease = c.lease("writer") { true }; val scope = f.scope()
        c.begin(f.raw()); val rev = (c.snapshot(lease, scope) as LobbyStateResult.Available).state.revision
        val plan = LobbyPlan(rev, listOf(LobbyChange.AddAi)); val id = accepted(c.submitPlan(lease, scope, "first", plan) { true })
        c.cancel(lease, id); c.executeLobby(); c.executeLifecycle()
        c.begin(f.raw()); c.snapshot(lease, scope)
        assertEquals(id, accepted(c.submitPlan(lease, scope, "first", plan) { true }))
        assertEquals(LobbyPlanCode.KEY_CAPACITY, (c.submitPlan(lease, scope, "new", plan) { true } as LobbyPlanSubmission.Rejected).reason)
        c.abort()
        f.game.generation = MatchGeneration(2); f.game.players = f.game.players.map { it.copy(generation = f.game.generation) }
        val next = f.scope(); c.begin(f.raw()); val nextRev = (c.snapshot(lease, next) as LobbyStateResult.Available).state.revision
        assertTrue(c.submitPlan(lease, next, "new", LobbyPlan(nextRev, listOf(LobbyChange.AddAi))) { true } is LobbyPlanSubmission.Accepted)
        assertEquals(LobbyPlanCode.NOT_FOUND, (c.operation(lease, id) as LobbyPlanLookup.Rejected).reason)
        c.abort()
    }

    @Test fun onePlansConfirmedMoveCannotSilentlyAdvanceAnotherPlansOriginalReference() {
        val f = Fixture(); val a = f.adapter(); var first: LobbyOperationId? = null; var second: LobbyOperationId? = null
        a.subscribe { snap -> val facts = state(a, snap); val ref = facts.members.single().ref
            first = accepted(a.lobbyAutomation.submit(snap, "first-plan", LobbyPlan(facts.revision, listOf(LobbyChange.Move(ref, 3)))))
            second = accepted(a.lobbyAutomation.submit(snap, "second-plan", LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(ref, 2)))))
        }
        f.run(a)
        assertEquals(LobbyPlanStatus.CONFIRMED, result(a, requireNotNull(first)).status)
        val rejected = result(a, requireNotNull(second))
        assertEquals(LobbyPlanStatus.REJECTED, rejected.status)
        assertEquals("PLAN_PRECONDITION_CHANGED", rejected.changes.single().code)
        assertEquals(1, f.actions.size); assertEquals(LobbyTeam.Fixed(0), f.game.players.single().team)
    }

    @Test fun historyCapacityNeverSilentlyDropsCurrentGenerationIdempotencyEvidence() {
        val f = Fixture(); val c = RoomAutomationCoordinator(f.session, RoomWriteSelection(members = "writer"), maxOperations = 1, maxKeys = 10)
        val lease = c.lease("writer") { true }; c.begin(f.raw())
        val rev = (c.snapshot(lease, f.scope()) as LobbyStateResult.Available).state.revision
        val plan = LobbyPlan(rev, listOf(LobbyChange.AddAi))
        val id = accepted(c.submitPlan(lease, f.scope(), "first", plan) { true }); c.cancel(lease, id)
        assertEquals(LobbyPlanCode.HISTORY_FULL, (c.submitPlan(lease, f.scope(), "other", plan) { true } as LobbyPlanSubmission.Rejected).reason)
        assertEquals(id, accepted(c.submitPlan(lease, f.scope(), "first", plan) { true }))
        assertEquals(1, c.diagnosticSnapshot().retainedKeys); c.abort()
    }

    @Test fun itemLimitIsCountedNotPlansAndAllDomainOwnersAreCheckedBeforeAdmission() {
        val f = Fixture(); val c = RoomAutomationCoordinator(f.session, RoomWriteSelection(members = "writer"))
        val lease = c.lease("writer") { true }; c.begin(f.raw())
        val state = (c.snapshot(lease, f.scope()) as LobbyStateResult.Available).state
        // Repeated no-op settings cannot hide under a single plan queue entry; each item consumes one slot.
        val teams = RoomAutomationCoordinator(f.session, RoomWriteSelection(teams = "writer"), perLeaseRequests = 128)
        val teamLease = teams.lease("writer") { true }; teams.begin(f.raw())
        val rev = (teams.snapshot(teamLease, f.scope()) as LobbyStateResult.Available).state.revision
        val plan = LobbyPlan(rev, List(32) { LobbyChange.SetTeam(state.members.single().ref, 0) })
        repeat(4) { assertTrue(teams.submitPlan(teamLease, f.scope(), "p-$it", plan) { true } is LobbyPlanSubmission.Accepted) }
        assertEquals(128, teams.diagnosticSnapshot().pending)
        assertEquals(LobbyPlanCode.QUEUE_FULL, (teams.submitPlan(teamLease, f.scope(), "overflow", plan) { true } as LobbyPlanSubmission.Rejected).reason)
        teams.abort(); c.abort()
    }

    @Test fun readWithUnknownRulesIsAvailableButPlanCannotPretendGuardReady() {
        val f = Fixture(); f.rules = null; f.settings = null; f.lock = null; val a = f.adapter()
        a.subscribe { snap -> val facts = state(a, snap)
            assertNull(facts.settings.fixedTeams); assertNull(facts.settings.map)
            assertEquals(LobbyPlanCode.FACTS_UNAVAILABLE, (a.lobbyAutomation.submit(snap, "unknown", LobbyPlan(facts.revision,
                listOf(LobbyChange.AddAi))) as LobbyPlanSubmission.Rejected).reason)
        }
        f.run(a); assertTrue(f.actions.isEmpty())
    }

    @Test fun kickUsesDedicatedModerationDomainAndOnlyObservedDisconnectedTargetIsConfirmed() {
        val f = Fixture(RoomWriteSelection(moderation = "moderator")); val a = f.adapter("moderator"); var id: LobbyOperationId? = null
        a.subscribe { snap -> val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "kick", LobbyPlan(facts.revision,
                listOf(LobbyChange.KickPlayer(facts.members.single().ref, "bounded reason"))))) }
        f.run(a)
        assertEquals(LobbyPlanStatus.CONFIRMED, result(a, requireNotNull(id)).status)
        assertEquals(1, f.kicks.size); assertTrue(f.actions.isEmpty()); assertTrue(f.game.players.isEmpty())
        assertEquals("one", result(a, requireNotNull(id)).changes.single().affectedMembers.single().id)
    }

    @Test fun wrongThreadLookupAndRevokedSubscriptionCannotBorrowPlanAuthority() {
        val f = Fixture(); val a = f.adapter(); var id: LobbyOperationId? = null; var registration: Registration? = null
        registration = a.subscribe { snap -> val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "revoke", LobbyPlan(facts.revision, listOf(LobbyChange.AddAi))))
            val lookup = java.util.concurrent.atomic.AtomicReference<LobbyPlanLookup>()
            Thread { lookup.set(a.lobbyAutomation.operation(requireNotNull(id))) }.apply { start(); join() }
            assertEquals(LobbyPlanCode.STALE, (lookup.get() as LobbyPlanLookup.Rejected).reason)
            requireNotNull(registration).close(); a.subscribe { }
        }
        f.run(a)
        assertEquals(LobbyPlanStatus.REJECTED, result(a, requireNotNull(id)).status); assertTrue(f.actions.isEmpty())
        a.close(); assertEquals(LobbyPlanCode.OWNER_CLOSED, (a.lobbyAutomation.operation(requireNotNull(id)) as LobbyPlanLookup.Rejected).reason)
    }
    @Test fun cancellingTheOnlyAlreadyExecutingItemDoesNotClaimItWasCancelled() {
        val f = Fixture(); val a = f.adapter(); var id: LobbyOperationId? = null
        f.afterAction = { assertEquals(LobbyPlanCode.CONFLICT,
            (a.lobbyAutomation.cancel(requireNotNull(id)) as LobbyCancelResult.Rejected).reason) }
        a.subscribe { snap -> val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "executing", LobbyPlan(facts.revision, listOf(LobbyChange.AddAi)))) }
        f.run(a); assertEquals(LobbyPlanStatus.CONFIRMED, result(a, requireNotNull(id)).status)
    }

    @Test fun disconnectedKickRowMayLoseRemoteHumanWithoutLosingItsIdentityOrTypeGuard() {
        val f = Fixture(); val a = f.adapter(); f.retainKickedRow = true; var id: LobbyOperationId? = null
        a.subscribe { snap -> val facts = state(a, snap)
            id = accepted(a.lobbyAutomation.submit(snap, "retained-kick", LobbyPlan(facts.revision,
                listOf(LobbyChange.KickPlayer(facts.members.single().ref))))) }
        f.run(a)
        assertEquals(LobbyPlanStatus.CONFIRMED, result(a, requireNotNull(id)).status)
        val target = f.game.players.single(); assertFalse(target.connected); assertFalse(target.remoteHuman)
        assertFalse(f.coordinator.diagnosticSnapshot().unknownScope)
    }

    @Test fun disconnectedKickRowStillRejectsJoinSlotTypeTeamAndOtherFactChanges() {
        for (mutation in listOf<(Fixture) -> Unit>(
            { f -> f.game.players = f.game.players.map { it.copy(joinSequence = 777) } },
            { f -> f.game.players = f.game.players.map { it.copy(slot = 6) } },
            { f -> f.game.players = f.game.players.map { it.copy(ai = true) } },
            { f -> f.game.players = f.game.players.map { it.copy(team = LobbyTeam.Fixed(5)) } },
            { f -> f.game.players += f.ai("external", 5, 900) },
            { f -> f.rules = f.rules?.copy(allowSpectators = false) },
        )) {
            val f = Fixture(); val a = f.adapter(); f.retainKickedRow = true; var id: LobbyOperationId? = null
            f.afterAction = { mutation(f) }
            a.subscribe { snap -> val facts = state(a, snap)
                id = accepted(a.lobbyAutomation.submit(snap, "kick-mutated", LobbyPlan(facts.revision,
                    listOf(LobbyChange.KickPlayer(facts.members.single().ref))))) }
            f.run(a); assertEquals(LobbyPlanStatus.UNKNOWN, result(a, requireNotNull(id)).status)
            assertTrue(f.coordinator.diagnosticSnapshot().unknownScope)
        }
    }

    @Test fun legacyFixedTeamMoveRejectsIncompatibleTeamBeforeExecutionButCompatibleTeamStillWorks() {
        val f = Fixture(); f.rules = f.rules?.copy(fixedTeams = true); val a = f.adapter()
        a.subscribe { snap ->
            assertEquals(LobbyAutomationResult.CONFLICT, a.lobbyAutomation.movePlayer(snap, "one", 3, team = 8))
            assertEquals(LobbyAutomationResult.CONFLICT, a.lobbyAutomation.setTeam(snap, "one", 8))
            assertEquals(0, f.coordinator.diagnosticSnapshot().pending)
            assertEquals(LobbyAutomationResult.ACCEPTED, a.lobbyAutomation.movePlayer(snap, "one", 3, team = 1))
        }
        f.run(a)
        assertEquals(1, f.actions.size); assertEquals(LobbyTeam.Fixed(1), f.game.players.single().team)
        assertEquals(AutomationExecutionState.CONFIRMED, a.drainExecutions().results.single().state)
        assertFalse(f.coordinator.diagnosticSnapshot().unknownScope)
    }

    @Test fun legacyMoveRechecksFixedTeamRuleAfterEarlierConfirmedSettingsWrite() {
        val f = Fixture(); val a = f.adapter()
        a.subscribe { snap -> val facts = state(a, snap)
            accepted(a.lobbyAutomation.submit(snap, "fix-teams", LobbyPlan(facts.revision,
                listOf(LobbyChange.SettingsPatch(fixedTeams = true)))))
            assertEquals(LobbyAutomationResult.ACCEPTED, a.lobbyAutomation.movePlayer(snap, "one", 3, team = 8))
        }
        f.run(a)
        assertEquals(1, f.actions.size)
        assertEquals(AutomationExecutionState.REJECTED, a.drainExecutions().results.single().state)
        assertEquals(0, f.game.players.single().slot); assertFalse(f.coordinator.diagnosticSnapshot().unknownScope)
    }

    @Test fun spectatorReturnWithUnknownTeamThenExplicitSwapUsesDeterministicTeamAssignment() {
        val f = Fixture(); f.game.players = listOf(f.game.players.single().copy(slot = 20, spectator = true, team = null), f.ai())
        val a = f.adapter(); var id: LobbyOperationId? = null
        a.subscribe { snap -> val facts = state(a, snap); val spectator = facts.members[0].ref; val ai = facts.members[1].ref
            assertEquals(LobbyPlanCode.CONFLICT, (a.lobbyAutomation.submit(snap, "direct-spectator-swap", LobbyPlan(facts.revision,
                listOf(LobbyChange.SwapPlayers(spectator, ai)))) as LobbyPlanSubmission.Rejected).reason)
            id = accepted(a.lobbyAutomation.submit(snap, "return-swap", LobbyPlan(facts.revision,
                listOf(LobbyChange.Move(spectator, 3), LobbyChange.SwapPlayers(spectator, ai)))))
        }
        f.run(a)
        val r = result(a, requireNotNull(id)); assertEquals(LobbyPlanStatus.CONFIRMED, r.status)
        assertEquals(2, f.actions.size)
        assertEquals(listOf(1, 3), f.game.players.map { it.slot })
        assertEquals(listOf(LobbyTeam.Fixed(1), LobbyTeam.Fixed(1)), f.game.players.map { it.team })
        assertEquals(listOf(1, 3), r.changes[1].affectedMembers.map { it.slot })
    }

    private class ContinuationClock(var value: Long = 0, var incrementPerRead: Long = 0) {
        fun read(): Long = value.also { value += incrementPerRead }
    }

    private class ContinuedFixture(
        val f: Fixture = Fixture(),
        val clock: ContinuationClock = ContinuationClock(),
        maxRequests: Int = 256,
        perLeaseRequests: Int = 128,
    ) {
        var subscribed = true
        var active = true
        val c = RoomAutomationCoordinator(f.session, RoomWriteSelection("writer", "writer", "writer", "writer"),
            maxRequests = maxRequests, perLeaseRequests = perLeaseRequests,
            executionBudgetNanos = 100_000_000L, nanoTime = clock::read)
        val lease = c.lease("writer") { active }
        init { f.afterAction = { clock.value += 150_000_000L }; f.observedPlanCoordinator = c }
        fun begin(): LobbyState {
            c.begin(f.raw())
            return (c.snapshot(lease, f.scope()) as LobbyStateResult.Available).state
        }
        fun submit(key: String, plan: LobbyPlan): LobbyPlanSubmission = c.submitPlan(lease, f.scope(), key, plan) { subscribed }
        fun result(id: LobbyOperationId) = (c.operation(lease, id) as LobbyPlanLookup.Available).operation
        fun finish() { c.executeLobby(); c.executeLifecycle() }
    }

    @Test fun slowStepPausesOriginalIdAndNextBoundaryExecutesOnlyRemainingItem() {
        val t = ContinuedFixture(); val facts = t.begin(); val ref = facts.members.single().ref
        val plan = LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(ref, 1), LobbyChange.Move(ref, 3)))
        val id = accepted(t.submit("slow-two", plan))
        assertEquals(RoomStartResult.ACCEPTED, t.c.submitStart(t.lease, t.f.scope()) { true })
        t.c.executeLobby()
        val first = t.result(id)
        assertEquals(LobbyPlanStatus.RUNNING, first.status)
        assertEquals(listOf(LobbyChangeStatus.CONFIRMED, LobbyChangeStatus.PENDING), first.changes.map { it.status })
        assertEquals("EXECUTION_BUDGET_PAUSED", first.changes[1].code)
        assertEquals(1, t.f.actions.size)
        assertEquals("LOBBY_PLAN_PENDING", t.c.startBlock(t.f.game.report()))
        t.c.executeLifecycle()
        assertEquals(0, t.f.game.startCalls)
        assertEquals("LOBBY_PLAN_PENDING", t.lease.drain().results.single().code)
        assertEquals("LOBBY_PLAN_PENDING", t.c.startBlock(t.f.game.report()), "manual/server start shares this idle barrier")
        assertEquals(1, t.c.diagnosticSnapshot().pending)
        val next = t.begin(); assertTrue(next.revision > facts.revision)
        assertEquals(id, accepted(t.submit("slow-two", plan)), "replay must find the same ID even after revision advances")
        t.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, t.result(id).status)
        assertEquals(2, t.f.actions.size); assertEquals(3, t.f.game.players.single().slot)
        assertNull(t.c.startBlock(t.f.game.report())); assertEquals(0, t.c.diagnosticSnapshot().pending)
        assertTrue(t.lease.drain().results.isEmpty())
    }

    @Test fun firstValidPlanItemMakesProgressEvenWhenClockBudgetHasElapsedBeforeDispatch() {
        val clock = ContinuationClock(incrementPerRead = 150_000_000L)
        val t = ContinuedFixture(clock = clock); t.f.afterAction = null
        val facts = t.begin()
        val id = accepted(t.submit("no-starvation", LobbyPlan(facts.revision,
            List(32) { LobbyChange.SetTeam(facts.members.single().ref, 0) })))
        repeat(32) { turn ->
            if (turn > 0) t.begin()
            t.finish()
            assertEquals(turn + 1, t.f.actions.size, "one genuine execution opportunity per observation boundary")
            assertEquals(31 - turn, t.c.diagnosticSnapshot().pending)
        }
        assertEquals(LobbyPlanStatus.CONFIRMED, t.result(id).status)
    }

    @Test fun carryCountsAgainstWholePlanQueueAdmissionAndCannotBeBypassedByNewKeys() {
        val t = ContinuedFixture(maxRequests = 2, perLeaseRequests = 2); val first = t.begin()
        val id = accepted(t.submit("carry", LobbyPlan(first.revision, List(2) { LobbyChange.SetTeam(first.members.single().ref, 0) })))
        t.finish(); assertEquals(1, t.c.diagnosticSnapshot().pending)
        val next = t.begin(); val one = LobbyChange.SetTeam(next.members.single().ref, 0)
        assertEquals(LobbyPlanCode.QUEUE_FULL, (t.submit("overflow", LobbyPlan(next.revision, listOf(one, one))) as LobbyPlanSubmission.Rejected).reason)
        val appended = accepted(t.submit("fits", LobbyPlan(next.revision, listOf(one))))
        assertEquals(2, t.c.diagnosticSnapshot().pending)
        t.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, t.result(id).status)
        assertEquals(LobbyPlanStatus.PENDING, t.result(appended).status)
        t.begin(); t.finish(); assertEquals(LobbyPlanStatus.CONFIRMED, t.result(appended).status)
        assertEquals(3, t.f.actions.size)
    }

    @Test fun incomingPlansNeverOvertakeRetainedFifoUnderRepeatedBudgetExhaustion() {
        val t = ContinuedFixture(); val first = t.begin(); val ref = first.members.single().ref
        val head = accepted(t.submit("head", LobbyPlan(first.revision, List(3) { LobbyChange.SetTeam(ref, 0) })))
        t.finish()
        val appended = mutableListOf<LobbyOperationId>()
        repeat(2) { index ->
            val next = t.begin()
            appended += accepted(t.submit("new-$index", LobbyPlan(next.revision, listOf(LobbyChange.SettingsPatch(noNukes = false)))))
            t.finish()
            assertTrue(t.f.actions.all { it is LobbyAction.SetTeam })
            appended.forEach { assertEquals(LobbyPlanStatus.PENDING, t.result(it).status) }
        }
        assertEquals(LobbyPlanStatus.CONFIRMED, t.result(head).status)
        t.begin(); t.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, t.result(appended.first()).status)
        assertEquals(LobbyPlanStatus.PENDING, t.result(appended.last()).status)
        t.begin(); t.finish(); assertEquals(LobbyPlanStatus.CONFIRMED, t.result(appended.last()).status)
    }

    @Test fun sameOwnerLegacyWriteCannotOvertakeOrPoisonPausedPlan() {
        val t = ContinuedFixture(); val facts = t.begin(); val ref = facts.members.single().ref
        val id = accepted(t.submit("slow", LobbyPlan(facts.revision,
            listOf(LobbyChange.SetTeam(ref, 0), LobbyChange.SetTeam(ref, 1)))))
        assertEquals(LobbyAutomationResult.ACCEPTED, t.c.submitLobby(t.lease, t.f.scope(),
            LobbyAction.SetTeam(PlayerId(ref.id), LobbyTeam.Fixed(2), ref.slot)) { true })
        t.finish()
        assertEquals(LobbyChangeStatus.PENDING, t.result(id).changes[1].status)
        assertEquals("EXECUTION_BUDGET_EXCEEDED", t.lease.drain().results.single().code)
        t.begin(); t.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, t.result(id).status)
        assertEquals(LobbyTeam.Fixed(1), t.f.game.players.single().team); assertEquals(2, t.f.actions.size)
    }

    @Test fun cancellingCarryBetweenCallbacksKeepsConfirmedPrefixAndNeverResendsIt() {
        for (duringNextObserve in listOf(false, true)) {
            val t = ContinuedFixture(); val facts = t.begin(); val ref = facts.members.single().ref
            val plan = LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(ref, 1), LobbyChange.Move(ref, 3)))
            val id = accepted(t.submit("cancel-carry", plan)); t.finish()
            if (duringNextObserve) t.begin()
            val cancelled = t.c.cancel(t.lease, id) as LobbyCancelResult.Cancelled
            assertEquals(LobbyPlanStatus.PARTIAL, cancelled.operation.status)
            assertEquals(listOf(LobbyChangeStatus.CONFIRMED, LobbyChangeStatus.CANCELLED), cancelled.operation.changes.map { it.status })
            if (!duringNextObserve) t.begin()
            assertEquals(id, accepted(t.submit("cancel-carry", plan)))
            t.finish(); assertEquals(1, t.f.actions.size); assertNull(t.c.startBlock(t.f.game.report()))
        }
    }

    @Test fun abortOrSubscriptionRevocationTerminatesCarryWithoutRollback() {
        for (mode in listOf("abort", "subscription")) {
            val t = ContinuedFixture(); val facts = t.begin()
            val id = accepted(t.submit("stop-carry", LobbyPlan(facts.revision,
                listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi))))
            t.finish()
            if (mode == "abort") t.c.abort() else { t.subscribed = false; t.c.begin(t.f.raw()); t.finish() }
            val result = t.result(id)
            assertEquals(LobbyPlanStatus.PARTIAL, result.status)
            assertEquals(listOf(LobbyChangeStatus.CONFIRMED, LobbyChangeStatus.REJECTED), result.changes.map { it.status })
            assertEquals(1, t.f.actions.size); assertFalse(t.c.diagnosticSnapshot().unknownScope)
            assertEquals(0, t.c.diagnosticSnapshot().pending)
        }
    }

    @Test fun closingLeaseRemovesCarryAuthorityImmediately() {
        val t = ContinuedFixture(); val facts = t.begin()
        val id = accepted(t.submit("close-carry", LobbyPlan(facts.revision,
            listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi))))
        t.finish(); t.lease.revoke()
        assertEquals(0, t.c.diagnosticSnapshot().pending)
        assertEquals(LobbyPlanCode.OWNER_CLOSED, (t.c.operation(t.lease, id) as LobbyPlanLookup.Rejected).reason)
        t.c.begin(t.f.raw()); t.finish(); assertEquals(1, t.f.actions.size)
        assertNull(t.c.startBlock(t.f.game.report()))
    }

    @Test fun carryScopePhaseAndReturnGenerationChangesTerminatePendingTail() {
        for (change in listOf("instance", "generation", "match", "closed")) {
            val t = ContinuedFixture(); val facts = t.begin()
            val id = accepted(t.submit("scope-carry", LobbyPlan(facts.revision,
                listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi))))
            t.finish()
            when (change) {
                "instance" -> t.f.game.messageInstanceId = "new-instance"
                "generation" -> {
                    t.f.game.generation = MatchGeneration(2)
                    t.f.game.players = t.f.game.players.map { it.copy(generation = t.f.game.generation) }
                }
                "match" -> t.f.game.phase = EnginePhase.IN_MATCH
                "closed" -> t.f.game.phase = EnginePhase.DESTROYED
            }
            t.c.begin(t.f.raw()); t.finish()
            assertEquals(LobbyPlanStatus.PARTIAL, t.result(id).status)
            assertEquals(1, t.f.actions.size); assertEquals(0, t.c.diagnosticSnapshot().pending)
            assertFalse(t.c.diagnosticSnapshot().unknownScope)
        }
    }

    @Test fun knownPendingCloseInterruptsCarryBeforeDispatchRatherThanInventingUnknownEffect() {
        val t = ContinuedFixture(); val facts = t.begin()
        val id = accepted(t.submit("closing", LobbyPlan(facts.revision,
            listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi))))
        t.finish(); t.f.game.deferDestroy = true
        assertEquals(OperationResult.Accepted, t.f.session.destroy())
        t.c.begin(t.f.raw()); t.finish()
        val result = t.result(id)
        assertEquals(LobbyPlanStatus.PARTIAL, result.status)
        assertEquals("LIFECYCLE_INTERRUPTED", result.changes[1].code)
        assertFalse(t.c.diagnosticSnapshot().unknownScope); assertEquals(1, t.f.actions.size)
    }

    @Test fun externalFactsAndSupportChangesDuringPauseCannotBeAdoptedOnResume() {
        for (mutation in listOf<(Fixture) -> Unit>(
            { f -> f.game.players = f.game.players.map { it.copy(joinSequence = 99) } },
            { f -> f.game.players = f.game.players.map { it.copy(slot = 4) } },
            { f -> f.rules = f.rules?.copy(fixedTeams = true) },
            { f -> f.game.controller = PlayerId("one") },
            { f -> f.support = emptySet() },
        )) {
            val t = ContinuedFixture(); val facts = t.begin()
            val id = accepted(t.submit("stale-carry", LobbyPlan(facts.revision,
                listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi))))
            t.finish(); mutation(t.f); t.c.begin(t.f.raw()); t.finish()
            assertEquals(LobbyPlanStatus.PARTIAL, t.result(id).status)
            assertEquals(1, t.f.actions.size); assertFalse(t.c.diagnosticSnapshot().unknownScope)
        }
    }

    @Test fun unknownOnResumedItemTerminatesAllRemainingItemsAndCannotReviveWithNewKey() {
        val t = ContinuedFixture(); val facts = t.begin(); val ref = facts.members.single().ref
        val id = accepted(t.submit("unknown-tail", LobbyPlan(facts.revision,
            listOf(LobbyChange.SetTeam(ref, 1), LobbyChange.SetTeam(ref, 2), LobbyChange.AddAi))))
        t.finish(); t.f.onAction = { OperationResult.Accepted }
        t.begin(); t.finish()
        val result = t.result(id)
        assertEquals(LobbyPlanStatus.UNKNOWN, result.status)
        assertEquals(listOf(LobbyChangeStatus.CONFIRMED, LobbyChangeStatus.UNKNOWN, LobbyChangeStatus.REJECTED), result.changes.map { it.status })
        assertEquals(2, t.f.actions.size); assertEquals(0, t.c.diagnosticSnapshot().pending)
        assertEquals("SCOPE_EXECUTION_UNCERTAIN", t.c.startBlock(t.f.game.report()))
        val next = t.begin()
        assertEquals(LobbyPlanCode.SCOPE_UNCERTAIN, (t.submit("retry-new-key", LobbyPlan(next.revision,
            listOf(LobbyChange.AddAi))) as LobbyPlanSubmission.Rejected).reason)
        t.finish(); assertEquals(2, t.f.actions.size)
    }

    @Test fun newPlanDuringCarryCannotInheritOldPlansFutureConfirmedReference() {
        val t = ContinuedFixture(); val first = t.begin(); val ref = first.members.single().ref
        val old = accepted(t.submit("old", LobbyPlan(first.revision,
            listOf(LobbyChange.Move(ref, 3), LobbyChange.SetTeam(ref, 1)))))
        t.finish(); val next = t.begin()
        val later = accepted(t.submit("later", LobbyPlan(next.revision,
            listOf(LobbyChange.Move(next.members.single().ref, 4)))))
        t.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, t.result(old).status)
        assertEquals(LobbyPlanStatus.PENDING, t.result(later).status)
        t.c.begin(t.f.raw()); t.finish()
        assertEquals(LobbyPlanStatus.REJECTED, t.result(later).status)
        assertEquals("PLAN_PRECONDITION_CHANGED", t.result(later).changes.single().code)
        assertEquals(3, t.f.game.players.single().slot); assertEquals(2, t.f.actions.size)
    }

    @Test fun staleNewerPlanCannotPoisonEarlierValidContinuationFromSameOwner() {
        val t = ContinuedFixture(); val first = t.begin(); val ref = first.members.single().ref
        val head = accepted(t.submit("older", LobbyPlan(first.revision,
            listOf(LobbyChange.SetTeam(ref, 1), LobbyChange.SetTeam(ref, 2), LobbyChange.SetTeam(ref, 3)))))
        t.finish()
        val next = t.begin()
        val tail = accepted(t.submit("newer", LobbyPlan(next.revision, listOf(LobbyChange.AddAi))))
        t.finish()
        assertEquals(2, t.f.actions.size)
        t.c.begin(t.f.raw()); t.finish()
        assertEquals(LobbyPlanStatus.CONFIRMED, t.result(head).status)
        assertEquals(LobbyPlanStatus.REJECTED, t.result(tail).status)
        assertEquals(LobbyTeam.Fixed(3), t.f.game.players.single().team)
        assertEquals(3, t.f.actions.size)
    }

    @Test fun adapterContinuationKeepsOriginalSubscriptionButNeverBorrowsAnotherCallback() {
        val t = ContinuedFixture(); var active = true
        val adapter = PluginRoomAutomationAdapter("writer", t.f.session, { active }, t.c)
        var id: LobbyOperationId? = null; var registration: Registration? = null; var seen = 0
        registration = adapter.subscribe { snap ->
            seen++
            if (id == null) {
                val facts = state(adapter, snap)
                id = accepted(adapter.lobbyAutomation.submit(snap, "adapter-carry", LobbyPlan(facts.revision,
                    listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.Move(facts.members.single().ref, 3), LobbyChange.AddAi))))
            }
        }
        adapter.observe(t.f.raw())
        assertEquals(1, t.f.actions.size)
        assertEquals(listOf(LobbyChangeStatus.CONFIRMED, LobbyChangeStatus.PENDING, LobbyChangeStatus.PENDING),
            result(adapter, requireNotNull(id)).changes.map { it.status })
        adapter.observe(t.f.raw())
        assertEquals(2, t.f.actions.size); assertEquals(2, seen)
        assertEquals(LobbyChangeStatus.CONFIRMED, result(adapter, requireNotNull(id)).changes[1].status)
        requireNotNull(registration).close(); adapter.subscribe { }
        adapter.observe(t.f.raw())
        assertEquals(LobbyPlanStatus.PARTIAL, result(adapter, requireNotNull(id)).status)
        assertEquals(2, t.f.actions.size, "replacement observer cannot revive the retained plan")
        active = false; adapter.close()
    }

    @Test fun unavailableReportOrScopeDuringBeginTerminatesCarryExplicitlyWithoutThrowingOrReplay() {
        for (missing in listOf("report", "scope")) {
            val t = ContinuedFixture(); val facts = t.begin()
            val id = accepted(t.submit("read-fails", LobbyPlan(facts.revision,
                listOf(LobbyChange.SetTeam(facts.members.single().ref, 1), LobbyChange.AddAi))))
            t.finish()
            if (missing == "report") t.f.reportUnavailable = true else t.f.scopeUnavailable = true
            assertDoesNotThrow { t.c.begin(t.f.raw()) }
            val failure = t.result(id)
            assertEquals(LobbyPlanStatus.PARTIAL, failure.status)
            assertEquals("FACTS_UNAVAILABLE", failure.changes[1].code)
            assertEquals(0, t.c.diagnosticSnapshot().pending)
            assertEquals(LobbyPlanCode.FACTS_UNAVAILABLE, (t.c.snapshot(t.lease, t.f.scope()) as LobbyStateResult.Rejected).reason)
            assertEquals(LobbyPlanCode.FACTS_UNAVAILABLE, (t.submit("new-unavailable", LobbyPlan(facts.revision,
                listOf(LobbyChange.AddAi))) as LobbyPlanSubmission.Rejected).reason)
            t.f.reportUnavailable = false; t.f.scopeUnavailable = false; t.finish()
            t.begin(); t.finish(); assertEquals(1, t.f.actions.size)
        }
    }

    @Test fun pendingCarryBlocksActualManualAndNativeStartEntriesBetweenObservations() {
        val f = Fixture(); f.game.controller = PlayerId("one")
        val t = ContinuedFixture(f); val facts = t.begin()
        val id = accepted(t.submit("start-block", LobbyPlan(facts.revision,
            listOf(LobbyChange.SetTeam(facts.members.single().ref, 0), LobbyChange.SetTeam(facts.members.single().ref, 1)))))
        t.finish()
        val manual = f.session.startMatch() as OperationResult.Rejected
        val native = f.session.requestStartMatch(PlayerId("one"), f.game.generation) as OperationResult.Rejected
        assertEquals("LOBBY_PLAN_PENDING", manual.detail?.context?.get("coordination"))
        assertEquals("LOBBY_PLAN_PENDING", native.detail?.context?.get("coordination"))
        assertEquals(0, f.game.startCalls)
        t.begin(); t.finish(); assertEquals(LobbyPlanStatus.CONFIRMED, t.result(id).status)
        assertEquals(OperationResult.Accepted, f.session.requestStartMatch(PlayerId("one"), f.game.generation))
        assertEquals(1, f.game.startCalls)
    }

    @Test fun purePlanSimulationLeavesBackendUntouchedAndDispatchResolvesOnlyConfirmedReferences() {
        val f = Fixture()
        f.rules = f.rules!!.copy(fixedTeams = true)
        f.game.players += f.ai()
        val original = f.raw()
        val one = LobbyMemberRef("one", 1, 0)
        val ai = LobbyMemberRef("ai", 2, 1)
        val c = f.coordinator
        val lease = c.lease("writer") { true }
        c.begin(original)
        try {
            val facts = (c.snapshot(lease, f.scope()) as LobbyStateResult.Available).state
            val id = accepted(c.submitPlan(lease, f.scope(), "pure-simulation", LobbyPlan(facts.revision, listOf(
                LobbyChange.SettingsPatch(fixedTeams = false), LobbyChange.Move(one, 3),
                LobbyChange.SetTeam(one, 2), LobbyChange.SwapPlayers(one, ai)))) { true })
            assertEquals(original, f.raw(), "Preflight must not mutate backend facts")
            assertTrue(f.actions.isEmpty())
            assertEquals(4, c.diagnosticSnapshot().pending)
            c.executeLobby(); c.executeLifecycle()
            val operation = (c.operation(lease, id) as LobbyPlanLookup.Available).operation
            assertEquals(LobbyPlanStatus.CONFIRMED, operation.status)
            assertEquals(List(4) { LobbyChangeStatus.CONFIRMED }, operation.changes.map { it.status })
            assertEquals(listOf(LobbyAction.UpdateSettings(LobbySettingsPatch(fixedTeams = false)),
                LobbyAction.MovePlayer(PlayerId("one"), LobbyPosition.Slot(3), expectedSlot = 0,
                    allowSwap = false, expectedJoinSequence = 1),
                LobbyAction.SetTeam(PlayerId("one"), LobbyTeam.Fixed(2), expectedSlot = 3, expectedJoinSequence = 1),
                LobbyAction.SwapPlayers(LobbyMemberReference(PlayerId("one"), 1, 3),
                    LobbyMemberReference(PlayerId("ai"), 2, 1))), f.actions)
            assertEquals(listOf(1, 3), f.game.players.map { it.slot })
            assertEquals(listOf("one", "ai"), operation.changes.last().affectedMembers.map { it.id })
            assertEquals(listOf(1, 3), operation.changes.last().affectedMembers.map { it.slot })
        } finally { if (!c.idle) c.abort(); lease.revoke() }
    }

    @Test fun preflightDoesNotInventAiOrSpectatorSlotAvailabilityAndRejectedKeysRemainUnused() {
        for (first in listOf<LobbyChange>(LobbyChange.AddAi, LobbyChange.Move(LobbyMemberRef("one", 1, 0)))) {
            val f = Fixture()
            val original = f.raw()
            val c = f.coordinator
            val lease = c.lease("writer") { true }
            c.begin(original)
            try {
                val facts = (c.snapshot(lease, f.scope()) as LobbyStateResult.Available).state
                val rejected = c.submitPlan(lease, f.scope(), "unknown-slot", LobbyPlan(facts.revision,
                    listOf(first, LobbyChange.Move(facts.members.single().ref, 3)))) { true } as LobbyPlanSubmission.Rejected
                assertEquals(LobbyPlanCode.CONFLICT, rejected.reason)
                assertEquals(1, rejected.changeIndex)
                assertEquals(0, c.diagnosticSnapshot().pending)
                assertEquals(0, c.diagnosticSnapshot().retainedKeys)
                assertEquals(0, c.diagnosticSnapshot().retainedOperations)
                assertEquals(original, f.raw())
                assertTrue(f.actions.isEmpty())
                val id = accepted(c.submitPlan(lease, f.scope(), "unknown-slot", LobbyPlan(facts.revision,
                    listOf(LobbyChange.SetTeam(facts.members.single().ref, 1)))) { true })
                c.executeLobby(); c.executeLifecycle()
                assertEquals(LobbyPlanStatus.CONFIRMED, (c.operation(lease, id) as LobbyPlanLookup.Available).operation.status)
                assertEquals(1, f.actions.size)
            } finally { if (!c.idle) c.abort(); lease.revoke() }
        }
    }

    @Test fun sameLobbyFactsIgnoreDisplayNoiseAndDefaultCreditsButRetainStartEvidenceAndIncarnation() {
        val f = Fixture()
        f.game.players += f.ai()
        val attempt = MatchStartAttempt(1, f.game.generation, MatchStartState.LOADING, "map")
        f.rawTransform = { it.copy(startAttempt = attempt) }
        val before = f.raw()
        val c = f.coordinator
        c.begin(before)
        try {
            f.rawTransform = { raw -> raw.copy(tick = 999, startAttempt = attempt,
                lobbySettings = raw.lobbySettings!!.copy(startingCredits = StartingCredits.Preset(0)),
                players = raw.players.reversed().map { it.copy(name = "display-only", pingMillis = 500,
                    participantId = MatchParticipantId("unrelated-match-identity"), clientFingerprint = "display-fingerprint",
                    matchState = PlayerMatchState(false, false, false, sampledTick = 999)) }) }
            assertTrue(c.originalFactsCurrent(), "Presentation noise and Default/Preset(0) encoding are not lobby fact changes")
            val mutations = listOf<Pair<String, (MatchSnapshot) -> MatchSnapshot>>(
                "session" to { it.copy(sessionId = SessionId("other-session")) },
                "generation" to { it.copy(generation = MatchGeneration(it.generation.value + 1)) },
                "controller" to { it.copy(controller = PlayerId("one")) },
                "settings" to { it.copy(lobbySettings = it.lobbySettings!!.copy(incomeMultiplier = 2f)) },
                "unknown-settings" to { it.copy(lobbySettings = null) },
                "team-lock" to { it.copy(teamsLocked = true) },
                "rules" to { it.copy(lobbyRules = it.lobbyRules!!.copy(allowSpectators = false)) },
                "missing-start-evidence" to { it.copy(startAttempt = null) },
                "start-attempt" to { it.copy(startAttempt = attempt.copy(attemptId = 2)) },
                "member-id" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(id = PlayerId("replacement")) else p }) },
                "join" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(joinSequence = 99) else p }) },
                "member-generation" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(generation = MatchGeneration(99)) else p }) },
                "slot" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(slot = 3) else p }) },
                "connected" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(connected = false) else p }) },
                "human" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(remoteHuman = false) else p }) },
                "unknown-ai" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(ai = null) else p }) },
                "spectator" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(spectator = true) else p }) },
                "team" to { it.copy(players = it.players.map { p -> if (p.slot == 0) p.copy(team = LobbyTeam.Fixed(2)) else p }) },
            )
            for ((label, mutate) in mutations) {
                f.rawTransform = { raw -> mutate(raw.copy(startAttempt = attempt)) }
                assertFalse(c.originalFactsCurrent(), label)
            }
        } finally { c.abort() }
    }

    @Test fun confirmationIgnoresPresentationNoiseButQuarantinesUnrelatedFactChanges() {
        for (label in listOf("noise", "rules", "controller", "incarnation", "start-evidence")) {
            val f = Fixture()
            f.game.players += f.ai()
            val c = f.coordinator
            val lease = c.lease("writer") { true }
            f.afterAction = {
                f.afterAction = null
                when (label) {
                    "noise" -> {
                        f.game.players = f.game.players.reversed().map { it.copy(name = "presentation", pingMillis = 500) }
                        f.rawTransform = { it.copy(tick = 999) }
                    }
                    "rules" -> f.rules = f.rules!!.copy(capacity = 9)
                    "controller" -> f.game.controller = PlayerId("one")
                    "incarnation" -> f.game.players = f.game.players.map { if (it.id == PlayerId("one")) it.copy(joinSequence = 99) else it }
                    "start-evidence" -> f.rawTransform = { it.copy(startAttempt = MatchStartAttempt(1,
                        f.game.generation, MatchStartState.LOADING, "map")) }
                }
            }
            c.begin(f.raw())
            try {
                val facts = (c.snapshot(lease, f.scope()) as LobbyStateResult.Available).state
                val id = accepted(c.submitPlan(lease, f.scope(), "confirmation-$label", LobbyPlan(facts.revision,
                    listOf(LobbyChange.SetTeam(facts.members.first().ref, 2), LobbyChange.AddAi))) { true })
                c.executeLobby(); c.executeLifecycle()
                val operation = (c.operation(lease, id) as LobbyPlanLookup.Available).operation
                if (label == "noise") {
                    assertEquals(LobbyPlanStatus.CONFIRMED, operation.status)
                    assertEquals(2, f.actions.size)
                    assertFalse(c.diagnosticSnapshot().unknownScope)
                } else {
                    assertEquals(LobbyPlanStatus.UNKNOWN, operation.status, label)
                    assertEquals(listOf(LobbyChangeStatus.UNKNOWN, LobbyChangeStatus.REJECTED), operation.changes.map { it.status }, label)
                    assertEquals("LOBBY_EFFECT_UNCONFIRMED", operation.changes.first().code, label)
                    assertTrue(operation.changes.first().affectedMembers.isEmpty(), label)
                    assertEquals(1, f.actions.size, "An unrelated fact change must not authorize the tail: $label")
                    assertTrue(c.diagnosticSnapshot().unknownScope, label)
                }
            } finally { if (!c.idle) c.abort(); lease.revoke() }
        }
    }

    @Test fun aiConfirmationCannotSynthesizeMemberEvidenceFromAcceptanceOrInvalidAddedRows() {
        for (label in listOf("missing", "two-ai", "human", "reused-id", "occupied-slot", "wrong-generation", "unknown-spectator")) {
            val f = Fixture()
            val c = f.coordinator
            val lease = c.lease("writer") { true }
            f.onAction = {
                val added = f.ai("new-ai", 3, 20)
                f.game.players = when (label) {
                    "missing" -> f.game.players
                    "two-ai" -> f.game.players + added + f.ai("another-ai", 4, 21)
                    "human" -> f.game.players + added.copy(ai = false, remoteHuman = true)
                    "reused-id" -> f.game.players + added.copy(id = PlayerId("one"))
                    "occupied-slot" -> f.game.players + added.copy(slot = 0)
                    "wrong-generation" -> f.game.players + added.copy(generation = MatchGeneration(99))
                    else -> f.game.players + added.copy(spectator = null)
                }
                OperationResult.Accepted
            }
            c.begin(f.raw())
            try {
                val facts = (c.snapshot(lease, f.scope()) as LobbyStateResult.Available).state
                val id = accepted(c.submitPlan(lease, f.scope(), "invalid-ai-$label", LobbyPlan(facts.revision,
                    listOf(LobbyChange.AddAi, LobbyChange.SettingsPatch(noNukes = true)))) { true })
                c.executeLobby(); c.executeLifecycle()
                val operation = (c.operation(lease, id) as LobbyPlanLookup.Available).operation
                assertEquals(LobbyPlanStatus.UNKNOWN, operation.status, label)
                assertEquals(listOf(LobbyChangeStatus.UNKNOWN, LobbyChangeStatus.REJECTED), operation.changes.map { it.status }, label)
                assertEquals("LOBBY_EFFECT_UNCONFIRMED", operation.changes.first().code, label)
                assertTrue(operation.changes.first().affectedMembers.isEmpty(), label)
                assertEquals(listOf(LobbyAction.AddAi), f.actions)
                assertTrue(c.diagnosticSnapshot().unknownScope, label)
            } finally { if (!c.idle) c.abort(); lease.revoke() }
        }
    }


}
