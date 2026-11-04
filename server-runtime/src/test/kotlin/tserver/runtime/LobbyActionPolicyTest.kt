package tserver.runtime

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.MessageScope
import tserver.api.RoomPhase
import tserver.api.Registration
import tserver.api.UnsupportedCapabilityException
import tserver.api.policy.*
import tserver.game.*
import tserver.room.ClusterId
import tserver.room.RoomInstanceId
import tserver.room.RoomRef
import tserver.room.ServerId
import tserver.room.ServerRef
import tserver.runtime.policy.LobbyActionPolicyFailure
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.runtime.room.LobbyFactsProjector
import tserver.runtime.command.*
import java.lang.reflect.Proxy

/** Session and registry proofs only; the real official final-lock implementation has separate tests. */
class LobbyActionPolicyTest {
    @Test fun `registration without selection has no effect and preserves legacy no policy writes`() {
        val f = Fixture()
        var calls = 0
        f.runtime.forOwner("idle") { true }.registerLobbyActionGate("gate") { calls++; GateDecision.Deny(GateReason.POLICY) }
        f.settings = null
        f.rules = null
        f.locked = null
        f.nativeSupport = false
        assertEquals(OperationResult.Accepted, f.session.applyLobbyAction(f.request()))
        assertEquals(0, calls)
        assertEquals(1, f.fake.lobbyActions.size)
        assertEquals(0, f.guardedAttempts)
        assertFalse(f.runtime.diagnosticProviders().single().selected)
    }

    @Test fun `explicit finite selections are detached and preserve PolicySelection old constructor and components`() {
        val f = Fixture()
        val selection = linkedSetOf(PolicyId("owner", "gate"))
        f.runtime.selectLobbyActions(selection)
        selection.clear()
        assertEquals(setOf(PolicyId("owner", "gate")), f.runtime.lobbyActionSelection())
        assertThrows(UnsupportedOperationException::class.java) { (f.runtime.lobbyActionSelection() as MutableSet<*>).clear() }
        assertThrows(IllegalArgumentException::class.java) {
            f.runtime.selectLobbyActions((0..64).map { PolicyId("owner", "gate$it") }.toSet())
        }
        assertEquals(listOf(PolicyId("owner", "gate")), f.runtime.validateSelection())
        assertThrows(IllegalStateException::class.java) { f.runtime.requireValidSelection() }
        PolicySelection::class.java.getConstructor(PolicyId::class.java, PolicyId::class.java, Set::class.java, Set::class.java)
        val old = PolicySelection(null, null, setOf(PolicyId("old", "start")), emptySet())
        val (controller, end, start, admission) = old.copy()
        assertNull(controller); assertNull(end); assertEquals(old.startGates, start); assertTrue(admission.isEmpty())
        assertEquals(listOf("CONTROLLER", "START_GATE", "ADMISSION_GATE", "AUTOMATIC_END"),
            PolicyDomain.entries.take(4).map { it.name })
        assertEquals("LOBBY_ACTION_GATE", PolicyDomain.entries.last().name)
    }

    @Test fun `old PluginPolicies implementation inherits unsupported default method`() {
        val old = object : PluginPolicies {
            override fun registerController(name: String, policy: ControllerPolicy) = Registration { }
            override fun registerStartGate(name: String, policy: StartGatePolicy) = Registration { }
            override fun registerAdmissionGate(name: String, policy: AdmissionGatePolicy) = Registration { }
            override fun registerAutomaticEnd(name: String, policy: AutomaticEndPolicy) = Registration { }
        }
        assertThrows(UnsupportedCapabilityException::class.java) {
            old.registerLobbyActionGate("gate") { GateDecision.Allow }
        }
    }

    @Test fun `selected gates run once in deterministic conjunction and a deny wins`() {
        val f = Fixture()
        val calls = mutableListOf<String>()
        f.runtime.forOwner("z") { true }.registerLobbyActionGate("gate") { calls += "z"; GateDecision.Allow }
        f.runtime.forOwner("a") { true }.registerLobbyActionGate("gate") { calls += "a"; GateDecision.Allow }
        f.runtime.forOwner("b") { true }.registerLobbyActionGate("gate") { calls += "b"; GateDecision.Deny(GateReason.NOT_READY) }
        f.runtime.selectLobbyActions(linkedSetOf(PolicyId("z", "gate"), PolicyId("b", "gate"), PolicyId("a", "gate")))
        val result = f.runtime.evaluateLobbyAction(f.facts())
        assertEquals(GateDecision.Deny(GateReason.NOT_READY), result.decision)
        assertEquals(listOf("a", "b"), calls)
        assertEquals("b:gate", f.lobbyDiagnostic().provider)
        assertEquals("NOT_READY", f.lobbyDiagnostic().reason)
    }

    @Test fun `every selected allow is required but registered unused gates never run`() {
        val f = Fixture()
        val calls = mutableListOf<String>()
        f.runtime.forOwner("unused") { true }.registerLobbyActionGate("gate") { error("must not execute") }
        for (owner in listOf("b", "a")) f.runtime.forOwner(owner) { true }.registerLobbyActionGate("gate") {
            calls += owner; GateDecision.Allow
        }
        f.runtime.selectLobbyActions(setOf(PolicyId("a", "gate"), PolicyId("b", "gate")))
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request()))
        assertEquals(listOf("a", "b"), calls)
        assertEquals(1, f.guardedAttempts)
        assertEquals(1, f.fake.lobbyActions.size)
    }

    @Test fun `missing provider callback exception and Java null result all fail closed with safe codes`() {
        for ((policy, code) in listOf<Pair<LobbyActionGatePolicy?, String>>(
            null to "NOT_SELECTED",
            LobbyActionGatePolicy { error("secret-request-and-token") } to "CALLBACK_FAILED",
            nullPolicy() to "INVALID_RESULT",
        )) {
            val f = Fixture()
            if (policy != null) f.runtime.forOwner("owner") { true }.registerLobbyActionGate("gate", policy)
            f.runtime.selectLobbyActions(setOf(PolicyId("owner", "gate")))
            assertRejected(f.session.applyLobbyAction(f.request()), OperationFailureCode.POLICY_DENIED)
            assertEquals(code, f.lobbyDiagnostic().reason)
            assertFalse(f.runtime.diagnosticDecisions().toString().contains("secret"))
            assertTrue(f.fake.lobbyActions.isEmpty())
        }
    }

    @Test fun `a slow allow is rejected after cooperative budget and never retried`() {
        val f = Fixture()
        var calls = 0
        f.select { calls++; f.nanos += 100_000_001; GateDecision.Allow }
        val result = f.session.applyTrustedLobbyAction(f.request())
        assertRejected(result, OperationFailureCode.POLICY_DENIED)
        assertEquals("OVER_BUDGET", f.lobbyDiagnostic().reason)
        assertEquals(1, calls)
        assertEquals(0, f.guardedAttempts)
    }

    @Test fun `all selected lease activity is rechecked even if registry revision did not change`() {
        val f = Fixture()
        var active = true
        f.runtime.forOwner("first") { active }.registerLobbyActionGate("gate") { GateDecision.Allow }
        f.runtime.forOwner("last") { true }.registerLobbyActionGate("gate") { active = false; GateDecision.Allow }
        f.runtime.selectLobbyActions(setOf(PolicyId("first", "gate"), PolicyId("last", "gate")))
        val result = f.runtime.evaluateLobbyAction(f.facts())
        assertEquals(LobbyActionPolicyFailure.STALE_FACTS, result.failure)
        assertFalse(f.runtime.isCurrent(result))
    }

    @Test fun `registration close owner revoke new registration selection or scope change invalidates old decisions`() {
        for (mode in listOf("close", "revoke", "register", "selection", "scope")) {
            val f = Fixture()
            lateinit var registration: Registration
            registration = f.runtime.forOwner("owner") { true }.registerLobbyActionGate("gate") {
                when (mode) {
                    "close" -> registration.close()
                    "revoke" -> f.runtime.revokeOwner("owner")
                    "register" -> f.runtime.forOwner("new") { true }.registerLobbyActionGate("gate") { GateDecision.Allow }
                    "selection" -> f.runtime.selectLobbyActions(emptySet())
                    "scope" -> f.runtime.observeScope(f.scope.copy(instanceId = "replaced"))
                }
                GateDecision.Allow
            }
            f.runtime.selectLobbyActions(setOf(PolicyId("owner", "gate")))
            assertRejected(f.session.applyTrustedLobbyAction(f.request()), OperationFailureCode.STALE_FACTS)
            assertTrue(f.fake.lobbyActions.isEmpty(), mode)
            assertEquals(0, f.guardedAttempts, mode)
        }
    }

    @Test fun `runtime callback cannot recursively evaluate another lobby action`() {
        val f = Fixture()
        var calls = 0
        f.select { facts ->
            calls++
            assertEquals(LobbyActionPolicyFailure.REENTRANT, f.runtime.evaluateLobbyAction(facts).failure)
            GateDecision.Allow
        }
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request()))
        assertEquals(1, calls)
    }

    @Test fun `an allow proof ceases to be current when a provider becomes inactive later`() {
        val f = Fixture()
        var active = true
        f.runtime.forOwner("owner") { active }.registerLobbyActionGate("gate") { GateDecision.Allow }
        f.runtime.selectLobbyActions(setOf(PolicyId("owner", "gate")))
        val proof = f.runtime.evaluateLobbyAction(f.facts())
        assertTrue(f.runtime.isCurrent(proof))
        active = false
        assertFalse(f.runtime.isCurrent(proof))
    }

    @Test fun `immutable facts detach input list and reject attempted in callback mutation`() {
        val f = Fixture()
        val input = mutableListOf(f.publicMember())
        val facts = f.facts(input)
        input.clear()
        assertEquals(1, facts.roster.size)
        assertThrows(UnsupportedOperationException::class.java) { (facts.roster as MutableList<*>).clear() }
        f.select {
            assertThrows(UnsupportedOperationException::class.java) { (it.roster as MutableList<*>).clear() }
            assertEquals(3, it.roster.size)
            assertEquals(f.host.value, it.controller?.id)
            GateDecision.Allow
        }
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request()))
        assertEquals(3, f.lastExpected!!.members.size)
        assertFalse(f.lobbyDiagnostic().toString().contains("secret"))
    }

    @Test fun `native host self and trusted admin and plugin entries bind distinct actual provenance`() {
        val f = Fixture()
        val observed = mutableListOf<LobbyActionFacts>()
        f.select { observed += it; GateDecision.Allow }
        f.fake.pendingLobbyRequests += f.request(RoomActor.Player(f.host))
        f.fake.pendingLobbyRequests += f.request(RoomActor.Player(f.guest),
            LobbyAction.MovePlayer(f.guest, LobbyPosition.Slot(3), expectedSlot = 1, expectedJoinSequence = 2, selfService = true))
        assertTrue(f.session.processPendingRoomRequests(false).lobbyActions.all { it.result == OperationResult.Accepted })
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request()))
        assertEquals(OperationResult.Accepted, f.session.applyPluginLobbyAction("lease-owner", f.request(), f.expected()))
        assertEquals(OperationResult.Accepted, f.session.applyLobbyAction(f.request(RoomActor.Player(f.host))))
        assertEquals(listOf(LobbyActionSource.PLAYER, LobbyActionSource.PLAYER, LobbyActionSource.TRUSTED_HOST,
            LobbyActionSource.PLUGIN, LobbyActionSource.PLUGIN), observed.map { it.source })
        assertEquals(f.host.value, (observed[0].actor as LobbyActionActor.Player).member.id)
        assertEquals(f.guest.value, (observed[1].actor as LobbyActionActor.Player).member.id)
        assertEquals(LobbyActionActor.Plugin("lease-owner"), observed[3].actor)
        assertEquals(LobbyActionActor.Plugin(null), observed[4].actor)
        // A plugin entry cannot claim a player's authenticated source using a request field.
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
            f.session.applyPluginLobbyAction("lease-owner", f.request(RoomActor.Player(f.host)), f.expected()))
    }

    @Test fun `real built in map and moderation dispatch bind Console and Player instead of legacy plugin fallback`() {
        val f = Fixture()
        val observed = mutableListOf<LobbyActionFacts>()
        f.select { observed += it; GateDecision.Allow }
        f.fake.catalog = LobbyCatalog(f.fake.generation,
            listOf(LobbyMapOption(f.settings!!.map, "Map")), emptyList())
        val registry = CommandRegistry()
        registerMapCommands(registry, f.session)
        registerPlayerModerationCommands(registry, f.session)
        val dispatcher = CommandDispatcher(registry, CommandPermissionPolicy { _, _ -> true },
            CommandExecutionGuard { null }, CommandAdmissionPolicy { true })
        fun execute(text: String, source: CommandSource) {
            val replies = mutableListOf<CommandMessage>()
            dispatcher.submit(text, CommandInvocation(source, CommandScope(SessionId("fake"), f.fake.generation),
                CommandReply { replies += it }))
            dispatcher.drain()
            assertEquals(1, replies.size)
            assertEquals(if (text.startsWith("map set")) CommandStatus.SUCCESS else CommandStatus.ACCEPTED,
                replies.single().status, replies.single().text)
        }
        execute("map set skirmish map.tmx", CommandSource.Console)
        execute("removeai 3", CommandSource.Console)
        execute("kick 2", CommandSource.Console)
        execute("map set skirmish map.tmx", CommandSource.Player(f.host))
        execute("removeai 3", CommandSource.Player(f.host))
        execute("kick 2", CommandSource.Player(f.host))
        assertEquals(List(3) { LobbyActionSource.TRUSTED_HOST } + List(3) { LobbyActionSource.PLAYER }, observed.map { it.source })
        assertTrue(observed.take(3).all { it.actor == LobbyActionActor.TrustedHost })
        assertTrue(observed.drop(3).all { (it.actor as LobbyActionActor.Player).member.id == f.host.value })
    }

    @Test fun `all native and compatibility lobby entry points including moderation are denied before side effects`() {
        val f = Fixture()
        var calls = 0
        f.select { calls++; GateDecision.Deny(GateReason.POLICY) }
        f.fake.pendingLobbyRequests += f.request(RoomActor.Player(f.host))
        f.fake.pendingLobbyRequests += f.request(RoomActor.Player(f.guest), LobbyAction.SetTeam(f.guest, LobbyTeam.Auto, selfService = true))
        f.pendingKicks += f.kick(RoomActor.Player(f.host))
        val results = f.session.processPendingRoomRequests(false)
        assertEquals(2, results.lobbyActions.size)
        assertTrue(results.lobbyActions.all { it.result is OperationResult.Rejected })
        assertTrue(results.kicks.single().result is OperationResult.Rejected)
        assertRejected(f.session.applyTrustedLobbyAction(f.request()), OperationFailureCode.POLICY_DENIED)
        assertRejected(f.session.applyLobbyAction(f.request()), OperationFailureCode.POLICY_DENIED)
        assertRejected(f.session.applyPluginLobbyAction("owner", f.request(), f.expected()), OperationFailureCode.POLICY_DENIED)
        assertRejected(f.session.kickTrustedPlayer(f.kick()), OperationFailureCode.POLICY_DENIED)
        assertRejected(f.session.kickPlayer(f.kick()), OperationFailureCode.POLICY_DENIED)
        assertRejected(f.session.kickPluginPlayer("owner", f.kick(), f.expected()), OperationFailureCode.POLICY_DENIED)
        assertRejected(f.session.assignLobbyTeam(LobbyAssignment(f.guest, f.fake.generation, 2)), OperationFailureCode.POLICY_DENIED)
        assertRejected(f.session.disconnect(f.guest), OperationFailureCode.POLICY_DENIED)
        assertEquals(11, calls)
        assertEquals(0, f.guardedAttempts)
        assertTrue(f.fake.lobbyActions.isEmpty()); assertTrue(f.kicks.isEmpty())
    }

    @Test fun `typed intents cover settings AI removal explicit swap and implicit move occupant`() {
        val f = Fixture()
        val intents = mutableListOf<LobbyActionIntent>()
        f.select { intents += it.request; GateDecision.Allow }
        for (action in listOf(
            LobbyAction.AddAi,
            LobbyAction.UpdateSettings(LobbySettingsPatch(fixedTeams = false, allowSpectators = true)),
            LobbyAction.RemovePlayer(f.guest),
            LobbyAction.RemoveAi(LobbyMemberReference(f.ai, 3, 2)),
            LobbyAction.SwapPlayers(LobbyMemberReference(f.host, 1, 0), LobbyMemberReference(f.guest, 2, 1)),
            LobbyAction.SetTeam(f.guest, LobbyTeam.Fixed(2), expectedSlot = 1, expectedJoinSequence = 2),
            LobbyAction.MovePlayer(f.host, LobbyPosition.Slot(1), allowSwap = true),
        )) assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request(action = action)))
        assertEquals(OperationResult.Accepted, f.session.kickTrustedPlayer(f.kick()))
        assertEquals(8, intents.size)
        val move = intents.filterIsInstance<LobbyActionIntent.MovePlayer>().single()
        assertTrue(move.allowSwap)
        assertEquals(LobbyActionMemberRef(f.guest.value, 2, 1), move.destinationOccupant)
        assertEquals(f.host.value, move.target.id)
        assertEquals(1, intents.filterIsInstance<LobbyActionIntent.SwapPlayers>().size)
        assertEquals(1, intents.filterIsInstance<LobbyActionIntent.KickPlayer>().size)
        assertEquals(8, f.guardedAttempts)
    }

    @Test fun `callback changes to any member or rule cause fresh resample rejection not another callback`() {
        for (change in listOf<(Fixture) -> Unit>(
            { it.addArrival() },
            { it.fake.players = it.fake.players.map { p -> if (p.id == it.ai) p.copy(team = LobbyTeam.Fixed(7)) else p } },
            { it.settings = it.settings!!.copy(noNukes = true) },
            { it.rules = it.rules!!.copy(allowSpectators = false) },
            { it.fake.controller = it.guest },
            { it.fake.messageInstanceId = "replacement" },
        )) {
            val f = Fixture()
            var calls = 0
            f.select { calls++; change(f); GateDecision.Allow }
            assertRejected(f.session.applyTrustedLobbyAction(f.request()), OperationFailureCode.STALE_FACTS)
            assertEquals(1, calls)
            assertEquals(0, f.guardedAttempts)
            assertTrue(f.fake.lobbyActions.isEmpty())
        }
    }

    @Test fun `changes after runtime resample but before final locked write reject entire expected facts`() {
        for (change in listOf<(Fixture) -> Unit>(
            { it.addArrival() },
            { it.settings = it.settings!!.copy(sharedControl = true) },
            { it.rules = it.rules!!.copy(capacity = 9) },
            { it.fake.players = it.fake.players.map { p -> if (p.id == it.guest) p.copy(joinSequence = 999) else p } },
        )) {
            val f = Fixture()
            var calls = 0
            f.select { calls++; GateDecision.Allow }
            f.beforeCommit = { change(f) }
            assertRejected(f.session.applyTrustedLobbyAction(f.request()), OperationFailureCode.STALE_FACTS)
            assertEquals(1, calls)
            assertEquals(1, f.guardedAttempts)
            assertTrue(f.fake.lobbyActions.isEmpty())
            assertNotNull(f.lastExpected)
        }
    }

    @Test fun `kick uses same complete final guard including rules unrelated to the target`() {
        val f = Fixture()
        f.select { GateDecision.Allow }
        f.beforeCommit = { f.settings = f.settings!!.copy(noNukes = true) }
        assertRejected(f.session.kickTrustedPlayer(f.kick()), OperationFailureCode.STALE_FACTS)
        assertEquals(1, f.guardedAttempts)
        assertTrue(f.kicks.isEmpty())
    }

    @Test fun `unsupported final guard never falls back to unguarded writes`() {
        val f = Fixture()
        f.select { GateDecision.Allow }
        f.finalGuardSupported = false
        assertEquals(RejectReason.UNSUPPORTED, (f.session.applyTrustedLobbyAction(f.request()) as OperationResult.Rejected).reason)
        assertTrue(f.fake.lobbyActions.isEmpty())
        f.runtime.selectLobbyActions(emptySet())
        assertEquals(RejectReason.UNSUPPORTED,
            (f.session.applyPluginLobbyAction("owner", f.request(), f.expected()) as OperationResult.Rejected).reason)
        assertTrue(f.fake.lobbyActions.isEmpty())
    }

    @Test fun `missing facts and unsupported native capability never invoke policy or writer`() {
        for (missing in listOf("settings", "rules", "teams", "fixed", "spectators", "capacity", "scope", "snapshot", "support")) {
            val f = Fixture()
            var calls = 0
            f.select { calls++; GateDecision.Allow }
            when (missing) {
                "settings" -> f.settings = null
                "rules" -> f.rules = null
                "teams" -> f.locked = null
                "fixed" -> f.rules = f.rules!!.copy(fixedTeams = null)
                "spectators" -> f.rules = f.rules!!.copy(allowSpectators = null)
                "capacity" -> f.rules = f.rules!!.copy(capacity = null)
                "scope" -> f.messageAvailable = false
                "snapshot" -> f.failSnapshot = true
                "support" -> f.nativeSupport = false
            }
            assertTrue(f.session.applyTrustedLobbyAction(f.request()) is OperationResult.Rejected, missing)
            assertEquals(0, calls, missing)
            assertTrue(f.fake.lobbyActions.isEmpty(), missing)
        }
    }

    @Test fun `no controller is a valid sampled state not automatically unavailable`() {
        val f = Fixture()
        f.fake.controller = null
        f.select { assertNull(it.controller); GateDecision.Allow }
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request()))
    }

    @Test fun `phase generation and full replacement scope changing in callback never reach the writer`() {
        for (change in listOf<(Fixture) -> Unit>(
            { it.fake.phase = EnginePhase.IN_MATCH },
            { it.fake.generation = MatchGeneration(2) },
        )) {
            val f = Fixture()
            var calls = 0
            f.select { calls++; change(f); GateDecision.Allow }
            assertTrue(f.session.applyTrustedLobbyAction(f.request()) is OperationResult.Rejected)
            assertEquals(1, calls)
            assertEquals(0, f.guardedAttempts)
            assertTrue(f.fake.lobbyActions.isEmpty())
        }
    }

    @Test fun `gate callback is read only for apply start kick close return assignment disconnect and chat`() {
        val f = Fixture()
        var calls = 0
        f.select {
            calls++
            assertEquals(Thread.currentThread(), f.roomThread)
            val operations = listOf(
                f.session.applyLobbyAction(f.request()),
                f.session.applyTrustedLobbyAction(f.request()),
                f.session.applyPluginLobbyAction("owner", f.request(), f.expected()),
                f.session.kickPlayer(f.kick()),
                f.session.kickTrustedPlayer(f.kick()),
                f.session.startMatch(),
                f.session.requestStartMatch(f.host, f.fake.generation),
                f.session.refreshRoomController(),
                f.session.openLobby(),
                f.session.load(),
                f.session.returnToLobby(),
                f.session.destroy(),
                f.session.assignLobbyTeam(LobbyAssignment(f.guest, f.fake.generation, 2)),
                f.session.disconnect(f.guest),
                f.session.sendChat("must-not-send"),
                f.session.sendPrivateChat(f.guest, f.fake.generation, "must-not-send"),
            )
            assertTrue(operations.all { result -> result is OperationResult.Rejected })
            assertTrue(f.session.processPendingRoomRequests(false).lobbyActions.isEmpty())
            assertEquals(tserver.game.UnitSpawnSubmission.Rejected(UnitGameplayFailure.NOT_READY),
                f.session.spawnGuardedUnit(GuardedUnitSpawnRequest(
                    GameplayContext(SessionId("fake"), f.fake.generation, f.fake.epoch),
                    MatchParticipantId("participant"), 0, "tank", 1.0, 2.0)))
            GateDecision.Allow
        }
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request()))
        assertEquals(1, calls)
        assertEquals(1, f.fake.lobbyActions.size)
        assertEquals(0, f.fake.startCalls)
        assertEquals(EnginePhase.LOBBY, f.fake.phase)
        assertTrue(f.kicks.isEmpty()); assertTrue(f.fake.chats.isEmpty()); assertTrue(f.fake.privateChats.isEmpty())
    }

    @Test fun `revoked initiating plugin after allow is rejected even if policy provider remains active`() {
        val f = Fixture()
        var active = true
        f.select { active = false; GateDecision.Allow }
        assertRejected(f.session.applyPluginLobbyAction("writer", f.request(), f.expected()) { active }, OperationFailureCode.STALE_FACTS)
        assertTrue(f.fake.lobbyActions.isEmpty())
        assertEquals(0, f.guardedAttempts)
    }

    @Test fun `stale initiating exact facts are rejected before any provider runs`() {
        val f = Fixture()
        val expected = f.expected()
        f.addArrival()
        var calls = 0
        f.select { calls++; GateDecision.Allow }
        assertRejected(f.session.applyPluginLobbyAction("writer", f.request(), expected), OperationFailureCode.STALE_FACTS)
        assertEquals(0, calls)
    }

    @Test fun `allow cannot bypass actor authority locked self fixed team and exact AI swap identity rules`() {
        val f = Fixture()
        var calls = 0
        f.select { calls++; GateDecision.Allow }
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), f.session.applyTrustedLobbyAction(f.request(RoomActor.Player(f.guest))))
        f.locked = true
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED), f.session.applyTrustedLobbyAction(f.request(RoomActor.Player(f.host),
            LobbyAction.MovePlayer(f.host, LobbyPosition.Slot(3), selfService = true))))
        f.locked = false
        f.rules = f.rules!!.copy(fixedTeams = true)
        assertRejected(f.session.applyTrustedLobbyAction(f.request(action = LobbyAction.SetTeam(f.guest, LobbyTeam.Auto))), OperationFailureCode.POLICY_DENIED)
        f.rules = f.rules!!.copy(fixedTeams = false)
        assertRejected(f.session.applyTrustedLobbyAction(f.request(action = LobbyAction.RemoveAi(LobbyMemberReference(f.guest, 2, 1)))), OperationFailureCode.STALE_FACTS)
        assertRejected(f.session.applyTrustedLobbyAction(f.request(action = LobbyAction.SwapPlayers(
            LobbyMemberReference(f.host, 1, 0), LobbyMemberReference(f.guest, 999, 1)))), OperationFailureCode.STALE_FACTS)
        assertEquals(0, calls)
        assertTrue(f.fake.lobbyActions.isEmpty())
    }

    @Test fun `lobby gate does not grant in match kick permission or intercept existing authorized path`() {
        val f = Fixture()
        f.select { error("lobby callback must not run during match") }
        f.fake.phase = EnginePhase.IN_MATCH
        assertEquals(OperationResult.Rejected(RejectReason.NOT_AUTHORIZED),
            f.session.kickTrustedPlayer(f.kick(RoomActor.Player(f.guest)).copy(target = f.host)))
        assertEquals(OperationResult.Accepted, f.session.kickTrustedPlayer(f.kick(RoomActor.Player(f.host))))
        assertEquals(1, f.kicks.size)
        assertEquals(0, f.guardedAttempts)
    }

    @Test fun `successful production open warms catalogue before first public lobby snapshot without a map command`() {
        val f = Fixture()
        f.fake.phase = EnginePhase.ABSENT
        val maps = mutableListOf(LobbyMapOption(f.settings!!.map, "Actual map"))
        f.fake.catalog = LobbyCatalog(f.fake.generation, maps, emptyList())
        assertEquals(OperationResult.Accepted, f.session.openLobby())
        assertEquals(1, f.catalogReads)
        val first = LobbyFactsProjector.project(f.scope, f.session.snapshot(), f.session.cachedLobbyCatalog(),
            f.session.lobbyOperationSupport(), 1)
        assertNotNull(first.catalog)
        assertEquals(1, first.catalog!!.maps.size)
        maps.clear()
        assertEquals(1, f.session.cachedLobbyCatalog()!!.maps.size, "Cache is detached from backend mutable lists")
        repeat(3) { f.session.snapshot(); f.session.captureRoomInput(pollEndLifecycle = false) }
        assertEquals(1, f.catalogReads, "No per-loop catalogue work")
    }

    @Test fun `new generation is warmed once at host input boundary and never from ordinary snapshot or gate readback`() {
        val f = Fixture()
        f.fake.catalog = LobbyCatalog(f.fake.generation, listOf(LobbyMapOption(f.settings!!.map, "Map")), emptyList())
        f.session.captureRoomInput(pollEndLifecycle = false)
        assertEquals(1, f.catalogReads)
        f.fake.generation = MatchGeneration(2)
        f.fake.players = f.fake.players.map { it.copy(generation = f.fake.generation) }
        f.fake.catalog = f.fake.catalog!!.copy(generation = f.fake.generation)
        f.session.snapshot()
        assertEquals(1, f.catalogReads)
        assertNull(f.session.cachedLobbyCatalog())
        f.session.captureRoomInput(pollEndLifecycle = false)
        assertEquals(2, f.catalogReads)
        assertEquals(f.fake.generation, f.session.cachedLobbyCatalog()!!.generation)
        f.session.captureRoomInput(pollEndLifecycle = false)
        assertEquals(2, f.catalogReads)
    }

    @Test fun `missing catalogue is not retried on every lobby loop`() {
        val f = Fixture()
        repeat(4) { f.session.captureRoomInput(pollEndLifecycle = false) }
        assertNull(f.session.cachedLobbyCatalog())
        assertEquals(1, f.catalogReads)
    }

    @Test fun `explicit cached catalog reads never scan from lobby fact collection`() {
        val f = Fixture()
        f.select { assertNull(f.session.cachedLobbyCatalog()); GateDecision.Allow }
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request()))
        assertEquals(0, f.catalogReads)
        f.session.lobbyCatalog()
        assertEquals(1, f.catalogReads)
    }

    private fun nullPolicy(): LobbyActionGatePolicy = Proxy.newProxyInstance(
        LobbyActionGatePolicy::class.java.classLoader, arrayOf(LobbyActionGatePolicy::class.java),
    ) { _, _, _ -> null } as LobbyActionGatePolicy

    private fun assertRejected(result: OperationResult, code: OperationFailureCode) {
        assertTrue(result is OperationResult.Rejected, result.toString())
        assertEquals(code, (result as OperationResult.Rejected).detail?.code)
        assertEquals("true", result.detail?.context?.get(EXECUTION_NOT_STARTED))
    }

    @Test fun newRuleFactsAndIntentsReachBothHostAndPluginPoliciesWithoutLoss() {
        val f = Fixture()
        f.rules = LobbyRulesObservation(false, true, 10, true, true, 500)
        val observed = mutableListOf<LobbyActionFacts>()
        f.select { observed += it; GateDecision.Allow }
        val patch = LobbySettingsPatch(noNukes = true, revealedMap = false, roomLocked = false, unitCap = 600)
        val request = f.request(action = LobbyAction.UpdateSettings(patch))
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(request))
        assertEquals(OperationResult.Accepted, f.session.applyPluginLobbyAction("writer", request, f.expected()))
        assertEquals(listOf(LobbyActionSource.TRUSTED_HOST, LobbyActionSource.PLUGIN), observed.map { it.source })
        observed.forEach { facts ->
            assertEquals(LobbyActionRules(false, false, true, 10, true, true, 500), facts.rules)
            val intent = facts.request as LobbyActionIntent.UpdateSettings
            assertEquals(LobbyActionSettingsPatch(noNukes = true, revealedMap = false, roomLocked = false, unitCap = 600), intent.patch)
        }
        assertEquals(2, f.guardedAttempts)
        assertEquals(2, f.fake.lobbyActions.size)
        assertEquals(f.rules, f.lastExpected?.rules)
    }

    @Test fun newRulePolicyDenyPreventsAnEntireMixedPatchFromBeingWritten() {
        val f = Fixture()
        f.rules = LobbyRulesObservation(false, true, 10, false, false, 500)
        var observed: LobbyActionFacts? = null
        f.select { facts ->
            observed = facts
            val patch = (facts.request as LobbyActionIntent.UpdateSettings).patch
            if (patch.roomLocked == true && patch.unitCap == 600 && patch.revealedMap == true)
                GateDecision.Deny(GateReason.POLICY) else GateDecision.Allow
        }
        val patch = LobbySettingsPatch(noNukes = true, revealedMap = true, roomLocked = true, unitCap = 600)
        assertRejected(f.session.applyPluginLobbyAction("writer", f.request(action = LobbyAction.UpdateSettings(patch)), f.expected()),
            OperationFailureCode.POLICY_DENIED)
        assertNotNull(observed)
        assertEquals(0, f.guardedAttempts); assertTrue(f.fake.lobbyActions.isEmpty())
    }

    @Test fun optionalRuleMutationsAfterAnAllowInvalidateThePolicyProofBeforeWrite() {
        for (change in listOf<(LobbyRulesObservation) -> LobbyRulesObservation>(
            { it.copy(revealedMap = true) }, { it.copy(roomLocked = true) }, { it.copy(unitCap = 600) },
            { it.copy(revealedMap = null) }, { it.copy(roomLocked = null) }, { it.copy(unitCap = null) })) {
            val f = Fixture(); f.rules = LobbyRulesObservation(false, true, 10, false, false, 500)
            var calls = 0
            f.select { calls++; f.rules = f.rules?.let(change); GateDecision.Allow }
            assertRejected(f.session.applyTrustedLobbyAction(f.request(action = LobbyAction.UpdateSettings(
                LobbySettingsPatch(noNukes = true)))), OperationFailureCode.STALE_FACTS)
            assertEquals(1, calls); assertTrue(f.fake.lobbyActions.isEmpty()); assertEquals(0, f.guardedAttempts)
        }
    }

    @Test fun oldBackendUnknownNewRulesStillParticipateInExistingRulePolicies() {
        val f = Fixture(); var calls = 0
        f.select { facts ->
            calls++
            assertNull(facts.rules.revealedMap); assertNull(facts.rules.roomLocked); assertNull(facts.rules.unitCap)
            val patch = (facts.request as LobbyActionIntent.UpdateSettings).patch
            assertNull(patch.revealedMap); assertNull(patch.roomLocked); assertNull(patch.unitCap)
            assertEquals(true, patch.noNukes)
            GateDecision.Allow
        }
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request(action =
            LobbyAction.UpdateSettings(LobbySettingsPatch(noNukes = true)))))
        assertEquals(1, calls); assertEquals(1, f.guardedAttempts)
    }

    @Test fun invalidUnitCapsCannotReachPoliciesThroughDirectHostOrPluginEntries() {
        for (cap in listOf(0, -1, 1_000_001, Int.MIN_VALUE, Int.MAX_VALUE)) {
            val f = Fixture(); f.rules = LobbyRulesObservation(false, true, 10, false, false, 500)
            var calls = 0; f.select { calls++; GateDecision.Allow }
            val request = f.request(action = LobbyAction.UpdateSettings(LobbySettingsPatch(revealedMap = true, unitCap = cap)))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT), f.session.applyTrustedLobbyAction(request))
            assertEquals(OperationResult.Rejected(RejectReason.INVALID_ARGUMENT),
                f.session.applyPluginLobbyAction("writer", request, f.expected()))
            assertEquals(0, calls); assertEquals(0, f.guardedAttempts); assertTrue(f.fake.lobbyActions.isEmpty())
        }
    }

    @Test fun requestedUnknownNewRulesRejectBeforePolicyOrDirectBackendWhileOldRulesRemainUsable() {
        for (withPolicy in listOf(false, true)) {
            for (patch in listOf(LobbySettingsPatch(revealedMap = true), LobbySettingsPatch(roomLocked = false),
                LobbySettingsPatch(unitCap = 500), LobbySettingsPatch(noNukes = true, roomLocked = true))) {
                val f = Fixture(); var calls = 0
                if (withPolicy) f.select { calls++; GateDecision.Allow }
                val request = f.request(action = LobbyAction.UpdateSettings(patch))
                assertRejected(f.session.applyTrustedLobbyAction(request), OperationFailureCode.FACTS_UNAVAILABLE)
                assertRejected(f.session.applyPluginLobbyAction("writer", request, f.expected()), OperationFailureCode.FACTS_UNAVAILABLE)
                assertEquals(0, calls); assertEquals(0, f.guardedAttempts); assertTrue(f.fake.lobbyActions.isEmpty())
                assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request(action =
                    LobbyAction.UpdateSettings(LobbySettingsPatch(noNukes = true)))))
                assertEquals(if (withPolicy) 1 else 0, calls)
                assertEquals(1, f.fake.lobbyActions.size)
            }
        }
    }

    @Test fun knownNewFieldsCanBeWrittenWhenOtherOptionalFieldsAreUnknown() {
        val f = Fixture(); f.rules = LobbyRulesObservation(false, true, 10, false, null, null)
        var calls = 0
        f.select { facts ->
            calls++
            assertEquals(false, facts.rules.revealedMap)
            assertNull(facts.rules.roomLocked); assertNull(facts.rules.unitCap)
            GateDecision.Allow
        }
        assertEquals(OperationResult.Accepted, f.session.applyTrustedLobbyAction(f.request(action =
            LobbyAction.UpdateSettings(LobbySettingsPatch(revealedMap = true)))))
        assertEquals(1, calls); assertEquals(1, f.guardedAttempts)
    }

    @Test fun invalidObservedCapCannotServeAsEvidenceForAValidRequestedCap() {
        for (observed in listOf(0, -1, 1_000_001)) {
            val f = Fixture(); f.rules = LobbyRulesObservation(false, true, 10, false, false, observed)
            var calls = 0; f.select { calls++; GateDecision.Allow }
            assertRejected(f.session.applyTrustedLobbyAction(f.request(action = LobbyAction.UpdateSettings(
                LobbySettingsPatch(unitCap = 500)))), OperationFailureCode.FACTS_UNAVAILABLE)
            assertEquals(0, calls); assertEquals(0, f.guardedAttempts); assertTrue(f.fake.lobbyActions.isEmpty())
        }
    }

    private class Fixture {
        val roomThread: Thread = Thread.currentThread()
        val host = PlayerId("secret-host")
        val guest = PlayerId("secret-guest")
        val ai = PlayerId("ai")
        val room = RoomRef(ServerRef(ClusterId("cluster"), ServerId("server")), RoomInstanceId("room"))
        var nanos = 0L
        val runtime = RoomPolicyRuntime(room, nanoTime = { nanos })
        val fake = FakeGame().apply {
            phase = EnginePhase.LOBBY
            controller = host
            players = listOf(
                PlayerView(host, generation, 0, true, true, 1, team = LobbyTeam.Fixed(0), ai = false, spectator = false),
                PlayerView(guest, generation, 1, true, true, 2, team = LobbyTeam.Fixed(1), ai = false, spectator = false),
                PlayerView(ai, generation, 2, true, false, 3, team = LobbyTeam.Fixed(0), ai = true, spectator = false),
            )
        }
        val scope get() = MessageScope("fake", fake.messageInstanceId, fake.generation.value, RoomPhase.LOBBY)
        var settings: LobbySettings? = LobbySettings(LobbyMapSelection(LobbyMapType.SKIRMISH, LobbyMapId("map.tmx")),
            AiDifficulty.NORMAL, StartingUnitsId("1"), FogMode.BASIC, StartingCredits.Default, 1f, false, false)
        var rules: LobbyRulesObservation? = LobbyRulesObservation(false, true, 10)
        var locked: Boolean? = false
        var nativeSupport = true
        var messageAvailable = true
        var failSnapshot = false
        var finalGuardSupported = true
        var beforeCommit: (() -> Unit)? = null
        var guardedAttempts = 0
        var catalogReads = 0
        var lastExpected: LobbyWritePrecondition? = null
        val pendingKicks = mutableListOf<PlayerKickRequest>()
        val kicks = mutableListOf<PlayerKickRequest>()
        val observation = object : MatchObservation {
            override fun snapshot(): MatchSnapshot {
                if (failSnapshot) error("sampling unavailable")
                return raw()
            }
            override fun lobbyCatalog(): LobbyCatalog? { catalogReads++; return fake.catalog }
        }
        val control = object : RoomControl by fake {
            override fun supportsNativeLobbyGate() = nativeSupport
            override fun lobbyOperationSupport() = LobbyOperationKind.entries.toSet()
            override fun messageSnapshot() = if (messageAvailable) fake.messageSnapshot() else null
            override fun drainKickRequests() = pendingKicks.toList().also { pendingKicks.clear() }
            override fun kickPlayer(request: PlayerKickRequest): OperationResult {
                kicks += request; return OperationResult.Accepted
            }
            override fun applyGuardedLobbyAction(request: LobbyRequest, expected: LobbyWritePrecondition): OperationResult =
                guarded(expected) { fake.applyLobbyAction(request) }
            override fun kickGuardedPlayer(request: PlayerKickRequest, expected: LobbyWritePrecondition): OperationResult =
                guarded(expected) { kicks += request; OperationResult.Accepted }
        }
        val session = GameSession(GamePorts(fake, observation, fake, control, fake), policyRuntime = runtime)
        init { runtime.observeScope(scope) }

        fun raw() = fake.snapshot().copy(lobbySettings = settings, lobbyRules = rules, teamsLocked = locked)
        fun expected() = LobbyFactsProjector.precondition(scope, raw())
        fun request(actor: RoomActor = RoomActor.Server, action: LobbyAction = LobbyAction.AddAi) = LobbyRequest(actor, fake.generation, action)
        fun kick(actor: RoomActor = RoomActor.Server) = PlayerKickRequest(actor, SessionId("fake"), fake.generation, guest, "private moderation reason")
        fun select(policy: LobbyActionGatePolicy) {
            runtime.forOwner("owner") { true }.registerLobbyActionGate("gate", policy)
            runtime.selectLobbyActions(setOf(PolicyId("owner", "gate")))
        }
        fun addArrival() { fake.players = fake.players + PlayerView(PlayerId("new"), fake.generation, 3, true, true, 4,
            team = LobbyTeam.Fixed(1), ai = false, spectator = false) }
        fun lobbyDiagnostic() = runtime.diagnosticDecisions().single { it.domain == "LOBBY_ACTION_GATE" }
        fun publicMember() = LobbyActionMember(LobbyActionMemberRef(host.value, 1, 0), fake.generation.value, true, true,
            false, false, LobbyActionTeam.Fixed(0))
        fun facts(roster: List<LobbyActionMember> = listOf(publicMember())) = LobbyActionFacts(room, scope, 1, runtime.revision(),
            LobbyActionSource.TRUSTED_HOST, LobbyActionActor.TrustedHost, LobbyActionIntent.AddAi, roster,
            null, LobbyActionSettings(tserver.api.LobbyMapSelection(tserver.api.LobbyMapType.SKIRMISH, "map.tmx"),
                tserver.api.LobbyAiDifficulty.NORMAL, "1", tserver.api.LobbyFogMode.BASIC, tserver.api.LobbyStartingCredits.Default,
                1f, false, false), LobbyActionRules(false, false, true, 10))

        private fun guarded(expected: LobbyWritePrecondition, action: () -> OperationResult): OperationResult {
            guardedAttempts++
            lastExpected = expected
            assertFalse(runtime.lobbyActionCallbackActive(), "No plugin callbacks execute at the final write boundary")
            beforeCommit?.invoke()
            if (!finalGuardSupported) return OperationResult.Rejected(RejectReason.UNSUPPORTED)
            if (fake.phase != EnginePhase.LOBBY || expected != expected()) return OperationResult.Rejected(RejectReason.INVALID_STATE,
                OperationRejectionDetail(OperationFailureCode.STALE_FACTS, "test-final-lock", mapOf(EXECUTION_NOT_STARTED to "true")))
            return action()
        }
    }
}
