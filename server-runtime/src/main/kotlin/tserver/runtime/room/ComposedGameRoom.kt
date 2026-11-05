package tserver.runtime.room

import tserver.runtime.toPublicStartAttempt

import tserver.api.application.RoomSnapshot
import tserver.api.application.RoomDiagnosticsSnapshot
import tserver.api.application.RoomConfigurationDiagnostic
import tserver.api.application.RoomWriterDiagnostic
import tserver.api.application.RoomAutomationDiagnostic
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.room.*
import tserver.runtime.application.ApplicationHostedRoom
import tserver.runtime.application.HostedGameRoom
import tserver.runtime.application.PendingRoomTransition
import tserver.runtime.plugin.*
import java.nio.file.Path

data class ComposedRoomPlugins(
    val directory: Path,
    val catalog: PluginCatalog,
    val required: Set<String>,
    val nativeServices: tserver.runtime.io.PluginNativeServices? = null,
    val policySelection: tserver.api.policy.PolicySelection = tserver.api.policy.PolicySelection(),
    val connectionAdmissionSelection: tserver.api.policy.ConnectionAdmissionSelection = tserver.api.policy.ConnectionAdmissionSelection(),
    val resolvedSpec: ResolvedRoomSpec? = null,
)

class ComposedGameRoom(
    private val server: ServerRef,
    private val newRef: () -> RoomRef,
    private val mode: OfficialRoomMode,
    private val factory: OfficialRoomFactory,
    private val plugins: ComposedRoomPlugins?,
    private val deferredRegistrationSupported: Boolean = false,
) : ApplicationHostedRoom {
    private val thread = RoomThread()
    private var builder: RoomCompositionBuilder? = null
    private var component: OfficialGameComponent? = null
    private var policyRuntime: tserver.runtime.policy.RoomPolicyRuntime? = null
    private var roomRef: RoomRef? = null
    private var requestAdmission: ConnectionAdmissionRuntime? = null
    private var admissionFactsRevision = 0L
    private var pluginHost: RoomCompositionPluginHost? = null
    private var host: ComposedRoomHost? = null
    private var cached: RoomSnapshot? = null
    @Volatile private var cachedDiagnostics: RoomDiagnosticsSnapshot? = null
    private var diagnosticSequence = 0L
    private var closed = false
    val resolvedSpec: ResolvedRoomSpec? get() = plugins?.resolvedSpec
    var appliedRevision: Long? = null
        private set
    private var configurationState = "AWAITING_HOST_VALIDATION"

    fun configurationReport(): String {
        thread.check()
        val spec = resolvedSpec ?: return "RoomSpec：兼容调用入口；状态=$configurationState"
        return buildString {
            append("RoomSpec ${spec.specId} schema=${spec.schema} type=${spec.roomType.value}\n")
            append("desired=${spec.desiredRevision} applied=${appliedRevision ?: "none"} state=$configurationState mode=${spec.applyMode}\n")
            append("digest=${spec.effectiveDigest}\n")
            spec.recommendationImports.forEach { report ->
                val imported = report.imported
                append("import=${imported.owner}:${imported.name}@${imported.version}#${imported.digest} applied=${report.appliedFields} overridden=${report.overriddenFields}\n")
            }
            spec.effectiveValues.toSortedMap().forEach { (field, value) ->
                val sources = spec.fieldSources[field].orEmpty().joinToString { "${it.kind}:${it.label}" }
                append("$field=$value [$sources]\n")
            }
        }.trimEnd()
    }
    @Volatile private var accepting = false
    val acceptsRegistration: Boolean get() = accepting
    val roomPolicyRuntime: tserver.runtime.policy.RoomPolicyRuntime? get() { thread.check(); return policyRuntime }
    val connectionAdmissionRuntime: ConnectionAdmissionRuntime? get() { thread.check(); return requestAdmission }
    val roomPresentationRuntime: tserver.runtime.notification.RoomPresentationRuntime? get() { thread.check(); return pluginHost?.presentationRuntime }
    val roomInstanceRef: RoomRef? get() { thread.check(); return roomRef }
    val hosted: HostedGameRoom? get() { thread.check(); return component?.hosted }
    val composition: ComposedRoom? get() { thread.check(); return pluginHost?.room ?: host?.room }

    override fun open(): OperationResult {
        thread.check()
        check(builder == null)
        val spec = resolvedSpec
        val assembly = RoomCompositionBuilder(
            maxComponents = spec?.limits?.maxComponents ?: 256,
            maxPerPlugin = spec?.limits?.maxComponentsPerPlugin ?: 32,
        ).also { builder = it }
        assembly.registerHostComponent(OfficialGameComponent.definition(mode)) {
            OfficialGameComponent(mode, factory).also { component = it }
        }
        val ref = newRef()
        roomRef = ref
        val policies = spec?.policySelection ?: plugins?.policySelection ?: tserver.api.policy.PolicySelection()
        val connectionPolicies = spec?.connectionAdmissionSelection ?: plugins?.connectionAdmissionSelection
            ?: tserver.api.policy.ConnectionAdmissionSelection()
        policyRuntime = tserver.runtime.policy.RoomPolicyRuntime(ref, policies).also {
            if (spec?.lobbyActionGates?.isNotEmpty() == true) it.selectLobbyActions(spec.lobbyActionGates)
        }
        requestAdmission = ConnectionAdmissionRuntime(ref, connectionPolicies, supported = deferredRegistrationSupported,
            maxPending = spec?.limits?.connectionMaxPending ?: 64,
            maxRequestsPerStep = spec?.limits?.connectionMaxRequestsPerStep ?: 8)
        val type = spec?.roomType ?: if (mode == OfficialRoomMode.GAME) StandardRoomTypes.GAME else StandardRoomTypes.ROOM
        val components = spec?.components ?: if (mode == OfficialRoomMode.GAME) emptySet()
            else setOf(OfficialGameComponent.definition(mode).id)
        val selectedProviders = spec?.selectedPolicyProviders ?: buildSet {
            policies.controller?.let { add(it.owner) }; policies.automaticEnd?.let { add(it.owner) }
            (policies.startGates + policies.admissionGates + connectionPolicies.policies).forEach { add(it.owner) }
        }
        val result = if (plugins != null) {
            val available = roomPluginHostCapabilities(sessionServicesAvailable = true,
                nativeServicesAvailable = plugins.nativeServices != null, policiesAvailable = true,
                connectionAdmissionAvailable = deferredRegistrationSupported)
            val lifecycle = spec?.createPluginHost(plugins.directory, plugins.catalog, assembly, server, ref,
                nativeServices = plugins.nativeServices, policyRuntime = policyRuntime,
                connectionAdmission = requestAdmission, sessionServices = { hosted?.pluginSessionServices },
                availableHostCapabilities = available,
            ) ?: RoomCompositionPluginHost(plugins.directory, plugins.catalog, assembly, server, type,
                components = components,
                grants = plugins.catalog.descriptors.associate { it.id to defaultRoomPluginGrants(it) },
                requiredPlugins = plugins.required + selectedProviders, roomRef = ref,
                nativeServices = plugins.nativeServices, policyRuntime = policyRuntime,
                connectionAdmission = requestAdmission, selectedPolicyProviders = selectedProviders,
                sessionServices = { hosted?.pluginSessionServices }, availableHostCapabilities = available,
            )
            lifecycle.also { pluginHost = it }.open()
        } else {
            ComposedRoomHost(server, assembly.plan(type, components)) { ref }.also { host = it }.open().also {
                if (it is RoomResult.Value) check(host!!.room!!.activateAdmission() == OperationResult.Accepted)
            }
        }
        if (result is RoomResult.Value) requestAdmission?.validateSelection()
        cached = hosted?.roomSnapshot()
        publishAdmissionFacts()
        accepting = result is RoomResult.Value && admissionOpen()
        if (result is RoomResult.Value) {
            appliedRevision = spec?.desiredRevision
            configurationState = "APPLIED"
            hosted?.publishOpened()
        } else configurationState = "OPEN_FAILED"
        publishDiagnostics()
        return if (result is RoomResult.Value) OperationResult.Accepted else OperationResult.Rejected(RejectReason.OPEN_FAILED)
    }

    fun step() {
        thread.check()
        val result = pluginHost?.step() ?: host?.step()
        accepting = result is RoomResult.Value && admissionOpen()
        cached = hosted?.roomSnapshot() ?: cached
        publishAdmissionFacts()
        publishDiagnostics()
        check(result is RoomResult.Value && composition?.state == ComposedRoomState.READY) { "Room component failed" }
    }

    /** Fresh scope publication is independent of the previous room-view roster and applicant queue. */
    private fun publishAdmissionFacts() {
        val runtime = requestAdmission ?: return
        val session = hosted?.session ?: run { runtime.invalidateFacts(); return }
        val report = try { session.report() } catch (_: Exception) { runtime.invalidateFacts(); return }
        val message = try { session.messageSnapshot() } catch (_: Exception) { null } ?: run { runtime.invalidateFacts(); return }
        val snapshot = try { session.snapshot() } catch (_: Exception) { null } ?: run { runtime.invalidateFacts(); return }
        if (message.sessionId != report.sessionId || message.generation != report.generation || message.phase != report.phase ||
            snapshot.sessionId != report.sessionId || snapshot.generation != report.generation) { runtime.invalidateFacts(); return }
        val after = try { session.report() } catch (_: Exception) { runtime.invalidateFacts(); return }
        if (after.sessionId != report.sessionId || after.generation != report.generation || after.phase != report.phase) {
            runtime.invalidateFacts(); return
        }
        val phase = when (report.phase) {
            tserver.game.EnginePhase.LOBBY -> tserver.api.RoomPhase.LOBBY
            tserver.game.EnginePhase.IN_MATCH -> tserver.api.RoomPhase.IN_MATCH
            else -> { runtime.invalidateFacts(); return }
        }
        runtime.attach(tserver.api.MessageScope(report.sessionId.value, message.instanceId, report.generation.value, phase),
            if (phase == tserver.api.RoomPhase.LOBBY) GamePhase.LOBBY else GamePhase.IN_MATCH,
            RoomSampleQuality.FRESH, ++admissionFactsRevision)
    }

    /** Called once after the current room step and IO completions, never from a network callback. */
    fun stepConnectionAdmission() { thread.check(); requestAdmission?.step(); publishDiagnostics() }

    fun consumeRoomTransition(): PendingRoomTransition? = hosted?.consumeRoomTransition()
    fun admissionOpen(): Boolean = !closed && composition?.admissionDecision() == AdmissionDecision.OPEN
    /** Cross-thread readers only observe the last owner-thread publication. */
    override fun roomDiagnostics(): RoomDiagnosticsSnapshot? = cachedDiagnostics

    private fun publishDiagnostics() {
        thread.check()
        val ref = roomRef ?: return
        val configuration = resolvedSpec?.let { spec -> RoomConfigurationDiagnostic(spec.specId,
            spec.desiredRevision, appliedRevision, spec.effectiveDigest, configurationState) }
        pluginHost?.let {
            cachedDiagnostics = it.diagnostics(configuration)
            return
        }
        val writers = resolvedSpec?.lobbyWriters ?: RoomWriteSelection()
        val automation = hosted?.session?.automationCoordinator?.diagnosticSnapshot()?.let { snapshot ->
            RoomAutomationDiagnostic(snapshot.boundary, snapshot.pending, snapshot.unknownScope,
                snapshot.rejectedAdmissions, snapshot.rejectedExecutions, snapshot.droppedReceipts, snapshot.lastCodes.lastOrNull())
        } ?: cachedDiagnostics?.automation
        cachedDiagnostics = RoomDiagnosticsSnapshot(ref,
            if (closed) "CLOSED" else host?.state?.name ?: "NEW",
            policyRuntime?.now() ?: java.time.Instant.now(), ++diagnosticSequence, configuration, emptyList(),
            policyRuntime?.diagnosticProviders().orEmpty() + requestAdmission?.diagnosticProviders().orEmpty(),
            policyRuntime?.diagnosticDecisions().orEmpty() + requestAdmission?.diagnosticDecisions().orEmpty(),
            policyRuntime?.diagnosticProtections().orEmpty(), policyRuntime?.diagnosticIntents().orEmpty(),
            requestAdmission?.diagnosticStates().orEmpty(), emptyList(),
            RoomWriterDiagnostic(writers.teams, writers.settings, writers.members, writers.moderation), automation,
            hosted?.session?.report()?.startAttempt?.toPublicStartAttempt())
    }

    override fun roomSnapshot(): RoomSnapshot? = hosted?.roomSnapshot()?.also { cached = it } ?: cached
    override fun returnToLobby(delaySeconds: Int) = hosted?.returnToLobby(delaySeconds) ?: OperationResult.Rejected(RejectReason.INVALID_STATE)
    override fun lifecycleOperation() = hosted?.lifecycleOperation()
    override fun pollLifecycle() = hosted?.pollLifecycle()
    override fun close(): OperationResult {
        thread.check()
        if (closed) return OperationResult.Accepted
        accepting = false
        configurationState = "CLOSING"
        requestAdmission?.close()
        cached = hosted?.roomSnapshot() ?: cached
        try {
            val plugins = pluginHost
            if (plugins != null) plugins.close()
            else if (host?.shutdown()?.let { it !is RoomResult.Value } == true) {
                configurationState = "CLOSE_FAILED"
                publishDiagnostics()
                return OperationResult.Rejected(RejectReason.RELEASE_FAILED)
            }
            builder?.close()
            policyRuntime?.close()
            closed = true
            configurationState = "CLOSED"
            publishDiagnostics()
            policyRuntime = null
            requestAdmission = null
            roomRef = null
            return OperationResult.Accepted
        } catch (error: Exception) {
            configurationState = "CLOSE_FAILED"
            publishDiagnostics()
            if (error is InterruptedException) Thread.currentThread().interrupt()
            return OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        }
    }
    override fun pollClose() = close()
    override fun isCloseConfirmed(): Boolean = closed
    override fun isClosePending(): Boolean = pluginHost?.isClosePending ?: (host?.state == tserver.runtime.application.HostState.CLOSING)
}
