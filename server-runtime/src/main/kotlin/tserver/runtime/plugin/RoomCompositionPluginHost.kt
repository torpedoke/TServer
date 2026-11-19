package tserver.runtime.plugin

import tserver.api.*
import tserver.api.application.RoomDiagnosticsSnapshot
import tserver.api.application.RoomConfigurationDiagnostic
import tserver.api.application.RoomWriterDiagnostic
import tserver.api.application.RoomAutomationDiagnostic
import tserver.api.application.PluginRuntimeDiagnostic
import tserver.api.application.PolicyProviderDiagnostic
import tserver.api.application.PluginResources
import tserver.api.application.PluginState
import tserver.api.policy.*
import tserver.api.room.*
import tserver.api.service.PluginServiceRegistry
import tserver.api.presentation.*
import tserver.room.*
import tserver.game.OperationResult
import tserver.runtime.io.IoScope
import tserver.runtime.room.ComposedRoom
import tserver.runtime.room.ComposedRoomHost
import tserver.runtime.room.RoomAssemblyPlan
import tserver.runtime.room.RoomCompositionBuilder
import tserver.runtime.room.RoomPluginBudget
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.logging.Level
import java.util.logging.Logger

/** Preflight promise only. Every required capability is checked again against the actual lease. */
fun roomPluginHostCapabilities(
    sessionServicesAvailable: Boolean = false,
    notificationsAvailable: Boolean = sessionServicesAvailable,
    nativeServicesAvailable: Boolean = false,
    policiesAvailable: Boolean = false,
    connectionAdmissionAvailable: Boolean = false,
): Set<HostCapability> = buildSet {
    add(HostCapability.ROOM_CONTEXT)
    add(HostCapability.ROOM_CAPABILITIES)
    add(HostCapability.RESOURCES)
    if (sessionServicesAvailable) {
        add(HostCapability.COMMANDS); add(HostCapability.ROOM_AUTOMATION)
        add(HostCapability.GAMEPLAY); add(HostCapability.UNIT_OPERATIONS)
    }
    if (notificationsAvailable) {
        add(HostCapability.ROOM_VIEW); add(HostCapability.MESSAGES)
        add(HostCapability.EVENTS); add(HostCapability.ANNOUNCEMENTS); add(HostCapability.PRESENTATION)
    }
    if (nativeServicesAvailable) {
        add(HostCapability.IO); add(HostCapability.SCHEDULER); add(HostCapability.TASKS)
        add(HostCapability.STORAGE); add(HostCapability.SERVICES)
    }
    if (policiesAvailable) {
        add(HostCapability.POLICIES); add(HostCapability.AUTOMATIC_END_PROTECTION)
        add(HostCapability.AUTOMATIC_END_INTENTS)
    }
    if (connectionAdmissionAvailable) add(HostCapability.CONNECTION_ADMISSION)
}

class RoomPluginGrants(
    consume: Set<RoomCapabilityId> = emptySet(),
    provide: Set<RoomCapabilityId> = emptySet(),
) {
    val consume: Set<RoomCapabilityId> = Collections.unmodifiableSet(LinkedHashSet(consume))
    val provide: Set<RoomCapabilityId> = Collections.unmodifiableSet(LinkedHashSet(provide))
}

fun interface ComposedPluginContextFactory {
    fun create(descriptor: PluginDescriptor, capabilities: PluginRoomCapabilities,
        resources: PluginResources, active: () -> Boolean): PluginContext
}

/** The sole ROOM plugin loader/instance/enable/disable engine, including the legacy session entry. */
class RoomCompositionPluginHost(
    private val directory: Path,
    private val catalog: PluginCatalog,
    private val builder: RoomCompositionBuilder,
    private val server: ServerRef,
    private val type: RoomTypeId,
    components: Set<RoomComponentId> = emptySet(),
    grants: Map<String, RoomPluginGrants> = emptyMap(),
    requiredPlugins: Set<String> = emptySet(),
    private val contextFactory: ComposedPluginContextFactory? = null,
    private val includeDefaults: Boolean = true,
    excludedDefaults: Set<RoomComponentId> = emptySet(),
    private val roomRef: RoomRef? = null,
    private val pluginFilter: (PluginDescriptor) -> Boolean = { true },
    private val nativeServices: tserver.runtime.io.PluginNativeServices? = null,
    private val policyRuntime: tserver.runtime.policy.RoomPolicyRuntime? = null,
    private val connectionAdmission: tserver.runtime.room.ConnectionAdmissionRuntime? = null,
    private val commands: tserver.runtime.command.SessionCommands? = null,
    private val notifications: tserver.runtime.notification.SessionNotifications? = null,
    private val componentGrants: Map<String, RoomPluginGrants> = grants,
    private val selectedPolicyProviders: Set<String> = emptySet(),
    private val sessionServices: () -> RoomPluginSessionServices? = { null },
    availableHostCapabilities: Set<HostCapability> = roomPluginHostCapabilities(
        sessionServicesAvailable = commands != null, notificationsAvailable = notifications != null,
        nativeServicesAvailable = nativeServices != null, policiesAvailable = policyRuntime != null,
        connectionAdmissionAvailable = connectionAdmission?.supported == true),
    policyGrants: Map<String, Set<PolicyDomain>>? = null,
    connectionAdmissionGrants: Set<String>? = null,
    pluginBudgets: Map<String, RoomPluginBudget> = emptyMap(),
    presentationSelection: PresentationSelection = PresentationSelection(),
    presentationGrants: Map<String, Set<PresentationSlot>> = emptyMap(),
    private val lobbyWriters: tserver.runtime.room.RoomWriteSelection = tserver.runtime.room.RoomWriteSelection(),
    lobbyActionGates: Set<PolicyId> = policyRuntime?.lobbyActionSelection().orEmpty(),
) : AutoCloseable {
    private enum class State { NEW, ASSEMBLING, RUNNING, FAILED, CLOSING, CLOSED }
    private val ownerThread = Thread.currentThread()
    private val logger = Logger.getLogger(RoomCompositionPluginHost::class.java.name)
    private val timing = tserver.runtime.CallbackTiming(logger)
    private val selectedComponents = components.toSet()
    private val excluded = excludedDefaults.toSet()
    private val permissions = grants.toMap()
    private val hostCapabilities = availableHostCapabilities.toSet()
    private val selectedLobbyGates = Collections.unmodifiableSet(LinkedHashSet(lobbyActionGates))
    private val allowedPolicies = policyGrants?.mapValues { it.value.toSet() }
    private val allowedAdmission = connectionAdmissionGrants?.toSet()
    private val budgets = pluginBudgets.toMap()
    private val allowedPresentations = presentationGrants.mapValues { it.value.toSet() }
    val presentationRuntime = tserver.runtime.notification.RoomPresentationRuntime(presentationSelection)
    private val required = requiredPlugins.toSet() + selectedPolicyProviders + lobbyWriters.owners +
        selectedLobbyGates.map { it.owner } +
        PresentationSlot.entries.mapNotNull { presentationSelection.selected(it)?.owner }
    private val loaded = mutableListOf<Lease>()
    private val unclaimedLoaders = mutableListOf<URLClassLoader>()
    private var state = State.NEW
    private var diagnosticSequence = 0L
    private var diagnosticRoom = roomRef
    private val diagnosticFailures = linkedMapOf<String, String>()
    private val configuredDescriptors = catalog.forLifecycle(PluginLifecycle.ROOM).filter(pluginFilter)
    private var roomHost: ComposedRoomHost? = null
    private var callbackDepth = 0
    private var resolvedSession: RoomPluginSessionServices? = null
    private var writerSupportValidated = false
    private var cachedAutomationDiagnostic: RoomAutomationDiagnostic? = null
    private val announcements = tserver.runtime.notification.ReturnAnnouncementRegistry {
        resolvedSession?.returnAnnouncementsChanged?.invoke(it)
    }
    var lastFailure: String? = null
        private set

    val room: ComposedRoom? get() { checkThread(); return roomHost?.room }
    val isCloseConfirmed: Boolean get() { checkThread(); return state == State.CLOSED }
    val isClosePending: Boolean get() {
        checkThread()
        return loaded.any { !it.active && it.ioOwner?.isDrained() == false } ||
            roomHost?.state == tserver.runtime.application.HostState.CLOSING
    }

    fun enabledPluginIds(): Set<String> {
        checkThread()
        return Collections.unmodifiableSet(loaded.filter { it.active && it.enabled }.mapTo(linkedSetOf()) { it.descriptor.id })
    }

    /** Called only by the owner; HTTP and CLI read immutable application publications. */
    fun diagnostics(configuration: RoomConfigurationDiagnostic? = null): RoomDiagnosticsSnapshot {
        checkThread()
        val ref = diagnosticRoom ?: roomHost?.room?.ref ?: error("Room identity is not assigned")
        val installed = catalog.forLifecycle(PluginLifecycle.ROOM)
        val enabled = configuredDescriptors.mapTo(hashSetOf()) { it.id }
        val observed = policyRuntime?.diagnosticProviders().orEmpty() + connectionAdmission?.diagnosticProviders().orEmpty()
        val advertised = installed.flatMap { descriptor -> descriptor.roomSpecMetadata.providers.flatMap { (domain, ids) ->
            ids.map { PolicyProviderDiagnostic(domain.name, it.toString(), false, false, false, false) }
        } }
        val providers = (observed + advertised).distinctBy { it.domain to it.id }.map { provider ->
            val owner = provider.id.substringBefore(':')
            val authorized = if (provider.domain == "CONNECTION_ADMISSION")
                connectionAdmission != null && (allowedAdmission == null || owner in allowedAdmission)
            else policyRuntime != null && PolicyDomain.entries.any { it.name == provider.domain && it in policyDomains(owner) }
            provider.copy(authorized = authorized)
        }
        val writerProviders = listOf("LOBBY_TEAMS_WRITER" to lobbyWriters.teams, "LOBBY_SETTINGS_WRITER" to lobbyWriters.settings,
            "LOBBY_MEMBERS_WRITER" to lobbyWriters.members, "LOBBY_MODERATION_WRITER" to lobbyWriters.moderation)
            .mapNotNull { (domain, owner) -> owner?.let {
                val live = loaded.any { it.descriptor.id == owner && it.active && it.enabled }
                PolicyProviderDiagnostic(domain, owner, live, true, writerSupportValidated && live, writerSupportValidated && live)
            } }
        val plugins = installed.map { descriptor ->
            val lease = loaded.firstOrNull { it.descriptor.id == descriptor.id }
            val grants = permissions[descriptor.id] ?: RoomPluginGrants()
            val status = diagnosticFailures[descriptor.id] ?: when {
                descriptor.id !in enabled -> "DISABLED"
                state == State.CLOSED -> "CLOSED"
                lease?.active == true && lease.enabled -> "ACTIVE"
                lease != null && !lease.active -> "REVOKED"
                lease != null -> "PREPARED"
                else -> "INSTALLED"
            }
            PluginRuntimeDiagnostic(descriptor.id, descriptor.id in enabled,
                lease?.active == true && lease.enabled, descriptor.id in required, status,
                grants.consume.map { it.value }.sorted(), grants.provide.map { it.value }.sorted(),
                providers.filter { it.id.substringBefore(':') == descriptor.id && it.authorized }.map { it.domain }.distinct().sorted())
        }
        val presentations = presentationRuntime.diagnostics().map { presentation ->
            val owner = presentation.provider?.substringBefore(':')
            presentation.copy(authorized = owner == null || allowedPresentations[owner].orEmpty().any { it.key == presentation.slot })
        }
        val automation = captureAutomationDiagnostic()
        return RoomDiagnosticsSnapshot(ref, if (lastFailure != null && state == State.CLOSED) "FAILED" else state.name,
            policyRuntime?.now() ?: java.time.Instant.now(), ++diagnosticSequence, configuration, plugins, providers + writerProviders,
            policyRuntime?.diagnosticDecisions().orEmpty() + connectionAdmission?.diagnosticDecisions().orEmpty(),
            policyRuntime?.diagnosticProtections().orEmpty(), policyRuntime?.diagnosticIntents().orEmpty(),
            connectionAdmission?.diagnosticStates().orEmpty(), presentations,
            RoomWriterDiagnostic(lobbyWriters.teams, lobbyWriters.settings, lobbyWriters.members, lobbyWriters.moderation), automation,
            resolvedSession?.commands?.matchStartDiagnostic())
    }

    private fun captureAutomationDiagnostic(): RoomAutomationDiagnostic? {
        resolvedSession?.commands?.lobbyAutomationDiagnosticSnapshot()?.let { snapshot ->
            cachedAutomationDiagnostic = RoomAutomationDiagnostic(snapshot.boundary, snapshot.pending, snapshot.unknownScope,
                snapshot.rejectedAdmissions, snapshot.rejectedExecutions, snapshot.droppedReceipts, snapshot.lastCodes.lastOrNull())
        }
        return cachedAutomationDiagnostic
    }

    fun open(): RoomResult<RoomRef> {
        checkThread()
        if (state != State.NEW || callbackDepth != 0) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        state = State.ASSEMBLING
        return try {
            check(selectedLobbyGates.isEmpty() || policyRuntime != null) { "Selected lobby action gates require a real policy runtime" }
            if (policyRuntime != null && policyRuntime.lobbyActionSelection() != selectedLobbyGates) {
                policyRuntime.selectLobbyActions(selectedLobbyGates)
            }
            preparePlugins()
            val plan = builder.plan(type, selectedComponents, includeDefaults, excluded)
            for (lease in loaded.filter { it.active }) {
                if (!plan.capabilities.containsAll(lease.descriptor.requiredRoomCapabilities)) {
                    diagnosticFailures[lease.descriptor.id] = "ROOM_CAPABILITY_MISSING"
                    deactivate(lease)
                    catalog.diagnostics.record(lease.descriptor, PluginState.FAILED,
                        "ROOM_CAPABILITY_MISSING", "Room assembly does not provide required capabilities")
                    check(lease.descriptor.id !in required && lease.descriptor.id !in plan.owners) {
                        "Required component/plugin dependency is missing"
                    }
                }
            }
            val host = roomRef?.let { fixed ->
                var issued = false
                ComposedRoomHost(server, plan) { check(!issued); issued = true; fixed }
            } ?: ComposedRoomHost(server, plan)
            roomHost = host
            val result = host.open()
            diagnosticRoom = host.room?.ref ?: diagnosticRoom
            if (result !is RoomResult.Value) {
                lastFailure = "COMPONENT_OPEN_FAILED"
                state = State.FAILED
                cleanupAfterOpenFailure()
                result
            } else {
                val instance = requireNotNull(host.room)
                resolveSession()
                validateLobbyBackend()
                try {
                    resolvedSession?.commands?.configureLobbyWriters(lobbyWriters)
                    writerSupportValidated = resolvedSession != null
                } catch (error: Throwable) {
                    if (lobbyWriters.owners.isNotEmpty()) {
                        lastFailure = "LOBBY_WRITER_UNSUPPORTED"
                        lobbyWriters.owners.forEach { diagnosticFailures[it] = "LOBBY_WRITER_UNSUPPORTED" }
                    }
                    throw error
                }
                for (lease in loaded.toList()) enable(lease, instance, plan)
                catalog.diagnostics.requireEnabled(required + plan.owners.filterNotNull(), enabledPluginIds())
                check(instance.state == ComposedRoomState.READY) { "Component provider was revoked during activation" }
                validatePolicySelections()
                check(resolvedSession != null || PresentationSlot.entries.none { presentationRuntime.selection.selected(it) != null }) { "Presentation requires session notification support" }
                presentationRuntime.validateSelections()
                check(instance.activateAdmission() == OperationResult.Accepted) { "Admission activation was rejected" }
                state = State.RUNNING
                result
            }
        } catch (error: Throwable) {
            state = State.FAILED
            if (lastFailure == null) lastFailure = "PLUGIN_OR_ASSEMBLY_OPEN_FAILED"
            val cause = pluginFailureCause(error)
            roomHost?.room?.deactivateAdmission()
            cleanupAfterOpenFailure(cause)
            if (cause is InterruptedException) Thread.currentThread().interrupt()
            if (isFatalPluginError(cause)) throw cause
            logger.log(Level.WARNING, "Room composition could not be opened", error)
            RoomResult.Rejected(RoomFailure.FAILED)
        }
    }

    private fun resolveSession() {
        resolvedSession = sessionServices() ?: commands?.let { RoomPluginSessionServices(it, notifications) }
        resolvedSession?.installPresentation?.invoke(presentationRuntime)
    }

    /** Runs after the native component opens, but before plugin enable or admission activation. */
    private fun validateLobbyBackend() {
        if (selectedLobbyGates.isNotEmpty() && resolvedSession?.commands?.supportsNativeLobbyGate() != true) {
            lastFailure = "NATIVE_LOBBY_GATE_UNSUPPORTED"
            selectedLobbyGates.forEach { diagnosticFailures[it.owner] = "NATIVE_LOBBY_GATE_UNSUPPORTED" }
            error("Selected lobby action gates require a supported native lobby gate backend; PROTOCOL is unsupported")
        }
        if (lobbyWriters.owners.isNotEmpty() && resolvedSession == null) {
            lastFailure = "LOBBY_WRITER_UNSUPPORTED"
            lobbyWriters.owners.forEach { diagnosticFailures[it] = "LOBBY_WRITER_UNSUPPORTED" }
            error("Lobby writer selection requires supported official session services")
        }
    }

    private fun policyDomains(owner: String): Set<PolicyDomain> = allowedPolicies?.get(owner)
        ?: if (allowedPolicies == null) PolicyDomain.entries.filter { it != PolicyDomain.LOBBY_ACTION_GATE }.toSet() else emptySet()

    private fun validatePolicySelections() {
        policyRuntime?.requireValidSelection()
        connectionAdmission?.validateSelection()
    }

    fun step(): RoomResult<Unit> {
        checkThread()
        if (state != State.RUNNING || callbackDepth != 0) return RoomResult.Rejected(RoomFailure.INVALID_STATE)
        return try {
            val host = roomHost ?: return RoomResult.Rejected(RoomFailure.NOT_READY)
            val result = host.step()
            val instance = requireNotNull(host.room)
            val ready = instance.capabilities().filter { it.state == RoomCapabilityState.READY }.mapTo(mutableSetOf()) { it.id }
            for (lease in loaded.filter { it.active && !ready.containsAll(it.descriptor.requiredRoomCapabilities) }) {
                deactivate(lease)
                catalog.diagnostics.record(lease.descriptor, PluginState.FAILED,
                    "ROOM_CAPABILITY_REVOKED", "Required room capabilities were revoked")
            }
            val essential = required + instance.plan.owners.filterNotNull()
            if (!enabledPluginIds().containsAll(essential)) return failStep("REQUIRED_PLUGIN_REVOKED")
            try { validatePolicySelections() } catch (error: Throwable) {
                if (isFatalPluginError(pluginFailureCause(error))) throw error
                if (error is InterruptedException) throw error
                return failStep("SELECTED_POLICY_REVOKED")
            }
            if (result !is RoomResult.Value) return failStep("COMPONENT_STEP_FAILED")
            result
        } catch (error: Throwable) {
            failStep("PLUGIN_OR_COMPONENT_STEP_FAILED", error)
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        }
    }

    private fun failStep(code: String, primary: Throwable? = null): RoomResult<Unit> {
        lastFailure = code
        state = State.FAILED
        roomHost?.room?.deactivateAdmission()
        var failure = primary
        for (lease in loaded) try { deactivate(lease) } catch (error: Throwable) { failure = combine(failure, error) }
        if (failure != null && failure !== primary) throw failure
        return RoomResult.Rejected(RoomFailure.FAILED)
    }

    private fun preparePlugins() {
        val descriptors = configuredDescriptors
        require(descriptors.size <= 256) { "Room plugin limit exceeded" }
        for (descriptor in descriptors) {
            val missing = descriptor.requiredHostCapabilities - hostCapabilities
            if (missing.isNotEmpty()) {
                diagnosticFailures[descriptor.id] = "CAPABILITY_MISSING"
                catalog.diagnostics.record(descriptor, PluginState.FAILED, "CAPABILITY_MISSING",
                    "Room host lacks required capabilities: " + missing.joinToString { it.id })
                check(descriptor.id !in required) { "Required plugin host capability is missing" }
                continue
            }
            if (nativeServices?.ready(descriptor) == false) {
                diagnosticFailures[descriptor.id] = "NATIVE_SERVICES_UNAVAILABLE"
                check(descriptor.id !in required) { "Required plugin native services are not ready" }
                continue
            }
            var loader: URLClassLoader? = null
            var lease: Lease? = null
            try {
                val access = permissions[descriptor.id] ?: RoomPluginGrants()
                require(access.consume.containsAll(descriptor.requiredRoomCapabilities)) { "Required capability access was not granted" }
                loader = URLClassLoader(arrayOf(descriptor.file.toUri().toURL()), PluginApiParent(Plugin::class.java.classLoader))
                unclaimedLoaders += loader
                val plugin = invokePlugin {
                    val entry = Class.forName(descriptor.main, true, loader)
                    require(entry.classLoader === loader && Plugin::class.java.isAssignableFrom(entry)) { "Plugin entry must belong to its own loader" }
                    entry.getConstructor().newInstance() as Plugin
                }
                val owned = Lease(descriptor, plugin, loader, access, budgets[descriptor.id] ?: RoomPluginBudget())
                lease = owned
                loaded += owned
                unclaimedLoaders.remove(loader)
                if (descriptor.contributesRoomComponents) {
                    require(plugin is RoomComponentContributor) { "room-components requires RoomComponentContributor" }
                    var registrations = 0
                    val boundedContributor = object : RoomComponentContributor {
                        override fun registerRoomComponents(registrar: PluginRoomComponentRegistrar) {
                            plugin.registerRoomComponents(object : PluginRoomComponentRegistrar {
                                override fun register(definition: RoomComponentDefinition, factory: RoomComponentFactory): Registration {
                                    check(++registrations <= owned.budget.maxComponents) { "Plugin component quota exceeded" }
                                    return registrar.register(definition, factory)
                                }
                            })
                        }
                    }
                    owned.contribution = invokePlugin {
                        builder.registerContributorWithGrants(descriptor.id, boundedContributor,
                            componentGrants[descriptor.id]?.provide.orEmpty(),
                            componentGrants[descriptor.id]?.consume.orEmpty()) { owned.active }
                    }
                }
            } catch (error: Throwable) {
                val cause = pluginFailureCause(error)
                diagnosticFailures[descriptor.id] = "PREPARATION_FAILED"
                lease?.active = false
                catalog.diagnostics.failed(descriptor, error)
                try {
                    if (lease != null) rollback(lease)
                    else if (loader != null) { loader.close(); unclaimedLoaders.remove(loader) }
                } catch (cleanup: Throwable) {
                    val combined = combine(cause, cleanup)
                    if (isFatalPluginError(requireNotNull(combined))) throw combined
                    // Retained lease/loader blocks physical component release until explicit close succeeds.
                    throw cause
                }
                if (isFatalPluginError(cause) || cause is InterruptedException || descriptor.id in required) throw cause
                logger.log(Level.WARNING, "Plugin preparation failed: " + descriptor.id, error)
            }
        }
    }

    private fun enable(lease: Lease, instance: ComposedRoom?, plan: RoomAssemblyPlan?) {
        if (!lease.active) return
        val descriptor = lease.descriptor
        try {
            val capabilities = if (instance == null) PluginRoomCapabilities.Unsupported else {
                val ready = instance.capabilities().filter { it.state == RoomCapabilityState.READY }.mapTo(mutableSetOf()) { it.id }
                check(ready.containsAll(descriptor.requiredRoomCapabilities)) { "Required room capabilities are not ready" }
                builder.capabilitiesForPlugin(instance, instance.ref,
                    descriptor.requiredRoomCapabilities + descriptor.optionalRoomCapabilities, lease.grants.consume) { lease.active }
            }
            // Scope reads and owner creation happen only after the backend is open.
            val scope: () -> IoScope = resolvedSession?.commands?.let { it::pluginIoScope }
                ?: { IoScope(room = instance?.ref?.instance?.value) }
            lease.ioOwner = nativeServices?.owner(false, { lease.active }, scope)
            lease.serviceRegistry = lease.ioOwner?.let { nativeServices?.services(descriptor, it) { lease.active } }
                ?: PluginServiceRegistry.Unsupported
            val resources = object : PluginResources {
                override fun own(resource: AutoCloseable): Registration {
                    checkActive(lease)
                    return lease.resources.own(resource)
                }
            }
            val sessionContext = resolvedSession?.let {
                RoomPluginSessionContext(directory, descriptor, it,
                    announcements, lease.ioOwner, { checkActive(lease) }, { lease.active }).also { lease.sessionContext = it }
            }
            val base = contextFactory?.let { factory ->
                invokePlugin { factory.create(descriptor, capabilities, resources) { lease.active } }
            } ?: sessionContext?.create() ?: object : PluginContext {
                override val dataDirectory: Path = directory.resolve(descriptor.id).also { Files.createDirectories(it) }
                override val logger: Logger = Logger.getLogger("tserver.plugin." + descriptor.id)
            }
            val context = createContext(lease, base, capabilities, resources)
            val missing = descriptor.requiredHostCapabilities.filterNot(context::supports)
            if (missing.isNotEmpty()) {
                catalog.diagnostics.record(descriptor, PluginState.FAILED, "CAPABILITY_MISSING",
                    "Actual plugin lease lacks required capabilities: " + missing.joinToString { it.id })
                throw MissingActualCapabilities()
            }
            lease.enableAttempted = true
            invokePlugin { timing.measure("plugin " + descriptor.id + " onEnable") { lease.plugin.onEnable(context) } }
            check(lease.active) { "Plugin was revoked during activation" }
            lease.enabled = true
            catalog.diagnostics.enabled(descriptor)
        } catch (error: Throwable) {
            val cause = pluginFailureCause(error)
            diagnosticFailures[descriptor.id] = if (error is MissingActualCapabilities) "CAPABILITY_MISSING" else "ACTIVATION_FAILED"
            if (error !is MissingActualCapabilities) catalog.diagnostics.failed(descriptor, error)
            try { rollback(lease) } catch (cleanup: Throwable) {
                val combined = combine(cause, cleanup)
                if (isFatalPluginError(requireNotNull(combined))) throw combined
                throw cause
            }
            if (isFatalPluginError(cause) || cause is InterruptedException || descriptor.id in required || descriptor.id in plan?.owners.orEmpty()) throw cause
            logger.log(Level.WARNING, "Plugin activation failed: " + descriptor.id, error)
        }
    }

    private class MissingActualCapabilities : IllegalStateException("Required host capability is not available in actual context")

    private fun checkActive(lease: Lease) {
        checkThread()
        check(lease.active && !lease.disableCalled) { "Plugin lease is inactive" }
    }

    private fun own(lease: Lease, registration: () -> AutoCloseable): Registration {
        checkActive(lease)
        return ownRegistration(lease.resources, registration())
    }

    private fun createContext(lease: Lease, base: PluginContext, capabilities: PluginRoomCapabilities,
        resources: PluginResources): PluginContext {
        val descriptor = lease.descriptor
        val rawPresentation = if (resolvedSession?.notifications == null || allowedPresentations[descriptor.id].isNullOrEmpty()) PluginPresentation.Unsupported else
            presentationRuntime.forOwner(descriptor.id, allowedPresentations[descriptor.id].orEmpty()) { lease.active }
        val presentation = if (rawPresentation === PluginPresentation.Unsupported) rawPresentation else object : PluginPresentation {
            override fun register(slot: PresentationSlot, name: String, provider: PresentationProvider): Registration =
                own(lease) { rawPresentation.register(slot, name, provider) }
        }
        val domains = policyDomains(descriptor.id)
        val rawPolicies = policyRuntime?.forOwner(descriptor.id) { lease.active } ?: PluginPolicies.Unsupported
        val policies = if (policyRuntime == null || domains.isEmpty()) PluginPolicies.Unsupported else object : PluginPolicies {
            private fun register(domain: PolicyDomain, action: () -> Registration): Registration {
                checkActive(lease)
                check(domain in domains) { "Policy domain was not granted: " + domain }
                return own(lease, action)
            }
            override fun registerController(name: String, policy: ControllerPolicy) = register(PolicyDomain.CONTROLLER) { rawPolicies.registerController(name, policy) }
            override fun registerStartGate(name: String, policy: StartGatePolicy) = register(PolicyDomain.START_GATE) { rawPolicies.registerStartGate(name, policy) }
            override fun registerAdmissionGate(name: String, policy: AdmissionGatePolicy) = register(PolicyDomain.ADMISSION_GATE) { rawPolicies.registerAdmissionGate(name, policy) }
            override fun registerAutomaticEnd(name: String, policy: AutomaticEndPolicy) = register(PolicyDomain.AUTOMATIC_END) { rawPolicies.registerAutomaticEnd(name, policy) }
            override fun registerLobbyActionGate(name: String, policy: LobbyActionGatePolicy) = register(PolicyDomain.LOBBY_ACTION_GATE) { rawPolicies.registerLobbyActionGate(name, policy) }
        }
        val admission = if (allowedAdmission == null || descriptor.id in allowedAdmission) {
            connectionAdmission?.forOwner(descriptor.id) { lease.active } ?: PluginConnectionAdmission.Unsupported
        } else PluginConnectionAdmission.Unsupported
        val ownedAdmission = if (admission === PluginConnectionAdmission.Unsupported) admission else object : PluginConnectionAdmission {
            override fun register(name: String, policy: ConnectionAdmissionPolicy): Registration = own(lease) { admission.register(name, policy) }
            override fun register(
                name: String,
                policy: ConnectionAdmissionPolicy,
                outcomes: ConnectionAdmissionOutcomeListener,
            ): Registration = own(lease) { admission.register(name, policy, outcomes) }
        }
        val rawIntents = policyRuntime?.forOwnerIntents(descriptor.id) { lease.active } ?: AutomaticEndIntents.Unsupported
        val intents = if (rawIntents === AutomaticEndIntents.Unsupported) rawIntents else object : AutomaticEndIntents by rawIntents {
            override fun subscribe(listener: AutomaticEndIntentListener): Registration = own(lease) { rawIntents.subscribe(listener) }
        }
        val serviceRegistry = lease.serviceRegistry
        val services = if (serviceRegistry === PluginServiceRegistry.Unsupported) serviceRegistry else object : PluginServiceRegistry by serviceRegistry {
            override fun publish(id: tserver.api.service.PluginServiceId, handler: tserver.api.service.PluginServiceHandler): Registration =
                own(lease) { serviceRegistry.publish(id, handler) }
        }
        return object : PluginContext by base {
            override fun supports(capability: HostCapability): Boolean {
                if (!lease.active) return false
                return when (capability) {
                    HostCapability.IO -> lease.ioOwner != null
                    HostCapability.SCHEDULER -> lease.ioOwner != null && scheduler !== tserver.api.schedule.PluginScheduler.Unsupported
                    HostCapability.TASKS -> lease.ioOwner?.activeSafely() == true && tasks !== tserver.api.task.PluginTasks.Unsupported
                    HostCapability.STORAGE -> lease.ioOwner != null && storage !== tserver.api.storage.PluginStorage.Unsupported
                    HostCapability.SERVICES -> services !== PluginServiceRegistry.Unsupported
                    HostCapability.POLICIES -> policies !== PluginPolicies.Unsupported
                    HostCapability.AUTOMATIC_END_PROTECTION -> automaticEndProtection !== AutomaticEndProtectionRegistry.Unsupported
                    HostCapability.AUTOMATIC_END_INTENTS -> automaticEndIntents !== AutomaticEndIntents.Unsupported
                    HostCapability.CONNECTION_ADMISSION -> connectionAdmission !== PluginConnectionAdmission.Unsupported
                    HostCapability.COMMANDS -> commands !== PluginCommands.Unsupported
                    HostCapability.MESSAGES -> messages !== PluginMessages.Unsupported
                    HostCapability.EVENTS -> events !== PluginEvents.Unsupported
                    HostCapability.ANNOUNCEMENTS -> announcements !== PluginAnnouncements.Unsupported
                    HostCapability.PRESENTATION -> presentation !== PluginPresentation.Unsupported
                    HostCapability.GAMEPLAY -> gameplay !== tserver.api.gameplay.PluginGameplay.Unsupported
                    HostCapability.UNIT_OPERATIONS -> unitOperations !== tserver.api.gameplay.PluginUnitOperations.Unsupported
                    HostCapability.ROOM_VIEW -> roomView !== PluginRoomView.Unsupported
                    HostCapability.ROOM_AUTOMATION -> roomAutomation !== PluginRoomAutomation.Unsupported
                    HostCapability.RESOURCES, HostCapability.ROOM_CONTEXT -> true
                    HostCapability.ROOM_CAPABILITIES -> roomCapabilities !== PluginRoomCapabilities.Unsupported
                    HostCapability.APPLICATION_CONTEXT, HostCapability.WEB, HostCapability.SERVER -> false
                }
            }
            override val commands: PluginCommands = if (base.commands === PluginCommands.Unsupported) base.commands else object : PluginCommands {
                override fun observePlayerInput(listener: PlayerCommandInputListener): Registration = own(lease) {
                    base.commands.observePlayerInput(PlayerCommandInputListener { input ->
                        if (lease.active) listener.onInput(input)
                    })
                }
                override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration = own(lease) { base.commands.register(command, handler) }
            }
            override val announcements: PluginAnnouncements = if (base.announcements === PluginAnnouncements.Unsupported) base.announcements else PluginAnnouncements {
                checkActive(lease)
                check(presentationRuntime.selection.returnToLobby == null) { "Legacy return claims conflict with the explicitly selected presentation slot" }
                ownRegistration(lease.announcementResources, base.announcements.claimReturnAnnouncements())
            }
            override val events: PluginEvents = if (base.events === PluginEvents.Unsupported) base.events else object : PluginEvents {
                override fun subscribe(listener: RoomEventListener): Registration = own(lease) { base.events.subscribe(listener) }
                override fun matchHistory(afterSequence: Long, limit: Int,
                                          expectedSession: tserver.api.match.MatchHistorySession?): tserver.api.match.MatchHistoryResult {
                    checkActive(lease)
                    return base.events.matchHistory(afterSequence, limit, expectedSession)
                }
            }
            override val roomView: PluginRoomView = if (base.roomView === PluginRoomView.Unsupported) base.roomView else object : PluginRoomView by base.roomView {
                override fun subscribe(listener: RoomViewListener): Registration = own(lease) { base.roomView.subscribe(listener) }
            }
            override val roomAutomation: PluginRoomAutomation = if (base.roomAutomation === PluginRoomAutomation.Unsupported) base.roomAutomation else object : PluginRoomAutomation by base.roomAutomation {
                override fun subscribe(listener: RoomAutomationListener): Registration = own(lease) { base.roomAutomation.subscribe(listener) }
                override fun subscribeChanges(listener: RoomAutomationListener): Registration = own(lease) { base.roomAutomation.subscribeChanges(listener) }
                override fun requestObservation(): Boolean {
                    checkActive(lease)
                    return base.roomAutomation.requestObservation()
                }
                override val lobbyAutomation: PluginLobbyAutomation
                    get() = if (base.roomAutomation.lobbyAutomation === PluginLobbyAutomation.Unsupported) {
                        PluginLobbyAutomation.Unsupported
                    } else object : PluginLobbyAutomation by base.roomAutomation.lobbyAutomation {
                        override fun snapshot(snapshot: AutomationSnapshot): LobbyStateResult {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.snapshot(snapshot)
                        }
                        override fun submit(snapshot: AutomationSnapshot, operationKey: String, plan: LobbyPlan): LobbyPlanSubmission {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.submit(snapshot, operationKey, plan)
                        }
                        override fun operation(id: LobbyOperationId): LobbyPlanLookup {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.operation(id)
                        }
                        override fun cancel(id: LobbyOperationId): LobbyCancelResult {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.cancel(id)
                        }
                        override fun players(snapshot: AutomationSnapshot): LobbyPlayersResult {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.players(snapshot)
                        }
                        override fun setTeam(snapshot: AutomationSnapshot, playerId: String, team: Int,
                                             expectedSlot: Int?): LobbyAutomationResult {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.setTeam(snapshot, playerId, team, expectedSlot)
                        }
                        override fun movePlayer(snapshot: AutomationSnapshot, playerId: String, slot: Int?,
                                                team: Int?, expectedSlot: Int?): LobbyAutomationResult {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.movePlayer(snapshot, playerId, slot, team, expectedSlot)
                        }
                        override fun setMap(snapshot: AutomationSnapshot, map: LobbyMapSelection): LobbyAutomationResult {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.setMap(snapshot, map)
                        }
                        override fun updateSettings(
                            snapshot: AutomationSnapshot,
                            aiDifficulty: LobbyAiDifficulty?,
                            startingUnits: String?,
                            fog: LobbyFogMode?,
                            startingCredits: LobbyStartingCredits?,
                            incomeMultiplier: Float?,
                            noNukes: Boolean?,
                            sharedControl: Boolean?,
                            teamsLocked: Boolean?,
                        ): LobbyAutomationResult {
                            checkActive(lease)
                            return base.roomAutomation.lobbyAutomation.updateSettings(
                                snapshot, aiDifficulty, startingUnits, fog, startingCredits,
                                incomeMultiplier, noNukes, sharedControl, teamsLocked,
                            )
                        }
                    }
            }
            override val presentation: PluginPresentation = presentation
            override val services: PluginServiceRegistry = services
            override val connectionAdmission: PluginConnectionAdmission = ownedAdmission
            override val policies: PluginPolicies = policies
            override val automaticEndProtection: AutomaticEndProtectionRegistry =
                policyRuntime?.forOwnerProtection(descriptor.id) { lease.active } ?: AutomaticEndProtectionRegistry.Unsupported
            override val automaticEndIntents: AutomaticEndIntents = intents
            override val roomCapabilities: PluginRoomCapabilities = capabilities
            override val resources: PluginResources = resources
            override val io: tserver.api.io.PluginIo get() = lease.ioOwner ?: tserver.api.io.PluginIo.Unsupported
            override val scheduler: tserver.api.schedule.PluginScheduler get() = lease.ioOwner?.scheduler ?: tserver.api.schedule.PluginScheduler.Unsupported
            override val tasks: tserver.api.task.PluginTasks get() = lease.ioOwner?.taskService ?: tserver.api.task.PluginTasks.Unsupported
            override val storage: tserver.api.storage.PluginStorage = lease.ioOwner?.let { nativeServices?.storage(descriptor, it) }
                ?: tserver.api.storage.PluginStorage.Unsupported
        }
    }

    /** Revoke only this room's registries and this exact native lease, never all same-id owners. */
    private fun deactivate(lease: Lease) {
        lease.active = false
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) { try { action() } catch (error: Throwable) { failure = combine(failure, error) } }
        attempt { presentationRuntime.revokeOwner(lease.descriptor.id) }
        attempt { policyRuntime?.revokeOwner(lease.descriptor.id) }
        attempt { connectionAdmission?.revokeOwner(lease.descriptor.id) }
        attempt { lease.ioOwner?.close(); lease.ioClosed = true }
        attempt {
            (lease.serviceRegistry as? AutoCloseable)?.close()
            lease.serviceRegistry = PluginServiceRegistry.Unsupported
        }
        failure?.let { throw it }
    }

    private fun closeBusiness(lease: Lease) {
        catalog.diagnostics.closing(lease.descriptor)
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) { try { action() } catch (error: Throwable) { failure = combine(failure, error) } }
        attempt { deactivate(lease) }
        // The official announcement is restored before plugin onDisable, including enable rollback.
        attempt { lease.announcementResources.close() }
        if (lease.enableAttempted && !lease.disableCalled) {
            lease.disableCalled = true
            try { invokePlugin { timing.measure("plugin " + lease.descriptor.id + " onDisable") { lease.plugin.onDisable() } } }
            catch (error: Throwable) {
                val cause = pluginFailureCause(error)
                if (isFatalPluginError(cause) || cause is InterruptedException) failure = combine(failure, cause)
                else logger.log(Level.WARNING, "Plugin disable failed: " + lease.descriptor.id, error)
            }
        }
        attempt { lease.resources.close() }
        attempt { lease.sessionContext?.close(); lease.sessionContext = null }
        if (lease.ioOwner?.isDrained() == false) failure = combine(failure, tserver.runtime.io.PluginWorkDrainingException())
        failure?.let { throw it }
    }

    private fun rollback(lease: Lease) {
        closeBusiness(lease)
        // A contributor's loader must outlive its components, even if onEnable failed.
        if (lease.contribution == null && lease.businessClosed()) {
            lease.loader.close()
            loaded.remove(lease)
            catalog.diagnostics.closing(lease.descriptor, complete = true)
        }
    }

    override fun close() {
        checkThread()
        if (state == State.CLOSED) return
        check(callbackDepth == 0) { "Cannot reenter plugin shutdown from a plugin callback" }
        state = State.CLOSING
        roomHost?.room?.deactivateAdmission()
        loaded.forEach { it.active = false }
        var failure: Throwable? = null
        fun attempt(action: () -> Unit) { try { action() } catch (error: Throwable) { failure = combine(failure, error) } }
        for (lease in loaded.asReversed().toList()) attempt { closeBusiness(lease) }
        // In-flight work may still execute plugin code or use components. Retain all dependencies.
        if (loaded.any { !it.businessClosed() }) {
            throw failure ?: IllegalStateException("Plugin cleanup is not confirmed")
        }
        if (failure?.let(::isFatalPluginError) == true) throw requireNotNull(failure)
        var componentCloseConfirmed = false
        attempt {
            val result = roomHost?.shutdown()
            check(result == null || result is RoomResult.Value) { "Room component cleanup is not confirmed" }
            componentCloseConfirmed = true
        }
        if (!componentCloseConfirmed) throw requireNotNull(failure)
        for (lease in loaded.asReversed().toList()) attempt {
            lease.contribution?.close()
            lease.contribution = null
            lease.loader.close()
            loaded.remove(lease)
            catalog.diagnostics.closing(lease.descriptor, complete = true)
        }
        for (loader in unclaimedLoaders.toList()) attempt { loader.close(); unclaimedLoaders.remove(loader) }
        if (loaded.isEmpty() && unclaimedLoaders.isEmpty()) attempt { builder.close() }
        if (loaded.isEmpty() && unclaimedLoaders.isEmpty() && failure == null) {
            captureAutomationDiagnostic()
            resolvedSession = null
            state = State.CLOSED
        }
        failure?.let { throw it }
    }

    private fun cleanupAfterOpenFailure(primary: Throwable? = null) {
        try { close() } catch (cleanup: Throwable) {
            val cleanupCause = pluginFailureCause(cleanup)
            if (isFatalPluginError(cleanupCause) && primary?.let(::isFatalPluginError) != true) {
                if (primary != null && primary !== cleanupCause) cleanupCause.addSuppressed(primary)
                throw cleanupCause
            }
            if (primary != null) {
                if (cleanup !== primary) primary.addSuppressed(cleanup)
            } else logger.log(Level.WARNING, "Room open cleanup requires an explicit retry", cleanup)
        }
    }

    private fun combine(current: Throwable?, error: Throwable): Throwable {
        val cause = pluginFailureCause(error)
        if (cause is InterruptedException) Thread.currentThread().interrupt()
        if (current == null) return cause
        if (current === cause) return current
        return if (isFatalPluginError(cause) && !isFatalPluginError(current)) {
            cause.addSuppressed(current); cause
        } else { current.addSuppressed(cause); current }
    }

    private fun <T> invokePlugin(action: () -> T): T {
        callbackDepth++
        return try { action() } finally { callbackDepth-- }
    }

    private fun checkThread() { check(Thread.currentThread() === ownerThread) { "Room plugin lifecycle requires its owner thread" } }

    private class Lease(
        val descriptor: PluginDescriptor,
        val plugin: Plugin,
        val loader: URLClassLoader,
        val grants: RoomPluginGrants,
        val budget: RoomPluginBudget,
    ) {
        @Volatile var active = true
        var enabled = false
        var enableAttempted = false
        var disableCalled = false
        private val resourceBudget = RoomPluginResourceBudget(budget.maxResources)
        val resources = RoomPluginResourceScope(resourceBudget)
        val announcementResources = RoomPluginResourceScope(resourceBudget)
        var contribution: AutoCloseable? = null
        var ioOwner: tserver.runtime.io.PluginIoRuntime.Owner? = null
        var ioClosed = false
        var serviceRegistry: PluginServiceRegistry = PluginServiceRegistry.Unsupported
        var sessionContext: RoomPluginSessionContext? = null
        fun businessClosed(): Boolean = resources.isEmpty() && announcementResources.isEmpty() &&
            sessionContext == null && serviceRegistry === PluginServiceRegistry.Unsupported &&
            (ioOwner == null || ioClosed && ioOwner?.isDrained() == true)
    }
}
