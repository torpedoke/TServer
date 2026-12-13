package example.defaultmap

import tserver.api.*
import tserver.api.policy.GateDecision
import tserver.api.policy.GateReason

/** One initialization per ROOM plugin instance, using only the distributed public SDK. */
class DefaultMapPlugin(
    private val configuredMapId: String? = System.getenv("TSERVER_EXAMPLE_DEFAULT_MAP"),
) : Plugin {
    private enum class Status { WAITING, PENDING, READY, BLOCKED }
    private var status = Status.WAITING
    private var initialScope: MessageScope? = null
    private var pending: LobbyOperationId? = null
    private var expectedRevision: Long? = null
    private var observation: Registration? = null
    private var gate: Registration? = null

    override fun onEnable(context: PluginContext) {
        val mapId = requireNotNull(configuredMapId) { "Set TSERVER_EXAMPLE_DEFAULT_MAP=<custom map relative path>" }
        require(mapId.isNotBlank() && mapId.length <= 1024 && mapId.none(Char::isISOControl)) {
            "TSERVER_EXAMPLE_DEFAULT_MAP must be a nonblank catalogue ID without control characters (max 1024)"
        }
        val target = LobbyMapSelection(LobbyMapType.CUSTOM, mapId)
        val automation = context.roomAutomation
        val lobby = automation.lobbyAutomation
        gate = context.policies.registerStartGate("map-ready") { facts ->
            if (status == Status.READY && sameRoom(facts.scope)) GateDecision.Allow
            else GateDecision.Deny(GateReason.NOT_READY)
        }
        observation = automation.subscribeChanges { snapshot ->
            if (status == Status.BLOCKED || status == Status.READY) return@subscribeChanges
            if (initialScope == null) initialScope = snapshot.scope
            // A transition before confirmation is not permission to replay a possibly executed write.
            if (snapshot.scope != initialScope || snapshot.scope.phase != RoomPhase.LOBBY) {
                block(context, "SCOPE_CHANGED: initialization did not finish in its original lobby")
                return@subscribeChanges
            }
            val state = when (val result = lobby.snapshot(snapshot)) {
                is LobbyStateResult.Available -> result.state
                is LobbyStateResult.Rejected -> {
                    if (result.reason != LobbyPlanCode.FACTS_UNAVAILABLE)
                        block(context, "SNAPSHOT_${result.reason}")
                    return@subscribeChanges
                }
            }
            if (state.scope != snapshot.scope) {
                block(context, "FACT_SCOPE_MISMATCH")
                return@subscribeChanges
            }
            if (status == Status.PENDING) {
                val lookup = lobby.operation(requireNotNull(pending))
                if (lookup !is LobbyPlanLookup.Available) {
                    block(context, "RECEIPT_UNAVAILABLE: do not resubmit an untraceable write")
                    return@subscribeChanges
                }
                val result = lookup.operation
                if (result.id != pending || result.scope != initialScope || result.expectedRevision != expectedRevision) {
                    block(context, "RECEIPT_MISMATCH")
                    return@subscribeChanges
                }
                when (result.status) {
                    LobbyPlanStatus.PENDING, LobbyPlanStatus.RUNNING -> Unit
                    LobbyPlanStatus.CONFIRMED -> {
                        if (result.changes.size == 1 && result.changes.single().index == 0 &&
                            result.changes.single().status == LobbyChangeStatus.CONFIRMED && state.settings.map == target) {
                            ready(context)
                        } else block(context, "READBACK_MISMATCH: receipt and actual map must both confirm")
                    }
                    else -> block(context, "EXECUTION_${result.status}: no automatic retry")
                }
                return@subscribeChanges
            }
            val catalog = state.catalog ?: return@subscribeChanges // Wait for real directory facts; no timer.
            if (target.type in catalog.disabledMapTypes || catalog.maps.none { it.selection == target }) {
                block(context, "MAP_UNAVAILABLE: enable/install the exact custom map ID: $mapId")
                return@subscribeChanges
            }
            if (state.settings.map == target) {
                ready(context) // Already selected: no write is necessary.
                return@subscribeChanges
            }
            if (LobbyOperation.UPDATE_SETTINGS !in state.supportedOperations) {
                block(context, "UNSUPPORTED: this backend cannot update lobby settings")
                return@subscribeChanges
            }
            // Consume the attempt before submission, including a thrown call with unknown side effects.
            status = Status.PENDING
            expectedRevision = state.revision
            val submission = try {
                lobby.submit(snapshot, "initial-map", LobbyPlan(state.revision,
                    listOf(LobbyChange.SettingsPatch(map = target))))
            } catch (error: Exception) {
                block(context, "SUBMISSION_UNKNOWN: ${error.javaClass.simpleName}; do not retry")
                return@subscribeChanges
            }
            when (submission) {
                is LobbyPlanSubmission.Accepted -> pending = submission.id
                is LobbyPlanSubmission.Rejected -> block(context,
                    "SUBMISSION_${submission.reason}: check room.spec.writers.settings=example-default-map")
            }
        }
    }

    private fun sameRoom(scope: MessageScope): Boolean = initialScope?.let {
        it.sessionId == scope.sessionId && it.instanceId == scope.instanceId
    } == true

    private fun ready(context: PluginContext) {
        status = Status.READY
        context.logger.info("Default map initialization confirmed; subsequent host selections are preserved")
    }

    private fun block(context: PluginContext, reason: String) {
        status = Status.BLOCKED
        context.logger.warning("Default map initialization blocked: $reason; fix configuration and recreate the room")
    }

    override fun onDisable() {
        status = Status.BLOCKED
        try { observation?.close() } finally { gate?.close() }
        observation = null
        gate = null
    }
}
