package tserver.runtime.room

import tserver.api.application.RoomSnapshot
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
)

class ComposedGameRoom(
    private val server: ServerRef,
    private val newRef: () -> RoomRef,
    private val mode: OfficialRoomMode,
    private val factory: OfficialRoomFactory,
    private val plugins: ComposedRoomPlugins?,
) : ApplicationHostedRoom {
    private val thread = RoomThread()
    private var builder: RoomCompositionBuilder? = null
    private var component: OfficialGameComponent? = null
    private var policyRuntime: tserver.runtime.policy.RoomPolicyRuntime? = null
    private var roomRef: RoomRef? = null
    private var pluginHost: RoomCompositionPluginHost? = null
    private var host: ComposedRoomHost? = null
    private var cached: RoomSnapshot? = null
    private var closed = false
    @Volatile private var accepting = false
    val acceptsRegistration: Boolean get() = accepting
    val roomPolicyRuntime: tserver.runtime.policy.RoomPolicyRuntime? get() { thread.check(); return policyRuntime }
    val roomInstanceRef: RoomRef? get() { thread.check(); return roomRef }
    val hosted: HostedGameRoom? get() { thread.check(); return component?.hosted }
    val composition: ComposedRoom? get() { thread.check(); return pluginHost?.room ?: host?.room }

    override fun open(): OperationResult {
        thread.check()
        check(builder == null)
        val assembly = RoomCompositionBuilder().also { builder = it }
        assembly.registerHostComponent(OfficialGameComponent.definition(mode)) {
            OfficialGameComponent(mode, factory).also { component = it }
        }
        val ref = newRef()
        roomRef = ref
        policyRuntime = tserver.runtime.policy.RoomPolicyRuntime(ref, plugins?.policySelection ?: tserver.api.policy.PolicySelection())
        val type = if (mode == OfficialRoomMode.GAME) StandardRoomTypes.GAME else StandardRoomTypes.ROOM
        val components = setOf(OfficialGameComponent.definition(mode).id)
        val result = if (plugins != null) {
            RoomCompositionPluginHost(plugins.directory, plugins.catalog, assembly, server, type,
                components = components,
                grants = plugins.catalog.descriptors.associate { it.id to defaultRoomPluginGrants(it) },
                requiredPlugins = plugins.required, roomRef = ref,
                nativeServices = plugins.nativeServices,
                policyRuntime = policyRuntime,
                pluginFilter = { it.requiresCompositionHost() },
            ).also { pluginHost = it }.open()
        } else {
            ComposedRoomHost(server, assembly.plan(type, components)) { ref }.also { host = it }.open().also {
                if (it is RoomResult.Value) check(host!!.room!!.activateAdmission() == OperationResult.Accepted)
            }
        }
        cached = hosted?.roomSnapshot()
        accepting = result is RoomResult.Value && admissionOpen()
        return if (result is RoomResult.Value) OperationResult.Accepted else OperationResult.Rejected(RejectReason.OPEN_FAILED)
    }

    fun step() {
        thread.check()
        val result = pluginHost?.step() ?: host?.step()
        accepting = result is RoomResult.Value && admissionOpen()
        cached = hosted?.roomSnapshot() ?: cached
        check(result is RoomResult.Value && composition?.state == ComposedRoomState.READY) { "Room component failed" }
    }

    fun consumeRoomTransition(): PendingRoomTransition? = hosted?.consumeRoomTransition()
    fun admissionOpen(): Boolean = !closed && composition?.admissionDecision() == AdmissionDecision.OPEN
    override fun roomSnapshot(): RoomSnapshot? = hosted?.roomSnapshot()?.also { cached = it } ?: cached
    override fun returnToLobby(delaySeconds: Int) = hosted?.returnToLobby(delaySeconds) ?: OperationResult.Rejected(RejectReason.INVALID_STATE)
    override fun lifecycleOperation() = hosted?.lifecycleOperation()
    override fun pollLifecycle() = hosted?.pollLifecycle()
    override fun close(): OperationResult {
        thread.check()
        if (closed) return OperationResult.Accepted
        accepting = false
        cached = hosted?.roomSnapshot() ?: cached
        try {
            val plugins = pluginHost
            if (plugins != null) plugins.close()
            else if (host?.shutdown()?.let { it !is RoomResult.Value } == true) return OperationResult.Rejected(RejectReason.RELEASE_FAILED)
            builder?.close()
            policyRuntime?.close()
            policyRuntime = null
            roomRef = null
            closed = true
            return OperationResult.Accepted
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            return OperationResult.Rejected(RejectReason.RELEASE_FAILED)
        }
    }
    override fun pollClose() = close()
    override fun isCloseConfirmed(): Boolean = closed
    override fun isClosePending(): Boolean = pluginHost?.isClosePending ?: (host?.state == tserver.runtime.application.HostState.CLOSING)
}
