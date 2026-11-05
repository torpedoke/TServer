package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.*
import tserver.game.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import java.util.concurrent.atomic.AtomicReference

class PluginRoomAutomationChangesTest {
    private class Fixture {
        val game = FakeGame().apply {
            phase = EnginePhase.LOBBY
            players = listOf(PlayerView(PlayerId("one"), generation, 0, true, true, 1,
                team = LobbyTeam.Fixed(0), ai = false, spectator = false))
            controller = PlayerId("one")
        }
        var tick = 0L
        var pending = 0
        var lock: Boolean? = false
        var rules: LobbyRulesObservation? = LobbyRulesObservation(false, true, 8)
        var settings: LobbySettings? = LobbySettings(
            tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH, LobbyMapId("map")),
            AiDifficulty.EASY, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false)
        var support = LobbyOperationKind.entries.toSet()
        var messagesUnavailable = false
        var messageThrows = false
        var reportUnavailable = false
        var snapshotUnavailable = false
        var supportUnavailable = false
        var snapshotReads = 0
        var catalogReads = 0
        var supportReads = 0
        var onAction: ((LobbyAction) -> OperationResult?)? = null
        val actions = mutableListOf<LobbyAction>()
        private val callbackFailures = mutableListOf<Throwable>()
        fun raw() = game.snapshot().copy(tick = tick, lobbySettings = settings, teamsLocked = lock, lobbyRules = rules)
        fun scope() = MessageScope("fake", game.messageInstanceId, game.generation.value,
            if (game.phase == EnginePhase.LOBBY) RoomPhase.LOBBY else RoomPhase.IN_MATCH)
        val session = GameSession(game.ports().copy(
            observation = object : MatchObservation by game {
                override fun snapshot(): MatchSnapshot {
                    snapshotReads++
                    check(!snapshotUnavailable) { "snapshot unavailable" }
                    return raw()
                }
                override fun lobbyCatalog(): LobbyCatalog? { catalogReads++; return game.catalog }
            },
            lifecycle = object : HostLifecycle by game {
                override fun report(): EngineReport {
                    check(!reportUnavailable) { "report unavailable" }
                    return game.report()
                }
            },
            room = object : RoomControl by game {
                override fun messageSnapshot(): MessageRoomSnapshot? {
                    check(!messageThrows) { "message snapshot unavailable" }
                    return if (messagesUnavailable) null else game.messageSnapshot()
                }
                override fun lobbyOperationSupport(): Set<LobbyOperationKind> {
                    supportReads++
                    check(!supportUnavailable) { "support unavailable" }
                    return support
                }
                override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult {
                    if (expected != LobbyFactsProjector.precondition(scope(), raw())) return notStarted()
                    actions += request.action
                    onAction?.invoke(request.action)?.let { return it }
                    when (val action = request.action) {
                        is LobbyAction.SetTeam -> game.players = game.players.map {
                            if (it.id == action.player) it.copy(team = action.team) else it
                        }
                        else -> error("unexpected action: ${request.action}")
                    }
                    return OperationResult.Accepted
                }
            }), syncPendingProvider = { pending })
        val coordinator get() = session.automationCoordinator
        init { coordinator.configure(RoomWriteSelection("writer", "writer", "writer", "writer")) }
        fun adapter(owner: String = "writer", active: () -> Boolean = { true }) =
            PluginRoomAutomationAdapter(owner, session, active)
        fun subscribe(adapter: PluginRoomAutomationAdapter, every: Boolean = false,
                      callback: (AutomationSnapshot) -> Unit): Registration {
            val listener = RoomAutomationListener {
                try { callback(it) } catch (failure: Throwable) { callbackFailures += failure; throw failure }
            }
            return if (every) adapter.subscribe(listener) else adapter.subscribeChanges(listener)
        }
        fun checkCallbacks() {
            callbackFailures.firstOrNull()?.let { throw AssertionError("automation callback assertion failed", it) }
        }
        fun run(vararg adapters: PluginRoomAutomationAdapter) {
            // Same production ordering: capture subscriptions before the possibly unavailable input cut.
            val captures = adapters.mapNotNull { adapter -> adapter.captureObserver()?.let { adapter to it } }
            val snapshot = session.snapshot()
            coordinator.begin(snapshot)
            try {
                captures.forEach { (adapter, revision) -> adapter.observeCaptured(snapshot, null, revision) }
                coordinator.executeLobby()
                coordinator.executeLifecycle()
            } finally { if (!coordinator.idle) coordinator.abort() }
            checkCallbacks()
        }
    }

    companion object {
        private fun notStarted() = OperationResult.Rejected(RejectReason.INVALID_STATE,
            OperationRejectionDetail(OperationFailureCode.STALE_FACTS, "test",
                mapOf(EXECUTION_NOT_STARTED to "true")))
        private fun state(adapter: PluginRoomAutomationAdapter, snapshot: AutomationSnapshot) =
            (adapter.lobbyAutomation.snapshot(snapshot) as LobbyStateResult.Available).state
        private fun accepted(submission: LobbyPlanSubmission) = (submission as LobbyPlanSubmission.Accepted).id
        private fun result(adapter: PluginRoomAutomationAdapter, id: LobbyOperationId) =
            (adapter.lobbyAutomation.operation(id) as LobbyPlanLookup.Available).operation
    }

    @Test fun defaultsRemainUnsupported() {
        val oldImplementation = object : PluginRoomAutomation {
            override fun subscribe(listener: RoomAutomationListener) = Registration { }
            override fun requestStart(snapshot: AutomationSnapshot) = RoomStartResult.UNAVAILABLE
        }
        assertFalse(oldImplementation.requestObservation())
        assertThrows(UnsupportedCapabilityException::class.java) { oldImplementation.subscribeChanges { } }
        assertFalse(PluginRoomAutomation.Unsupported.requestObservation())
        assertThrows(UnsupportedCapabilityException::class.java) { PluginRoomAutomation.Unsupported.subscribeChanges { } }
    }

    @Test fun firstBoundaryWakesButRuntimeNoiseDoesNotAndLegacyStillObservesEveryBoundary() {
        val f = Fixture()
        val changes = f.adapter()
        val every = f.adapter("legacy")
        val samples = mutableListOf<AutomationSnapshot>()
        var ticks = 0
        f.subscribe(changes) { samples += it }
        f.subscribe(every, every = true) { ticks++ }
        assertTrue(samples.isEmpty(), "registration must not call plugin code or sample")
        assertEquals(0, f.snapshotReads)
        repeat(12) { index ->
            f.tick = index.toLong()
            f.game.players = f.game.players.map { it.copy(pingMillis = index, name = "name-$index",
                matchState = PlayerMatchState(false, false, false, sampledTick = f.tick)) }
            f.run(changes, every)
        }
        assertEquals(1, samples.size)
        assertEquals(12, ticks)
        assertEquals(12, f.snapshotReads, "change detection must reuse the host snapshot, not poll its own")
        assertEquals(12, f.supportReads, "all observers share one cached support sample per boundary")

        assertEquals(0, f.catalogReads, "observation must never scan a directory")
    }

    @Test fun completeRosterSettingsScopeAndSyncFactsWakeExactlyOncePerChange() {
        val f = Fixture()
        val a = f.adapter()
        val samples = mutableListOf<AutomationSnapshot>()
        f.subscribe(a) { samples += it }
        f.run(a)
        fun changed(label: String, mutate: () -> Unit) {
            val before = samples.size
            mutate()
            f.run(a)
            assertEquals(before + 1, samples.size, label)
            f.run(a)
            assertEquals(before + 1, samples.size, "$label remains stable")
        }
        changed("join") { f.game.players += PlayerView(PlayerId("two"), f.game.generation, 1, true, true, 2,
            team = LobbyTeam.Fixed(1), ai = false, spectator = false) }
        changed("leave") { f.game.players = f.game.players.filter { it.id.value != "two" } }
        changed("team") { f.game.players = f.game.players.map { it.copy(team = LobbyTeam.Fixed(2)) } }
        changed("slot") { f.game.players = f.game.players.map { it.copy(slot = 3) } }
        changed("rejoin identity") { f.game.players = f.game.players.map { it.copy(joinSequence = 3) } }
        changed("connected") { f.game.players = f.game.players.map { it.copy(connected = false) } }
        changed("remote human") { f.game.players = f.game.players.map { it.copy(remoteHuman = false) } }
        changed("unknown AI") { f.game.players = f.game.players.map { it.copy(ai = null) } }
        changed("AI") { f.game.players = f.game.players.map { it.copy(ai = true) } }
        changed("spectator") { f.game.players = f.game.players.map { it.copy(spectator = true) } }
        changed("AI join not visible in online-human connections") {
            f.game.players += PlayerView(PlayerId("ai"), f.game.generation, 4, true, false, 4,
                team = LobbyTeam.Fixed(1), ai = true, spectator = false)
        }
        assertTrue(samples.last().players.any { it.id == "ai" && it.ai == true })
        changed("AI leave") { f.game.players = f.game.players.filter { it.id.value != "ai" } }
        changed("controller") { f.game.controller = null }
        changed("settings") { f.settings = f.settings!!.copy(noNukes = true) }
        changed("unknown settings") { f.settings = null }
        changed("fixed teams") { f.rules = f.rules!!.copy(fixedTeams = true) }
        changed("spectator policy") { f.rules = f.rules!!.copy(allowSpectators = false) }
        changed("capacity") { f.rules = f.rules!!.copy(capacity = 10) }
        changed("teams lock") { f.lock = true }
        changed("sync reservations") { f.pending = 2 }
        changed("sync registered") { f.pending = 0 }
        changed("instance") { f.game.messageInstanceId = "next-instance" }
        changed("phase") { f.game.phase = EnginePhase.IN_MATCH }
        changed("generation") {
            f.game.generation = MatchGeneration(2)
            f.game.players = f.game.players.map { it.copy(generation = f.game.generation) }
        }
        changed("second member for ordering") {
            f.game.players += PlayerView(PlayerId("two"), f.game.generation, 4, true, true, 5,
                team = LobbyTeam.Fixed(1), ai = false, spectator = false)
        }
        val before = samples.size
        f.game.players = f.game.players.reversed()
        f.run(a)
        assertEquals(before, samples.size, "roster ordering is not a change")
    }

    @Test fun frozenCapabilitiesAndCachedCatalogWakeWithoutIndependentReads() {
        val f = Fixture()
        val a = f.adapter()
        var calls = 0
        f.subscribe(a) { calls++ }
        f.run(a)
        f.support -= LobbyOperationKind.ADD_AI
        f.run(a)
        assertEquals(2, calls)
        val map = tserver.game.LobbyMapSelection(tserver.game.LobbyMapType.SKIRMISH, LobbyMapId("first"))
        f.game.catalog = LobbyCatalog(f.game.generation, listOf(tserver.game.LobbyMapOption(map, "First")), emptyList())
        repeat(2) { f.run(a) }
        assertEquals(2, calls, "an unsampled backend directory is not yet a host fact")
        assertEquals(0, f.catalogReads)
        f.session.lobbyCatalog()
        f.run(a)
        assertEquals(3, calls)
        f.run(a)
        assertEquals(3, calls)
        assertEquals(1, f.catalogReads)
        f.game.catalog = f.game.catalog!!.copy(startingUnitsAvailable = true)
        f.session.lobbyCatalog()
        f.run(a)
        assertEquals(4, calls)
        assertEquals(2, f.catalogReads)

        val frozen = f.raw()
        f.coordinator.begin(frozen)
        f.support = emptySet()
        a.observe(frozen)
        f.coordinator.executeLobby()
        f.coordinator.executeLifecycle()
        f.checkCallbacks()
        assertEquals(4, calls, "changes after begin belong to the next input cut")
        f.run(a)
        assertEquals(5, calls)
        f.supportUnavailable = true
        f.run(a)
        assertEquals(6, calls)
        f.supportUnavailable = false
        f.run(a)
        assertEquals(7, calls, "recovery differs from a successfully sampled empty capability set")
        f.run(a)
        assertEquals(7, calls)
    }

    @Test fun requestCoalescesDefersAndCannotLoseARequestMadeInsideItsCallback() {
        val f = Fixture()
        val a = f.adapter()
        var calls = 0
        f.subscribe(a) {
            calls++
            if (calls == 2) {
                repeat(4) { assertTrue(a.requestObservation()) }
                a.observe(f.raw())
                assertEquals(2, calls, "explicit request and recursive observe must not reenter")
            }
        }
        f.run(a)
        f.run(a)
        assertEquals(1, calls)
        val reads = f.snapshotReads
        repeat(5) { assertTrue(a.requestObservation()) }
        assertEquals(reads, f.snapshotReads, "request is only a flag, not a new sample")
        assertEquals(1, calls)
        val snapshot = f.session.snapshot()
        f.coordinator.begin(snapshot)
        a.observe(snapshot)
        a.observe(snapshot)
        f.coordinator.executeLobby()
        f.coordinator.executeLifecycle()
        f.checkCallbacks()
        assertEquals(2, calls, "a second dispatch in the same boundary cannot consume callback requests")
        f.run(a)
        assertEquals(3, calls)
        f.run(a)
        assertEquals(3, calls, "all requests for the next boundary were coalesced")
    }

    @Test fun requestsRequireHostThreadLiveLeaseAndAnExistingSubscription() {
        val f = Fixture()
        var active = true
        val a = f.adapter(active = { active })
        var calls = 0
        assertFalse(a.requestObservation())
        val registration = f.subscribe(a) { calls++ }
        f.run(a)
        val offThread = AtomicReference<Boolean>()
        Thread { offThread.set(a.requestObservation()) }.apply { start(); join() }
        assertFalse(offThread.get())
        f.run(a)
        assertEquals(1, calls, "wrong-thread request must not set the flag")
        active = false
        assertFalse(a.requestObservation())
        active = true
        registration.close()
        assertFalse(a.requestObservation())
        f.subscribe(a) { calls++ }
        assertTrue(a.requestObservation())
        a.close()
        assertFalse(a.requestObservation())
        f.run(a)
        assertEquals(1, calls)
        assertThrows(IllegalStateException::class.java) { a.subscribeChanges { } }
    }

    @Test fun unavailableScopeAndReportNeverPublishAllLeftAndRecoverAtTheNextValidBoundary() {
        for (mode in listOf("null", "throw", "report")) for (requested in listOf(false, true)) {
            val f = Fixture()
            val a = f.adapter()
            val samples = mutableListOf<AutomationSnapshot>()
            f.subscribe(a) { samples += it }
            f.run(a)
            when (mode) {
                "null" -> f.messagesUnavailable = true
                "throw" -> f.messageThrows = true
                "report" -> f.reportUnavailable = true
            }
            if (requested) assertTrue(a.requestObservation())
            repeat(2) { f.run(a) }
            assertEquals(1, samples.size, mode)
            assertEquals(listOf("one"), samples.single().players.map { it.id })
            f.messagesUnavailable = false
            f.messageThrows = false
            f.reportUnavailable = false
            f.run(a)
            assertEquals(2, samples.size, "$mode recovery must wake with identical facts")
            assertEquals(samples.first(), samples.last())
            assertNotSame(samples.first(), samples.last(), "recovery grants a fresh callback, never a cached snapshot")
            f.run(a)
            assertEquals(2, samples.size)
        }
    }

    @Test fun unavailableBeforeTheFirstObservationDoesNotConsumeTheInitialDelivery() {
        val f = Fixture()
        f.messagesUnavailable = true
        val a = f.adapter()
        var calls = 0
        f.subscribe(a) { calls++ }
        repeat(3) { f.run(a) }
        assertEquals(0, calls)
        f.messagesUnavailable = false
        f.run(a)
        f.run(a)
        assertEquals(1, calls)
    }

    @Test fun hostSnapshotFailureBetweenCaptureAndObserveWakesOnRecoveryWithoutFabricatingARoster() {
        val f = Fixture()
        val a = f.adapter()
        val samples = mutableListOf<AutomationSnapshot>()
        f.subscribe(a) { samples += it }
        f.run(a)
        f.snapshotUnavailable = true
        repeat(2) { assertThrows(IllegalStateException::class.java) { f.run(a) } }
        assertEquals(1, samples.size)
        f.snapshotUnavailable = false
        f.run(a)
        assertEquals(2, samples.size)
        assertEquals(samples.first(), samples.last())
        f.run(a)
        assertEquals(2, samples.size)
    }

    @Test fun changesAndEverySubscriptionsAreExclusiveAndReplacementCannotBorrowAnOldCapture() {
        val f = Fixture()
        val a = f.adapter()
        var calls = 0
        val listener = RoomAutomationListener { calls++ }
        val first = a.subscribeChanges(listener)
        assertThrows(IllegalStateException::class.java) { a.subscribe { } }
        assertThrows(IllegalStateException::class.java) { a.subscribeChanges { } }
        f.run(a)
        assertTrue(a.requestObservation())
        val oldCapture = requireNotNull(a.captureObserver())
        first.close()
        val next = a.subscribeChanges(listener)
        first.close()
        a.observeCaptured(f.raw(), null, oldCapture)
        assertEquals(1, calls, "a captured old subscription cannot dispatch a new listener")
        f.run(a)
        assertEquals(2, calls, "replacement always starts with its own first observation")
        f.run(a)
        assertEquals(2, calls, "old request must not leak beyond the new first callback")
        next.close()
        val every = a.subscribe(listener)
        assertThrows(IllegalStateException::class.java) { a.subscribeChanges { } }
        repeat(3) { f.run(a) }
        assertEquals(5, calls)
        every.close()
    }

    @Test fun resubscribeInsideCallbackDefersNewListenerAndClearsOldCallbackAuthority() {
        val f = Fixture()
        val a = f.adapter()
        var originalCalls = 0
        var nextCalls = 0
        lateinit var registration: Registration
        registration = f.subscribe(a) { old ->
            originalCalls++
            registration.close()
            f.subscribe(a) { nextCalls++ }
            assertTrue(a.requestObservation())
            assertEquals(RoomStartResult.STALE, a.requestStart(old))
            a.observe(f.raw())
        }
        val captured = requireNotNull(a.captureObserver())
        a.observeCaptured(f.raw(), null, captured)
        a.observeCaptured(f.raw(), null, captured)
        f.checkCallbacks()
        assertEquals(1, originalCalls)
        assertEquals(0, nextCalls)
        f.run(a)
        f.run(a)
        assertEquals(1, nextCalls)
    }

    @Test fun replacementSubscriptionCannotReuseThePreviousConfirmedMatchScope() {
        val f = Fixture()
        f.game.phase = EnginePhase.IN_MATCH
        val a = f.adapter()
        var calls = 0
        val first = f.subscribe(a) { calls++ }
        f.run(a)
        f.messagesUnavailable = true
        f.game.players = f.game.players.map { it.copy(connected = false) }
        f.run(a)
        assertEquals(2, calls, "existing in-match fallback still uses this boundary roster")
        first.close()
        f.subscribe(a) { calls++ }
        f.run(a)
        assertEquals(2, calls, "new subscription must not inherit a previously borrowed scope")
        f.messagesUnavailable = false
        f.run(a)
        f.run(a)
        assertEquals(3, calls)
    }

    @Test fun oldAndCopiedSnapshotsNeverGrantWritesAndExplicitWakeSuppliesANewBorrow() {
        val f = Fixture()
        val a = f.adapter()
        val samples = mutableListOf<AutomationSnapshot>()
        f.subscribe(a) { snapshot ->
            samples += snapshot
            val facts = state(a, snapshot)
            assertEquals(RoomStartResult.STALE, a.requestStart(snapshot.copy()))
            assertEquals(LobbyAutomationResult.STALE, a.lobbyAutomation.setTeam(snapshot.copy(), "one", 1))
            assertEquals(LobbyPlanCode.STALE,
                (a.lobbyAutomation.snapshot(snapshot.copy()) as LobbyStateResult.Rejected).reason)
            assertEquals(LobbyPlanCode.STALE, (a.lobbyAutomation.submit(snapshot.copy(), "copy",
                LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(facts.members.single().ref, 1))))
                as LobbyPlanSubmission.Rejected).reason)
            if (samples.size == 2) {
                assertNotSame(samples.first(), snapshot)
                assertEquals(RoomStartResult.STALE, a.requestStart(samples.first()))
                assertEquals(LobbyAutomationResult.STALE, a.lobbyAutomation.setTeam(samples.first(), "one", 1))
                assertEquals(LobbyAutomationResult.ACCEPTED, a.lobbyAutomation.setTeam(snapshot, "one", 1))
            }
        }
        f.run(a)
        val retained = samples.single()
        assertEquals(RoomStartResult.STALE, a.requestStart(retained))
        assertEquals(RoomReturnResult.STALE, a.requestReturnToLobby(retained))
        assertEquals(LobbyAutomationResult.STALE, a.lobbyAutomation.setTeam(retained, "one", 1))
        assertEquals(LobbyPlanCode.STALE, (a.lobbyAutomation.snapshot(retained) as LobbyStateResult.Rejected).reason)
        assertTrue(a.requestObservation())
        assertEquals(LobbyAutomationResult.STALE, a.lobbyAutomation.setTeam(retained, "one", 1),
            "an event request does not revive a snapshot before the next boundary")
        assertTrue(f.actions.isEmpty())
        f.run(a)
        assertEquals(1, f.actions.size)
        assertEquals(LobbyAutomationResult.STALE, a.lobbyAutomation.setTeam(samples.last(), "one", 2))
    }

    @Test fun receiptOnlyChangeWakesOnceWhetherReceiptsAreDrainedEarlyOrLeftUnread() {
        for (outcome in listOf("confirmed", "rejected", "unknown")) for (drainEarly in listOf(false, true)) {
            val f = Fixture()
            f.onAction = {
                when (outcome) {
                    "rejected" -> notStarted()
                    "unknown" -> OperationResult.Rejected(RejectReason.INVALID_STATE)
                    else -> null
                }
            }
            val a = f.adapter()
            val observer = f.adapter("other")
            var calls = 0
            var otherCalls = 0
            f.subscribe(a) { snapshot ->
                calls++
                if (calls == 1) assertEquals(LobbyAutomationResult.ACCEPTED,
                    a.lobbyAutomation.setTeam(snapshot, "one", 0)) // confirmed no-op leaves facts unchanged
            }
            f.subscribe(observer) { otherCalls++ }
            val before = f.raw()
            f.run(a, observer)
            val early = if (drainEarly) a.drainExecutions() else null
            assertEquals(before, f.raw())
            f.run(a, observer)
            assertEquals(2, calls, "$outcome must wake solely for its execution result")
            repeat(3) { f.run(a, observer) }
            assertEquals(2, calls, "$outcome must not replay just because receipts remain unread")
            assertEquals(1, otherCalls, "execution revisions are lease-local")
            val receipt = (early ?: a.drainExecutions()).results.single()
            assertEquals(when (outcome) {
                "confirmed" -> AutomationExecutionState.CONFIRMED
                "rejected" -> AutomationExecutionState.REJECTED
                else -> AutomationExecutionState.UNKNOWN
            }, receipt.state)
            f.run(a, observer)
            assertEquals(2, calls, "draining an already delivered result is not a change")
        }
    }

    @Test fun lifecycleReceiptAlsoWakesOnUnchangedLobbyFacts() {
        val f = Fixture()
        f.game.startResult = notStarted()
        val a = f.adapter()
        var calls = 0
        f.subscribe(a) {
            calls++
            if (calls == 1) assertEquals(RoomStartResult.ACCEPTED, a.requestStart(it))
        }
        f.run(a)
        f.run(a)
        assertEquals(2, calls)
        assertEquals(EnginePhase.LOBBY, f.game.phase)
        assertEquals(AutomationOperationKind.START, a.drainExecutions().results.single().kind)
        f.run(a)
        assertEquals(2, calls)
    }

    @Test fun resultRecordedDuringCallbackIsNotAcknowledgedByThatSameCallback() {
        val f = Fixture()
        val a = f.adapter()
        var calls = 0
        a.subscribeChanges {
            calls++
            if (calls == 1) {
                check(a.lobbyAutomation.setTeam(it, "one", 0) == LobbyAutomationResult.ACCEPTED)
                error("callback failed after admission")
            }
        }
        f.run(a)
        assertTrue(f.actions.isEmpty())
        f.run(a)
        assertEquals(2, calls)
        assertEquals("CALLBACK_FAILED", a.drainExecutions().results.single().code)
        f.run(a)
        assertEquals(2, calls)
    }

    @Test fun planResultOnlyChangesWakeWithoutLegacyReceiptsOrStateMutation() {
        for (outcome in listOf("confirmed", "rejected", "unknown", "cancelled")) {
            val f = Fixture()
            f.onAction = {
                when (outcome) {
                    "rejected" -> notStarted()
                    "unknown" -> OperationResult.Rejected(RejectReason.INVALID_STATE)
                    else -> null
                }
            }
            val a = f.adapter()
            var calls = 0
            var id: LobbyOperationId? = null
            f.subscribe(a) { snapshot ->
                calls++
                if (calls == 1) {
                    val facts = state(a, snapshot)
                    id = accepted(a.lobbyAutomation.submit(snapshot, "plan",
                        LobbyPlan(facts.revision, listOf(LobbyChange.SetTeam(facts.members.single().ref, 0)))))
                    if (outcome == "cancelled") assertTrue(a.lobbyAutomation.cancel(id!!) is LobbyCancelResult.Cancelled)
                }
            }
            val before = f.raw()
            f.run(a)
            assertEquals(before, f.raw())
            assertTrue(a.drainExecutions().results.isEmpty(), "plan results have a separate non-draining ledger")
            val expected = when (outcome) {
                "confirmed" -> LobbyPlanStatus.CONFIRMED
                "rejected" -> LobbyPlanStatus.REJECTED
                "unknown" -> LobbyPlanStatus.UNKNOWN
                else -> LobbyPlanStatus.CANCELLED
            }
            assertEquals(expected, result(a, requireNotNull(id)).status)
            f.run(a)
            assertEquals(2, calls, outcome)
            repeat(3) { f.run(a) }
            assertEquals(2, calls, "$outcome result lookup must not replay delivery")
            assertEquals(expected, result(a, requireNotNull(id)).status)
        }
    }

    @Test fun pausedPlanDoesNotRepeatedlyWakeAndStillExecutesWhileItsObserverSleeps() {
        val f = Fixture()
        var clock = 0L
        f.onAction = { clock += 20; null }
        val coordinator = RoomAutomationCoordinator(f.session, RoomWriteSelection("writer", "writer"),
            executionBudgetNanos = 10, nanoTime = { clock })
        val first = PluginRoomAutomationAdapter("writer", f.session, { true }, coordinator)
        val later = PluginRoomAutomationAdapter("writer", f.session, { true }, coordinator)
        var firstId: LobbyOperationId? = null
        var laterId: LobbyOperationId? = null
        var laterCalls = 0
        f.subscribe(first) { snapshot ->
            if (firstId == null) {
                val facts = state(first, snapshot)
                firstId = accepted(first.lobbyAutomation.submit(snapshot, "first", LobbyPlan(facts.revision,
                    List(3) { LobbyChange.SetTeam(facts.members.single().ref, 0) })))
            }
        }
        f.subscribe(later) { snapshot ->
            laterCalls++
            if (laterId == null) {
                val facts = state(later, snapshot)
                laterId = accepted(later.lobbyAutomation.submit(snapshot, "later", LobbyPlan(facts.revision,
                    listOf(LobbyChange.SetTeam(facts.members.single().ref, 0)))))
            }
        }
        fun run() {
            val snapshot = f.raw()
            coordinator.begin(snapshot)
            try {
                first.observe(snapshot)
                later.observe(snapshot)
                coordinator.executeLobby()
                coordinator.executeLifecycle()
            } finally { if (!coordinator.idle) coordinator.abort() }
            f.checkCallbacks()
        }
        val before = f.raw()
        run()
        assertEquals(1, laterCalls)
        assertEquals("EXECUTION_BUDGET_PAUSED", result(later, requireNotNull(laterId)).changes.single().code)
        run()
        assertEquals(2, laterCalls, "QUEUED to budget-paused is a result change")
        run()
        run()
        assertEquals(2, laterCalls, "unchanged paused result must not wake every boundary")
        assertEquals(LobbyPlanStatus.CONFIRMED, result(later, requireNotNull(laterId)).status)
        assertEquals(4, f.actions.size, "the sleeping later lease still completes its retained FIFO work")
        assertEquals(before, f.raw(), "all plan steps were no-ops so only result revisions may wake")
        assertTrue(later.drainExecutions().results.isEmpty())
        run()
        run()
        assertEquals(3, laterCalls, "terminal plan result is delivered once without a legacy receipt")
    }

    @Test fun leaseResultRevisionTracksReceiptLossButNotDrain() {
        val f = Fixture()
        val coordinator = RoomAutomationCoordinator(f.session, maxReceipts = 1)
        val lease = coordinator.lease("writer") { true }
        val original = lease.resultRevision
        lease.record(AutomationExecutionResult(1, 1, f.scope(), AutomationOperationKind.SET_TEAM,
            AutomationExecutionState.CONFIRMED, "LOBBY_EFFECT_OBSERVED"))
        val first = lease.resultRevision
        assertTrue(first > original)
        lease.record(AutomationExecutionResult(2, 1, f.scope(), AutomationOperationKind.SET_TEAM,
            AutomationExecutionState.REJECTED, "STALE_FACTS"))
        val second = lease.resultRevision
        assertTrue(second > first)
        val batch = lease.drain()
        assertEquals(1L, batch.droppedThroughSequence)
        assertEquals(listOf(2L), batch.results.map { it.sequence })
        assertEquals(second, lease.resultRevision)
        lease.drain()
        assertEquals(second, lease.resultRevision)
    }
}
