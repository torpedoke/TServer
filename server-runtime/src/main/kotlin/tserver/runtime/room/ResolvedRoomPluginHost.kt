package tserver.runtime.room

import tserver.api.HostCapability
import tserver.room.RoomRef
import tserver.room.ServerRef
import tserver.runtime.io.PluginNativeServices
import tserver.runtime.plugin.*
import tserver.runtime.policy.RoomPolicyRuntime
import java.nio.file.Path

/** Applies the frozen spec to the single lifecycle engine; every production backend uses this binding. */
fun ResolvedRoomSpec.createPluginHost(
    directory: Path,
    catalog: PluginCatalog,
    builder: RoomCompositionBuilder,
    server: ServerRef,
    roomRef: RoomRef,
    nativeServices: PluginNativeServices? = null,
    policyRuntime: RoomPolicyRuntime? = null,
    connectionAdmission: ConnectionAdmissionRuntime? = null,
    sessionServices: () -> RoomPluginSessionServices? = { null },
    availableHostCapabilities: Set<HostCapability> = roomPluginHostCapabilities(
        nativeServicesAvailable = nativeServices != null, policiesAvailable = policyRuntime != null,
        connectionAdmissionAvailable = connectionAdmission?.supported == true),
): RoomCompositionPluginHost {
    val hasPolicies = policySelection.controller != null || policySelection.automaticEnd != null ||
        policySelection.startGates.isNotEmpty() || policySelection.admissionGates.isNotEmpty() || lobbyActionGates.isNotEmpty()
    require(!hasPolicies || policyRuntime != null) { "Selected room policies require a real policy runtime" }
    require(policyRuntime == null || policyRuntime.belongsTo(roomRef) && policyRuntime.selection() == policySelection) {
        "Policy runtime does not match the resolved room/selection"
    }
    require(connectionAdmissionSelection.policies.isEmpty() || connectionAdmission?.supported == true) {
        "Selected request policies require a supported connection admission runtime"
    }
    require(connectionAdmission == null || connectionAdmission.room == roomRef && connectionAdmission.matchesSelection(connectionAdmissionSelection)) {
        "Connection admission runtime does not match the resolved room/selection"
    }
    val actual = catalog.forLifecycle(PluginLifecycle.ROOM).associateBy { it.id }
    require(enabledPlugins.all { id -> actual[id]?.let {
        it.version == plugins[id]?.version && it.apiVersion == plugins[id]?.apiVersion
    } == true }) { "Resolved plugin set no longer matches the catalog" }
    return RoomCompositionPluginHost(directory, catalog, builder, server, roomType,
        components = components, grants = grants, requiredPlugins = requiredPlugins,
        includeDefaults = includeDefaults, excludedDefaults = excludedDefaults, roomRef = roomRef,
        pluginFilter = { it.id in enabledPlugins }, nativeServices = nativeServices,
        policyRuntime = policyRuntime, connectionAdmission = connectionAdmission,
        selectedPolicyProviders = selectedPolicyProviders, sessionServices = sessionServices,
        availableHostCapabilities = availableHostCapabilities, policyGrants = policyGrants,
        connectionAdmissionGrants = connectionAdmissionGrants, pluginBudgets = budgets,
        presentationSelection = presentationSelection, presentationGrants = presentationGrants,
        lobbyWriters = lobbyWriters, lobbyActionGates = lobbyActionGates,
    )
}
