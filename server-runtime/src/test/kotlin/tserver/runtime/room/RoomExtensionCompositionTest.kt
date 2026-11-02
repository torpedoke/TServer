package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.PluginApiLevel
import tserver.api.PluginContext
import tserver.api.Registration
import tserver.api.io.*
import tserver.api.policy.*
import tserver.api.presentation.*
import tserver.api.service.*
import tserver.game.*
import tserver.room.*
import tserver.runtime.FakeGame
import tserver.runtime.GameSession
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.PluginCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.function.Consumer

/** Independent SDK javac JARs, production RoomSpec binding, unified lifecycle and fake backend ports.
 * Configuration parsing and real PC/Android clients are deliberately outside this bounded C/E task. */
class RoomExtensionCompositionTest {
    @TempDir lateinit var root: Path

    @Test fun explicitSelectionRunsOnlyThatControllerAcrossRepeatedBackendRefreshes() = plugins { suite ->
        for (selected in listOf("alpha", "beta")) {
            val run = suite.room(selected)
            assertEquals(OperationResult.Accepted, run.room.open())
            val other = if (selected == "alpha") "beta" else "alpha"
            assertNotSame(run.value<ClassLoader>("alpha", "loader"), run.value<ClassLoader>("beta", "loader"))
            assertNotSame(javaClass.classLoader, run.value<ClassLoader>(selected, "loader"))
            repeat(4) { run.refresh(); assertEquals(PlayerId(selected + "-player"), run.game.controller) }
            assertEquals(4, run.value<Int>(selected, "decisions"))
            assertEquals(0, run.value<Int>(other, "decisions"), "Installed and registered does not mean selected")
            assertEquals(OperationResult.Accepted, run.room.close())
        }
    }

    @Test fun omittedSelectionUsesDefaultAndNeverInvokesRegisteredCandidates() = plugins { suite ->
        val run = suite.room(null)
        assertEquals(OperationResult.Accepted, run.room.open())
        repeat(3) { run.refresh(); assertEquals(PlayerId("default-player"), run.game.controller) }
        for (owner in listOf("alpha", "beta")) {
            assertEquals(true, run.value<Boolean>(owner, "enabled"))
            assertEquals(0, run.value<Int>(owner, "decisions"))
        }
    }

    @Test fun selectedUseDefaultAndExceptionFallBackWithoutCallingTheOtherCandidate() = plugins { suite ->
        val run = suite.room("alpha")
        assertEquals(OperationResult.Accepted, run.room.open())
        run.refresh()
        assertEquals(PlayerId("alpha-player"), run.game.controller)
        for (mode in listOf("default", "throw")) {
            run.action("alpha", mode); run.refresh()
            assertEquals(PlayerId("default-player"), run.game.controller, mode)
        }
        assertEquals(0, run.value<Int>("beta", "decisions"))
        run.action("alpha", "assign"); run.refresh()
        assertEquals(PlayerId("alpha-player"), run.game.controller)
    }

    @Test fun disconnectedSnapshotEntryMustNotRetainControllerGrant() = plugins { suite ->
        val run = suite.room("alpha")
        assertEquals(OperationResult.Accepted, run.room.open())
        run.refresh()
        run.game.players = run.game.players.map { if (it.id == PlayerId("alpha-player")) it.copy(connected = false) else it }
        // Regression: a retained disconnected snapshot entry must not appear as a current connection.
        assertEquals(OperationResult.Accepted, run.room.hosted!!.session.refreshRoomController(),
            "A disconnected selected target must become ineligible in the facts and allow provider fallback")
        assertEquals(PlayerId("default-player"), run.game.controller)
        assertEquals(listOf("default-player", "beta-player"), run.value<List<String>>("alpha", "connections"))
        run.game.players = run.game.players.map { if (it.id == PlayerId("alpha-player")) it.copy(connected = true) else it }
        run.refresh()
        assertEquals(PlayerId("alpha-player"), run.game.controller)
        assertEquals(listOf("default-player", "alpha-player", "beta-player"), run.value<List<String>>("alpha", "connections"))
    }

    @Test fun controllerFactsExcludeOldGenerationEntriesUntilTheyRejoinCurrentGeneration() = plugins { suite ->
        val run = suite.room("alpha")
        assertEquals(OperationResult.Accepted, run.room.open())
        run.refresh()
        val original = run.game.players
        run.game.players = original.map { if (it.id == PlayerId("alpha-player")) it.copy(generation = MatchGeneration(0)) else it }
        run.refresh()
        assertEquals(PlayerId("default-player"), run.game.controller)
        assertEquals(listOf("default-player", "beta-player"), run.value<List<String>>("alpha", "connections"))
        run.game.players = original
        run.refresh()
        assertEquals(PlayerId("alpha-player"), run.game.controller)
        assertEquals(listOf("default-player", "alpha-player", "beta-player"), run.value<List<String>>("alpha", "connections"))
        assertEquals(0, run.value<Int>("beta", "decisions"))
    }

    @Test fun selectedTargetLeavingAndRejoiningRosterFallsBackAndCanBeSelectedAgain() = plugins { suite ->
        val run = suite.room("alpha")
        assertEquals(OperationResult.Accepted, run.room.open())
        run.refresh()
        val original = run.game.players
        run.game.players = original.filterNot { it.id == PlayerId("alpha-player") }
        run.refresh(); assertEquals(PlayerId("default-player"), run.game.controller)
        run.game.players = original
        run.refresh(); assertEquals(PlayerId("alpha-player"), run.game.controller)
        assertEquals(0, run.value<Int>("beta", "decisions"))
    }

    @Test fun selectedControllerDoesNotRunInMatchAndResumesAfterReturningToLobby() = plugins { suite ->
        val run = suite.room("alpha")
        assertEquals(OperationResult.Accepted, run.room.open())
        run.refresh()
        val calls = run.value<Int>("alpha", "decisions")
        run.game.phase = EnginePhase.IN_MATCH
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), run.room.hosted!!.session.refreshRoomController())
        assertEquals(calls, run.value<Int>("alpha", "decisions"))
        run.game.phase = EnginePhase.LOBBY
        run.refresh(); assertEquals(PlayerId("alpha-player"), run.game.controller)
        assertEquals(0, run.value<Int>("beta", "decisions"))
    }

    @Test fun releasingSelectedRegistrationFallsBackButClosesAdmissionAtHostValidation() = plugins { suite ->
        val run = suite.room("alpha")
        assertEquals(OperationResult.Accepted, run.room.open())
        run.refresh(); run.action("alpha", "release-controller"); run.refresh()
        assertEquals(PlayerId("default-player"), run.game.controller)
        assertThrows(IllegalStateException::class.java) { run.room.step() }
        assertFalse(run.room.admissionOpen())
        assertFalse(run.room.acceptsRegistration)
        assertEquals(0, run.value<Int>("beta", "decisions"))
    }

    @Test fun disabledCandidateDoesNotReenableAndRevokedControllerCannotEnterRebuiltRoom() = plugins { suite ->
        val old = suite.room("alpha")
        assertEquals(OperationResult.Accepted, old.room.open())
        old.action("alpha", "default"); old.refresh()
        val context = old.value<PluginContext>("alpha", "context")
        val loader = old.value<ClassLoader>("alpha", "loader")
        val instance = old.value<String>("alpha", "instance")
        val disabledInstance = old.value<String>("beta", "instance")
        val ref = old.room.roomInstanceRef
        assertEquals(OperationResult.Accepted, old.room.close())
        val rebuilt = suite.room("alpha", enabled = setOf("alpha"), directory = old.directory)
        assertEquals(OperationResult.Accepted, rebuilt.room.open())
        assertNotEquals(ref, rebuilt.room.roomInstanceRef)
        assertNotEquals(instance, rebuilt.value<String>("alpha", "instance"))
        assertNotSame(loader, rebuilt.value<ClassLoader>("alpha", "loader"))
        assertNotSame(context, rebuilt.value<PluginContext>("alpha", "context"))
        assertThrows(IllegalStateException::class.java) {
            context.policies.registerController("late", ControllerPolicy { ControllerDecision.NoController })
        }
        rebuilt.refresh(); assertEquals(PlayerId("alpha-player"), rebuilt.game.controller, "Old mutable default mode must not migrate")
        assertEquals(disabledInstance, rebuilt.value<String>("beta", "instance"), "Disabled candidate must not enable a new instance")
        assertEquals(true, old.value<Boolean>("beta", "disabled"))
        assertEquals(0, old.value<Int>("beta", "decisions"))
    }

    @Test fun deniedControllerGrantRejectsRequiredProviderBeforeAdmission() = plugins { suite ->
        val run = suite.room("alpha", deniedPolicyOwner = "alpha")
        assertTrue(run.room.open() is OperationResult.Rejected)
        assertFalse(run.room.admissionOpen())
        assertFalse(run.room.acceptsRegistration)
        val failure = suite.catalog.diagnostics.snapshot().single { it.id == "alpha" }
        assertEquals("CAPABILITY_MISSING", failure.code)
        assertTrue(failure.detail.contains("core.room.policies"))
        assertNull(run.optional("alpha", "context"), "Actual capability authorization is checked before onEnable")
        assertNull(run.optional("alpha", "enabled"))
    }

    @Test fun independentPluginsDiscoverVersionedServicesAndExchangeCopiedDtosWithRealCallerIdentity() = plugins { suite ->
        val run = suite.room(null)
        assertEquals(OperationResult.Accepted, run.room.open())
        for ((consumer, provider) in listOf("alpha" to "beta", "beta" to "alpha")) {
            run.action(consumer, "find-v2")
            assertEquals(false, run.value<Boolean>(consumer, "found"), "No fallback to incompatible API version")
            run.action(consumer, "find")
            assertEquals(true, run.value<Boolean>(consumer, "found"))
            run.action(consumer, "request")
            assertTrue(run.value<IoSubmission>(consumer, "submission") is IoSubmission.Accepted)
            assertTrue(run.results(consumer).isEmpty(), "No inline provider or completion execution")
            suite.drain()
            val response = (run.results(consumer).single() as IoResult.Completed).value as IoValue.Record
            assertEquals(IoValue.Text("hello"), response.values["text"])
            assertEquals(IoValue.Text(consumer), response.values["caller"], "Payload callerId cannot forge broker identity")
            assertEquals(IoValue.Text(run.value<String>(provider, "instance")), response.values["provider"])
            assertEquals(IoValue.Number(1.0), response.values["epoch"])
            run.action(consumer, "foreign-publish")
            assertEquals(true, run.value<Boolean>(consumer, "foreignDenied"))
        }
    }

    @Test fun serviceDiscoveryDoesNotGrantBusinessAuthorizationOrTrustPayloadCaller() = plugins { suite ->
        val run = suite.room(null)
        assertEquals(OperationResult.Accepted, run.room.open())
        Files.writeString(run.directory.resolve("beta/peer-service"), "beta.echo")
        Files.writeString(run.directory.resolve("beta/claimed-caller"), "alpha")
        run.action("beta", "find")
        assertEquals(true, run.value<Boolean>("beta", "found"), "Discovery is process-local and does not authorize the method")
        run.action("beta", "request"); suite.drain()
        assertEquals(listOf(IoResult.Completed(IoValue.Text("denied"))), run.results("beta"),
            "Provider must see broker caller beta even when payload claims authorized alpha")
    }

    @Test fun publicationRevocationRejectsQueuedCallsAndSameIdRepublishDoesNotReviveOldHandle() = plugins { suite ->
        val run = suite.room(null)
        assertEquals(OperationResult.Accepted, run.room.open())
        run.action("beta", "find")
        val oldHandle = run.value<PluginService>("beta", "handle")
        val oldRegistration = run.value<Registration>("alpha", "registration")
        run.action("beta", "request")
        assertTrue(run.value<IoSubmission>("beta", "submission") is IoSubmission.Accepted)
        run.action("alpha", "revoke")
        suite.drain()
        assertEquals(0, run.value<Int>("alpha", "handled"), "Queued request must not enter revoked provider")
        assertEquals(listOf(IoResult.Failed(IoFailure.OWNER_CLOSED)), run.results("beta"))
        assertNull(run.value<PluginContext>("beta", "context").services.find(PluginServiceId("alpha.echo", 1)))
        run.action("alpha", "publish")
        oldRegistration.close()
        run.action("beta", "request")
        assertEquals(IoSubmission.Rejected(IoFailure.OWNER_CLOSED), run.value<IoSubmission>("beta", "submission"))
        run.action("beta", "find")
        assertNotSame(oldHandle, run.value<PluginService>("beta", "handle"))
        run.action("beta", "request"); suite.drain()
        val response = (run.results("beta").last() as IoResult.Completed).value as IoValue.Record
        assertEquals(IoValue.Number(2.0), response.values["epoch"])
        assertEquals(1, run.value<Int>("alpha", "handled"))
    }

    @Test fun rebuildRevokesBothConsumerAndProviderHandlesAndDropsOldCallbacks() = plugins { suite ->
        val old = suite.room(null)
        assertEquals(OperationResult.Accepted, old.room.open())
        old.action("beta", "find"); old.action("beta", "request")
        val handle = old.value<PluginService>("beta", "handle")
        val target = old.value<CallbackTarget>("beta", "target")
        val context = old.value<PluginContext>("beta", "context")
        val oldResults = old.results("beta")
        val registration = old.value<Registration>("alpha", "registration")
        assertEquals(OperationResult.Accepted, old.room.close())
        val rebuilt = suite.room(null, directory = old.directory)
        assertEquals(OperationResult.Accepted, rebuilt.room.open())
        registration.close(); suite.drain()
        assertTrue(oldResults.isEmpty(), "Owner shutdown drops callbacks rather than delivering into a new room")
        assertNull(context.services.find(PluginServiceId("alpha.echo", 1)))
        assertEquals(IoSubmission.Rejected(IoFailure.OWNER_CLOSED),
            handle.request(PluginServiceCall(PluginServiceId("alpha.echo", 1), "echo"), target.sink<IoResult> { fail<Unit>("Old callback") }))
        rebuilt.action("beta", "find")
        val newHandle = rebuilt.value<PluginService>("beta", "handle")
        assertEquals(IoSubmission.Rejected(IoFailure.STALE_TARGET),
            newHandle.request(PluginServiceCall(PluginServiceId("alpha.echo", 1), "echo"), target.sink<IoResult> { fail<Unit>("Old sink") }))
        rebuilt.action("beta", "request"); suite.drain()
        assertEquals(1, rebuilt.results("beta").size)
        assertEquals(1, rebuilt.value<Int>("alpha", "handled"))
    }

    @Test fun sharedProcessDiscoveryDoesNotGrantCrossRoomTargetsOrRevokeSameIdOwnersElsewhere() = plugins { suite ->
        val first = suite.room(null)
        assertEquals(OperationResult.Accepted, first.room.open())
        val second = suite.room(null, alternatePublications = true)
        assertEquals(OperationResult.Accepted, second.room.open())
        val foreignTarget = first.value<CallbackTarget>("beta", "target")
        val secondContext = second.value<PluginContext>("beta", "context")
        val firstService = requireNotNull(secondContext.services.find(PluginServiceId("alpha.echo", 1)))
        val secondService = requireNotNull(secondContext.services.find(PluginServiceId("alpha.other", 1)))
        for ((service, id) in listOf(firstService to "alpha.echo", secondService to "alpha.other")) {
            assertEquals(IoSubmission.Rejected(IoFailure.STALE_TARGET),
                service.request(PluginServiceCall(PluginServiceId(id, 1), "echo"), foreignTarget.sink<IoResult> { fail<Unit>("Foreign sink") }))
        }
        val isolatedNative = PluginNativeServices()
        try {
            isolatedNative.prepare(suite.catalog)
            val isolated = suite.room(null, native = isolatedNative)
            assertEquals(OperationResult.Accepted, isolated.room.open())
            assertNull(isolated.value<PluginContext>("beta", "context").services.find(PluginServiceId("alpha.other", 1)),
                "A separate native-service broker does not discover this publication")
            assertEquals(OperationResult.Accepted, isolated.room.close())
        } finally { isolatedNative.close() }
        assertEquals(OperationResult.Accepted, first.room.close())
        assertNotNull(secondContext.services.find(PluginServiceId("alpha.other", 1)))
        assertNull(secondContext.services.find(PluginServiceId("alpha.echo", 1)))
        second.action("beta", "find"); second.action("beta", "request"); suite.drain()
        assertEquals(1, second.results("beta").size)
        assertEquals(1, second.value<Int>("alpha", "handled"))
        assertTrue(second.room.admissionOpen())
    }

    @Test fun api8SdkPresentersUseProductionSelectionDiagnosticsAndSendExactlyOneWelcome() {
        Suite(presentation = true).use { suite ->
            assertTrue(PluginApiLevel.CURRENT >= 8, "This fixture uses the API 8 presentation contract")
            assertTrue(suite.catalog.descriptors.all { it.apiVersion == 8 })
            for (selected in listOf("alpha", "beta")) {
                val run = suite.room(null, presentationSelection = PresentationSelection(welcome = PresentationId(selected, "welcome")))
                assertEquals(OperationResult.Accepted, run.room.open())
                assertTrue(run.room.admissionOpen())
                assertEquals(1L, run.room.appliedRevision)
                assertNotSame(run.value<ClassLoader>("alpha", "loader"), run.value<ClassLoader>("beta", "loader"))
                assertNotSame(javaClass.classLoader, run.value<ClassLoader>(selected, "loader"))
                val diagnostic = requireNotNull(run.room.roomDiagnostics())
                for (owner in listOf("alpha", "beta")) {
                    assertEquals(true, run.value<Boolean>(owner, "enabled"))
                    assertEquals(0, run.value<Int>(owner, "calls"), "Registration alone must not execute a provider")
                    val provider = diagnostic.presentations.single { it.slot == "welcome" && it.provider == owner + ":welcome" }
                    assertTrue(provider.registered)
                    assertTrue(provider.authorized)
                    assertTrue(provider.active)
                    assertEquals(owner == selected, provider.selected)
                }
                run.game.players = listOf(PlayerView(PlayerId("newcomer"), run.game.generation, 0, true, true, 1, name = "newcomer"))
                repeat(3) { run.room.step() }
                assertEquals(listOf("api8-sdk-welcome-" + selected), run.game.messageFrames.map { it.second.text },
                    "Actual announcement must replace the host default and survive later boundaries without duplication")
                for (owner in listOf("alpha", "beta")) {
                    assertEquals(if (owner == selected) 1 else 0, run.value<Int>(owner, "calls"))
                    assertEquals(0, run.value<Int>(owner, "unusedCalls"), "Only the selected local provider name may run")
                }
                val after = requireNotNull(run.room.roomDiagnostics())
                assertEquals("NONE", after.presentations.single { it.provider == selected + ":welcome" }.lastOutcome)
                assertEquals(OperationResult.Accepted, run.room.close())
                assertEquals(true, run.value<Boolean>(selected, "disabled"))
            }
        }
    }

    @Test fun api8SdkUnselectedPresentersStayInertAndLegacyHostWelcomeRemainsSilent() {
        Suite(presentation = true).use { suite ->
            val run = suite.room(null)
            assertEquals(OperationResult.Accepted, run.room.open())
            run.game.players = listOf(PlayerView(PlayerId("newcomer"), run.game.generation, 0, true, true, 1, name = "newcomer"))
            repeat(3) { run.room.step() }
            assertTrue(run.game.messageFrames.isEmpty(), "Omitted welcome keeps the legacy host silent")
            val diagnostic = requireNotNull(run.room.roomDiagnostics())
            for (owner in listOf("alpha", "beta")) {
                assertEquals(0, run.value<Int>(owner, "calls"))
                assertEquals(0, run.value<Int>(owner, "unusedCalls"))
                val provider = diagnostic.presentations.single { it.provider == owner + ":welcome" }
                assertTrue(provider.registered && provider.authorized && provider.active)
                assertFalse(provider.selected)
                assertEquals("UNSELECTED", provider.lastOutcome)
            }
        }
    }

    @Test fun api8SdkSelectedPresenterMissingRegistrationBlocksAdmissionAfterRealEnable() {
        Suite(presentation = true).use { suite ->
            val run = suite.room(null, presentationSelection = PresentationSelection(welcome = PresentationId("alpha", "welcome")),
                missingPresentationRegistration = setOf("alpha"))
            assertTrue(run.room.open() is OperationResult.Rejected)
            assertFalse(run.room.admissionOpen())
            assertFalse(run.room.acceptsRegistration)
            assertNull(run.room.appliedRevision)
            assertEquals(true, run.value<Boolean>("alpha", "enabled"), "Failure must follow the independently loaded JAR's onEnable")
            assertEquals(true, run.value<Boolean>("alpha", "disabled"))
            assertEquals(0, run.value<Int>("alpha", "calls"))
            assertTrue(run.game.messageFrames.isEmpty())
            val provider = requireNotNull(run.room.roomDiagnostics()).presentations.single { it.provider == "alpha:welcome" }
            assertTrue(provider.selected)
            assertFalse(provider.registered)
            assertFalse(provider.active)
        }
    }

    @Test fun api8SdkSelectedPresenterWithoutGrantCannotEnableOrOpenAdmission() {
        Suite(presentation = true).use { suite ->
            val run = suite.room(null, presentationSelection = PresentationSelection(welcome = PresentationId("alpha", "welcome")),
                presentationGrants = setOf("beta"))
            assertTrue(run.room.open() is OperationResult.Rejected)
            assertFalse(run.room.admissionOpen())
            assertFalse(run.room.acceptsRegistration)
            assertNull(run.optional("alpha", "enabled"))
            assertTrue(run.game.messageFrames.isEmpty())
            val failure = suite.catalog.diagnostics.snapshot().single { it.id == "alpha" }
            assertEquals("CAPABILITY_MISSING", failure.code)
            assertTrue(failure.detail.contains("core.room.presentation"))
            val provider = requireNotNull(run.room.roomDiagnostics()).presentations.single { it.provider == "alpha:welcome" }
            assertTrue(provider.selected)
            assertFalse(provider.registered)
            assertFalse(provider.authorized)
        }
    }

    private fun plugins(test: (Suite) -> Unit) { Suite().use(test) }

    private inner class Suite(private val presentation: Boolean = false) : AutoCloseable {
        val catalog: PluginCatalog
        private val native = PluginNativeServices()
        private val rooms = mutableListOf<Run>()
        private val server = ServerRef(ClusterId("test"), ServerId("extension-composition"))
        init {
            val jars = root.resolve("catalog")
            ExtensionCompositionSdkPlugins.write(jars, presentation)
            catalog = PluginCatalog.scan(jars)
            assertEquals(setOf("alpha", "beta"), catalog.descriptors.map { it.id }.toSet())
            native.prepare(catalog)
        }
        fun room(selected: String?, enabled: Set<String> = setOf("alpha", "beta"),
            directory: Path = root.resolve("room-" + rooms.size).resolve("plugins"),
            deniedPolicyOwner: String? = null, alternatePublications: Boolean = false,
            native: PluginNativeServices = this.native,
            presentationSelection: PresentationSelection = PresentationSelection(),
            presentationGrants: Set<String> = if (presentation) enabled else emptySet(),
            missingPresentationRegistration: Set<String> = emptySet()): Run {
            for (owner in missingPresentationRegistration) {
                Files.createDirectories(directory.resolve(owner))
                Files.writeString(directory.resolve(owner).resolve("skip-registration"), "true")
            }
            if (alternatePublications) for ((owner, peer) in listOf("alpha" to "beta", "beta" to "alpha")) {
                val data = Files.createDirectories(directory.resolve(owner))
                Files.writeString(data.resolve("publication"), owner + ".other")
                Files.writeString(data.resolve("peer-service"), peer + ".other")
            }
            val selection = PolicySelection(controller = selected?.let { PolicyId(it, "pick") })
            val spec = ResolvedRoomSpec(
                specId = "composition-test", schema = 1, desiredRevision = 1, roomType = StandardRoomTypes.GAME,
                components = emptySet(), includeDefaults = true, excludedDefaults = emptySet(),
                enabledPlugins = enabled, disabledPlugins = setOf("alpha", "beta") - enabled, requiredPlugins = enabled,
                authorizations = enabled.associateWith { owner -> RoomPluginAuthorization(
                    policyDomains = if (owner == deniedPolicyOwner) emptySet() else setOf(RoomSpecPolicyDomain.CONTROLLER),
                    presentationSlots = if (owner in presentationGrants) setOf(PresentationSlot.WELCOME) else emptySet()) },
                policySelection = selection, connectionAdmissionSelection = ConnectionAdmissionSelection(),
                selectedPolicyProviders = selected?.let { setOf(it) }.orEmpty() +
                    PresentationSlot.entries.mapNotNull { presentationSelection.selected(it)?.owner },
                plugins = catalog.descriptors.associate { it.id to ResolvedRoomPlugin(it.id, it.version, it.apiVersion) },
                recommendationImports = emptyList(), fieldSources = emptyMap(), effectiveValues = emptyMap(), effectiveDigest = "0".repeat(64),
                presentationSelection = presentationSelection)
            val game = FakeGame().apply {
                if (!presentation) players = listOf("default-player", "alpha-player", "beta-player").mapIndexed { i, id ->
                    PlayerView(PlayerId(id), MatchGeneration(1), i, true, true, (i + 1).toLong())
                }
            }
            lateinit var room: ComposedGameRoom
            room = ComposedGameRoom(server, { RoomRef(server, RoomInstanceId(UUID.randomUUID().toString())) },
                OfficialRoomMode.GAME, OfficialRoomFactory { ref, _ ->
                    val policies = requireNotNull(room.roomPolicyRuntime)
                    HostedGameRoom(GameSession(game.ports(), policyRuntime = policies), directory.parent, catalog,
                        nativeServices = native, roomRef = ref, policyRuntime = policies)
                }, ComposedRoomPlugins(directory, catalog, enabled, nativeServices = native, resolvedSpec = spec))
            return Run(room, game, directory).also { rooms += it }
        }
        fun drain() { repeat(6) { native.drain() } }
        override fun close() {
            try { for (run in rooms.asReversed()) assertEquals(OperationResult.Accepted, run.room.close()) }
            finally {
                native.close()
                val prefixes = rooms.flatMap { run -> listOf("alpha", "beta").map { run.prefix(it) } }
                System.getProperties().keys.toList().filterIsInstance<String>()
                    .filter { key -> prefixes.any(key::startsWith) }.forEach { System.getProperties().remove(it) }
            }
        }
    }

    private class Run(val room: ComposedGameRoom, val game: FakeGame, val directory: Path) {
        fun prefix(owner: String) = directory.resolve(owner).toAbsolutePath().normalize().toString() + ".extension."
        fun optional(owner: String, suffix: String): Any? = System.getProperties()[prefix(owner) + suffix]
        @Suppress("UNCHECKED_CAST")
        fun <T> value(owner: String, suffix: String): T = requireNotNull(optional(owner, suffix)) { owner + "." + suffix } as T
        fun action(owner: String, name: String) = value<Consumer<String>>(owner, "action").accept(name)
        fun results(owner: String): List<IoResult> = value(owner, "results")
        fun refresh() { assertEquals(OperationResult.Accepted, room.hosted!!.session.refreshRoomController()) }
    }
}
