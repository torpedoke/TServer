package tserver.runtime.plugin

import example.plugin.RoomLifecycleProbePlugin
import example.plugin.RoomLobbyGateConfiguredProbe
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.*
import tserver.api.policy.*
import tserver.api.room.RoomComponentDefinition
import tserver.game.*
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.PluginTestJars
import tserver.runtime.command.SessionCommands
import tserver.runtime.policy.RoomPolicyRuntime
import tserver.runtime.room.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** No fake grants everything: each case declares only its real test backend operation set. */
class RoomLobbyConfigurationDiagnosticsTest {
    @TempDir lateinit var root: Path
    private val server = ServerRef(ClusterId("test"), ServerId("lobby-config"))
    private fun ref() = RoomRef(server, RoomInstanceId(UUID.randomUUID().toString()))
    private fun catalog(): PluginCatalog {
        PluginTestJars.write(root, id = "probe", main = RoomLifecycleProbePlugin::class.java)
        return PluginCatalog.scan(root).also { assertEquals(1, it.descriptors.size) }
    }
    private fun forgetContext() { System.getProperties().remove(root.resolve("probe").toAbsolutePath().toString() + ".context") }
    private fun context(): PluginContext = requireNotNull(System.getProperties()[root.resolve("probe").toAbsolutePath().toString() + ".context"] as? PluginContext)
    private fun session(game: FakeGame, supported: Set<LobbyOperationKind> = emptySet(), nativeGate: Boolean = false,
        policies: RoomPolicyRuntime? = null): GameSession {
        val control = object : RoomControl by game {
            override fun lobbyOperationSupport() = supported
            override fun supportsNativeLobbyGate() = nativeGate
        }
        return GameSession(game.ports().copy(room = control), policyRuntime = policies)
    }

    @Test fun membersAndModerationRequireActualSupportNotJustSessionPresence() {
        val cases = listOf(
            RoomWriteSelection(members = "probe") to emptySet<LobbyOperationKind>(),
            RoomWriteSelection(members = "probe") to setOf(LobbyOperationKind.ADD_AI),
            RoomWriteSelection(members = "probe") to setOf(LobbyOperationKind.REMOVE_AI),
            RoomWriteSelection(moderation = "probe") to setOf(LobbyOperationKind.ADD_AI, LobbyOperationKind.REMOVE_AI),
            RoomWriteSelection(teams = "probe") to emptySet<LobbyOperationKind>(),
            RoomWriteSelection(settings = "probe") to emptySet<LobbyOperationKind>(),
        )
        val catalog = catalog()
        for ((writers, support) in cases) {
            val game = FakeGame().apply { phase = EnginePhase.LOBBY }
            SessionCommands(session(game, support)).use { commands ->
                RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
                    roomRef = ref(), commands = commands, lobbyWriters = writers).use { host ->
                    assertTrue(host.open() is RoomResult.Rejected, writers.toString())
                    assertEquals("LOBBY_WRITER_UNSUPPORTED", host.lastFailure)
                    assertTrue(host.enabledPluginIds().isEmpty())
                    assertNotEquals(AdmissionDecision.OPEN, host.room?.admissionDecision())
                    assertFalse(Files.exists(root.resolve("probe/enabled.txt")), "Unsupported writers must fail before onEnable")
                    val diagnostic = host.diagnostics()
                    assertEquals(writers.members, diagnostic.writers!!.members)
                    assertEquals(writers.moderation, diagnostic.writers!!.moderation)
                    assertTrue(diagnostic.plugins.single().required)
                    assertEquals("LOBBY_WRITER_UNSUPPORTED", diagnostic.plugins.single().state)
                    assertTrue(diagnostic.providers.filter { it.domain.endsWith("_WRITER") }.all { !it.authorized && !it.active })
                }
            }
        }
    }

    @Test fun supportedMembersAndModerationAreSingleOwnersAndPublishAllFourDomains() {
        val catalog = catalog()
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val support = setOf(LobbyOperationKind.ADD_AI, LobbyOperationKind.REMOVE_AI, LobbyOperationKind.KICK_PLAYER)
        SessionCommands(session(game, support)).use { commands ->
            RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
                roomRef = ref(), commands = commands, lobbyWriters = RoomWriteSelection(members = "probe", moderation = "probe")).use { host ->
                try {
                    assertTrue(host.open() is RoomResult.Value)
                    assertEquals(AdmissionDecision.OPEN, host.room!!.admissionDecision())
                    val diagnostic = host.diagnostics()
                    assertNull(diagnostic.writers!!.teams)
                    assertNull(diagnostic.writers!!.settings)
                    assertEquals("probe", diagnostic.writers!!.members)
                    assertEquals("probe", diagnostic.writers!!.moderation)
                    assertTrue(diagnostic.plugins.single().required)
                    assertEquals(setOf("LOBBY_MEMBERS_WRITER", "LOBBY_MODERATION_WRITER"), diagnostic.providers.filter { it.domain.endsWith("_WRITER") }.map { it.domain }.toSet())
                    assertTrue(diagnostic.providers.filter { it.domain.endsWith("_WRITER") }.all { it.selected && it.authorized && it.active })
                    val lobby = context().roomAutomation.lobbyAutomation
                    host.close()
                    assertNotNull(host.diagnostics().automation, "Terminal diagnostics retain the last bounded coordinator counters")
                    assertThrows(IllegalStateException::class.java) { lobby.operation(LobbyOperationId("old")) }
                    assertThrows(IllegalStateException::class.java) { lobby.cancel(LobbyOperationId("old")) }
                } finally { forgetContext() }
            }
        }
    }

    @Test fun noWriterAndNoGateNeedsNoFabricatedBackendSupport() {
        val catalog = catalog()
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        assertTrue(game.lobbyOperationSupport().isEmpty())
        assertFalse(game.supportsNativeLobbyGate())
        SessionCommands(session(game)).use { commands ->
            RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
                roomRef = ref(), commands = commands).use { host ->
                try {
                    assertTrue(host.open() is RoomResult.Value)
                    val diagnostic = host.diagnostics()
                    assertEquals(tserver.api.application.RoomWriterDiagnostic(null, null, null, null), diagnostic.writers)
                    assertTrue(diagnostic.providers.none { it.domain.endsWith("_WRITER") })
                } finally { forgetContext() }
            }
        }
    }

    @Test fun unsupportedNativeGateFailsBeforeEnableAndAdmission() {
        val catalog = catalog()
        val ref = ref()
        val policies = RoomPolicyRuntime(ref)
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val selected = setOf(PolicyId("probe", "guard"))
        SessionCommands(session(game, nativeGate = false, policies = policies)).use { commands ->
            RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
                roomRef = ref, policyRuntime = policies, commands = commands, lobbyActionGates = selected,
                policyGrants = mapOf("probe" to setOf(PolicyDomain.LOBBY_ACTION_GATE))).use { host ->
                assertTrue(host.open() is RoomResult.Rejected)
                assertEquals(selected, policies.lobbyActionSelection())
                assertEquals("NATIVE_LOBBY_GATE_UNSUPPORTED", host.lastFailure)
                assertFalse(Files.exists(root.resolve("probe/enabled.txt")))
                assertNotEquals(AdmissionDecision.OPEN, host.room?.admissionDecision())
            }
        }
        policies.close()
    }

    @Test fun selectedGateMustRegisterBeforeAdmissionEvenOnSupportedBackend() {
        val catalog = catalog()
        val ref = ref()
        val policies = RoomPolicyRuntime(ref)
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        SessionCommands(session(game, nativeGate = true, policies = policies)).use { commands ->
            RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
                roomRef = ref, policyRuntime = policies, commands = commands,
                lobbyActionGates = setOf(PolicyId("probe", "guard")),
                policyGrants = mapOf("probe" to setOf(PolicyDomain.LOBBY_ACTION_GATE))).use { host ->
                try {
                    assertTrue(host.open() is RoomResult.Rejected)
                    assertTrue(Files.exists(root.resolve("probe/enabled.txt")))
                    assertNotEquals(AdmissionDecision.OPEN, host.room?.admissionDecision())
                    assertTrue(host.diagnostics().plugins.single().required)
                } finally { forgetContext() }
            }
        }
        policies.close()
    }

    @Test fun selectedGateRegistersInTheExistingRuntimeBeforeAdmissionAndHasPublicDiagnostics() {
        PluginTestJars.write(root, id = "probe", main = RoomLobbyGateConfiguredProbe::class.java)
        val catalog = PluginCatalog.scan(root).also { assertEquals(1, it.descriptors.size) }
        val ref = ref()
        val policies = RoomPolicyRuntime(ref)
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        val selected = mutableSetOf(PolicyId("probe", "guard"))
        var selectedBeforeEnable = false
        val component = RoomComponentId("core.gate-proof")
        val builder = RoomCompositionBuilder().apply {
            registerHostComponent(RoomComponentDefinition(component, emptySet())) {
                object : tserver.api.room.RoomComponent {
                    override fun start(context: tserver.api.room.RoomComponentContext) {
                        selectedBeforeEnable = policies.lobbyActionSelection() == setOf(PolicyId("probe", "guard"))
                    }
                    override fun step() {}
                    override fun close(context: tserver.api.room.RoomCleanupContext) {}
                }
            }
        }
        SessionCommands(session(game, nativeGate = true, policies = policies)).use { commands ->
            RoomCompositionPluginHost(root, catalog, builder, server, StandardRoomTypes.ROOM,
                roomRef = ref, policyRuntime = policies, commands = commands, components = setOf(component),
                lobbyActionGates = selected, policyGrants = mapOf("probe" to setOf(PolicyDomain.LOBBY_ACTION_GATE))).use { host ->
                selected.clear()
                assertTrue(host.open() is RoomResult.Value)
                assertTrue(selectedBeforeEnable)
                assertTrue(Files.exists(root.resolve("probe/registered-gate.txt")))
                assertEquals(AdmissionDecision.OPEN, host.room!!.admissionDecision())
                assertTrue(policies.validateSelection().isEmpty())
                val diagnostic = host.diagnostics()
                val provider = diagnostic.providers.single { it.domain == "LOBBY_ACTION_GATE" }
                assertEquals("probe:guard", provider.id)
                assertTrue(provider.registered && provider.selected && provider.authorized && provider.active)
                assertTrue(diagnostic.plugins.single().required)
                host.close()
                assertFalse(policies.validateSelection().isEmpty(), "Closing the room revokes this registry lease")
            }
        }
        policies.close()
    }

    @Test fun resolvedSpecBindingPassesIndependentGateSelectionAndGrantsToTheSingleHost() {
        PluginTestJars.write(root, id = "probe", main = RoomLobbyGateConfiguredProbe::class.java)
        val catalog = PluginCatalog.scan(root)
        val selected = setOf(PolicyId("probe", "guard"))
        val spec = ResolvedRoomSpec(
            "gated", 1, 7, StandardRoomTypes.ROOM, emptySet(), false, emptySet(),
            setOf("probe"), emptySet(), setOf("probe"),
            mapOf("probe" to RoomPluginAuthorization(policyDomains = setOf(RoomSpecPolicyDomain.LOBBY_ACTION_GATE))),
            PolicySelection(), ConnectionAdmissionSelection(), setOf("probe"),
            catalog.descriptors.associate { it.id to ResolvedRoomPlugin(it.id, it.version, it.apiVersion) },
            emptyList(), emptyMap(), emptyMap(), "0".repeat(64), lobbyActionGates = selected,
        )
        val ref = ref()
        assertThrows(IllegalArgumentException::class.java) {
            spec.createPluginHost(root, catalog, RoomCompositionBuilder(), server, ref)
        }
        val policies = RoomPolicyRuntime(ref, spec.policySelection)
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        SessionCommands(session(game, nativeGate = true, policies = policies)).use { commands ->
            spec.createPluginHost(root, catalog, RoomCompositionBuilder(), server, ref, policyRuntime = policies,
                sessionServices = { RoomPluginSessionServices(commands) }).use { host ->
                assertTrue(host.open() is RoomResult.Value)
                assertEquals(selected, policies.lobbyActionSelection())
                assertEquals(PolicySelection(), policies.selection(), "Independent gates must not alter the legacy selection")
                assertTrue(host.diagnostics().providers.single { it.domain == "LOBBY_ACTION_GATE" }.authorized)
            }
        }
        policies.close()
    }

    @Test fun legacyDefaultPolicyGrantDoesNotSilentlyAuthorizeNativeGates() {
        val catalog = catalog()
        val ref = ref()
        val policies = RoomPolicyRuntime(ref)
        RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
            roomRef = ref, policyRuntime = policies).use { host ->
            try {
                assertTrue(host.open() is RoomResult.Value)
                assertTrue(context().supports(HostCapability.POLICIES))
                assertThrows(IllegalStateException::class.java) {
                    context().policies.registerLobbyActionGate("guard", LobbyActionGatePolicy { GateDecision.Allow })
                }
                assertTrue(policies.diagnosticProviders().none { it.domain == "LOBBY_ACTION_GATE" && it.registered })
            } finally { forgetContext() }
        }
        policies.close()
    }

    @Test fun composedRoomPublishesExtendedDiagnosticsForCrossThreadCacheReaders() {
        val catalog = catalog()
        val writers = RoomWriteSelection(members = "probe", moderation = "probe")
        val spec = ResolvedRoomSpec(
            "cached", 1, 3, StandardRoomTypes.GAME, emptySet(), true, emptySet(),
            setOf("probe"), emptySet(), setOf("probe"), emptyMap(), PolicySelection(), ConnectionAdmissionSelection(), setOf("probe"),
            catalog.descriptors.associate { it.id to ResolvedRoomPlugin(it.id, it.version, it.apiVersion) },
            emptyList(), emptyMap(), emptyMap(), "0".repeat(64), lobbyWriters = writers,
        )
        val game = FakeGame()
        var readCalls = 0
        val observation = object : MatchObservation by game {
            override fun snapshot(): MatchSnapshot { readCalls++; return game.snapshot() }
        }
        val control = object : RoomControl by game {
            override fun lobbyOperationSupport() = setOf(LobbyOperationKind.ADD_AI, LobbyOperationKind.REMOVE_AI, LobbyOperationKind.KICK_PLAYER)
        }
        lateinit var room: ComposedGameRoom
        room = ComposedGameRoom(server, ::ref, OfficialRoomMode.GAME, OfficialRoomFactory { ref, _ ->
            val policies = requireNotNull(room.roomPolicyRuntime)
            tserver.runtime.application.HostedGameRoom(
                GameSession(game.ports().copy(room = control, observation = observation), policyRuntime = policies),
                root.parent, catalog, roomRef = ref, policyRuntime = policies,
            )
        }, ComposedRoomPlugins(root, catalog, writers.owners, resolvedSpec = spec))
        try {
            assertEquals(OperationResult.Accepted, room.open())
            val published = requireNotNull(room.roomDiagnostics())
            assertEquals(3L, published.configuration!!.appliedRevision)
            assertEquals("probe", published.writers!!.members)
            assertEquals("probe", published.writers!!.moderation)
            assertNotNull(published.automation)
            val readsBefore = readCalls
            repeat(5) { assertSame(published, room.roomDiagnostics()) }
            val remoteRead = CompletableFuture.supplyAsync { room.roomDiagnostics() }.get(5, TimeUnit.SECONDS)
            assertSame(published, remoteRead)
            assertEquals(readsBefore, readCalls, "HTTP/CLI cache reads cannot sample the engine")
            room.step()
            val next = requireNotNull(room.roomDiagnostics())
            assertTrue(next.sequence > published.sequence)
            assertTrue(next.automation!!.boundary >= published.automation!!.boundary)
            assertEquals(OperationResult.Accepted, room.close())
            val terminal = requireNotNull(room.roomDiagnostics())
            assertEquals("CLOSED", terminal.configuration!!.state)
            assertNotNull(terminal.automation)
            assertEquals("probe", terminal.writers!!.moderation)
        } finally { room.close(); forgetContext() }
    }

    @Test fun diagnosticsReadCoordinatorCountersWithoutSamplingEngineOrDrainingReceipts() {
        val catalog = catalog()
        val game = FakeGame().apply { phase = EnginePhase.LOBBY }
        var readCalls = 0
        val observation = object : MatchObservation by game {
            override fun snapshot(): MatchSnapshot { readCalls++; return game.snapshot() }
        }
        val session = GameSession(game.ports().copy(observation = observation))
        SessionCommands(session).use { commands ->
            RoomCompositionPluginHost(root, catalog, RoomCompositionBuilder(), server, StandardRoomTypes.ROOM,
                roomRef = ref(), commands = commands).use { host ->
                try {
                    assertTrue(host.open() is RoomResult.Value)
                    val coordinator = session.automationCoordinator
                    val lease = coordinator.lease("probe") { true }
                    val scope = MessageScope("fake", game.messageInstanceId, 1, RoomPhase.LOBBY)
                    coordinator.begin(game.snapshot())
                    coordinator.submitLobby(lease, scope, LobbyAction.AddAi) { true }
                    val retained = AutomationExecutionResult(1, 1, scope, AutomationOperationKind.SET_TEAM,
                        AutomationExecutionState.REJECTED, "WRITE_DOMAIN_NOT_OWNER")
                    lease.record(retained)
                    val before = commands.lobbyAutomationDiagnosticSnapshot()
                    val readsBefore = readCalls
                    val first = host.diagnostics()
                    val second = host.diagnostics()
                    assertEquals(readsBefore, readCalls, "Diagnostics must not sample engine facts")
                    assertEquals(before.boundary, first.automation!!.boundary)
                    assertEquals(before.pending, first.automation!!.pending)
                    assertEquals(before.rejectedAdmissions, first.automation!!.rejectedAdmissions)
                    assertEquals(before.lastCodes.lastOrNull(), first.automation!!.lastCode)
                    assertEquals(first.automation, second.automation)
                    assertEquals(before, commands.lobbyAutomationDiagnosticSnapshot(), "Projection must not drain receipts")
                    assertTrue(second.sequence > first.sequence)
                    val crossThread = CompletableFuture.supplyAsync { first.automation }.get(5, TimeUnit.SECONDS)
                    assertSame(first.automation, crossThread)
                    assertEquals(listOf(retained), lease.drain().results, "Repeated diagnostics must leave retained receipts untouched")
                    coordinator.abort()
                    lease.revoke()
                } finally { forgetContext() }
            }
        }
    }
}
