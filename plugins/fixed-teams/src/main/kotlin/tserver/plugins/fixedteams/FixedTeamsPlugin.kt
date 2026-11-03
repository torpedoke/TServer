package tserver.plugins.fixedteams

import tserver.api.*
import tserver.api.policy.GateDecision
import tserver.api.policy.GateReason
import tserver.api.room.ConnectionView
import tserver.api.room.RoomViewSnapshot

/**
 * 按大厅快照中的真实槽位进行固定分队。
 *
 * 队伍锁通过公开设置入口写入。插件只在观察到名册/队伍与配置一致后才标记该
 * 代次已应用；未设置锁不会伪装成入口保护。开局一致性由独立 StartGatePolicy
 * 提供，是否选中该策略仍由 RoomSpec 配置决定。
 */
class FixedTeamsPlugin : Plugin {
    private val registrations = mutableListOf<Registration>()
    private var active = false
    private var config = FixedTeamsConfiguration()
    private var latest: AutomationSnapshot? = null
    private var appliedScope: MessageScope? = null
    private var appliedRoster: List<Pair<Int, Int>>? = null
    private var appliedLock = false
    private var observedTargets = false
    private var uncertainScope: MessageScope? = null
    private var lastSubmissionFailure: Pair<MessageScope, LobbyAutomationResult>? = null
    private var lastExecutionFailure: String? = null

    override fun onEnable(context: PluginContext) {
        config = FixedTeamsConfiguration.load(context.dataDirectory)
        active = true
        reset()
        uncertainScope = null
        lastSubmissionFailure = null
        try {
            registrations += context.roomAutomation.subscribe(RoomAutomationListener { snapshot ->
                observe(context, snapshot)
            })
            if (context.supports(HostCapability.POLICIES)) {
                registrations += context.policies.registerStartGate("fixed-teams") { facts ->
                    if (!config.enabled || consistent(facts.view)) {
                        GateDecision.Allow
                    } else {
                        GateDecision.Deny(GateReason.POLICY)
                    }
                }
            }
            registrations += context.commands.register(PluginCommand(
                name = "fixedteams",
                description = "查看固定分队编排状态",
                access = CommandAccess.EVERYONE,
                phases = setOf(RoomPhase.LOBBY),
            ), PluginCommandHandler {
                CommandResponse(ReplyStatus.SUCCESS, status())
            })
        } catch (error: Throwable) {
            onDisable()
            throw error
        }
        context.logger.info("固定分队：${if (config.enabled) "启用" else "关闭"}，锁队=${config.lockTeams}，" +
            "规则 ${config.assignments.size} 条")
    }

    override fun onDisable() {
        active = false
        registrations.asReversed().forEach { it.close() }
        registrations.clear()
        reset()
    }

    private fun reset() {
        latest = null
        appliedScope = null
        appliedRoster = null
        appliedLock = false
        observedTargets = false
    }

    private fun observe(context: PluginContext, snapshot: AutomationSnapshot) {
        if (!active) return
        latest = snapshot
        val receipts = context.roomAutomation.drainExecutions()
        if (receipts.droppedThroughSequence != null) uncertainScope = snapshot.scope
        for (receipt in receipts.results) {
            if (receipt.kind !in setOf(AutomationOperationKind.SET_TEAM, AutomationOperationKind.MOVE_PLAYER, AutomationOperationKind.UPDATE_SETTINGS)) continue
            if (receipt.state == AutomationExecutionState.UNKNOWN) uncertainScope = receipt.scope
            if (receipt.state == AutomationExecutionState.UNKNOWN || receipt.state == AutomationExecutionState.REJECTED) {
                resetApplied()
                val code = "${receipt.state}:${receipt.code}"
                if (lastExecutionFailure != code) context.logger.warning("固定分队执行结果：state=${receipt.state} code=${receipt.code} sequence=${receipt.sequence}")
                lastExecutionFailure = code
            }
        }
        if (uncertainScope == snapshot.scope) { resetApplied(); return }
        if (!config.enabled || snapshot.scope.phase != RoomPhase.LOBBY) return
        if (config.assignments.isEmpty()) {
            resetApplied()
            observedTargets = false
            return
        }
        val lobby = when (val result = context.roomAutomation.lobbyAutomation.players(snapshot)) {
            is LobbyPlayersResult.Available -> result
            is LobbyPlayersResult.Rejected -> {
                resetApplied()
                logFailure(context, snapshot, result.reason)
                return
            }
        }
        val players = lobby.players
        val assignment = assignment(players)
        val lock = config.lockTeams
        val teamsLocked = lobby.teamsLocked
        val hasTargets = players.any { it.playerId in assignment.targets }
        observedTargets = hasTargets
        // Authoritative facts, not a remembered queue admission, determine whether any write is needed.
        if (hasTargets && (!assignment.satisfied || (lock && teamsLocked != true))) {
            var failed: LobbyAutomationResult? = null
            for (player in players.filter { it.playerId in assignment.targets }) {
                val team = config.assignmentFor(player.slot) ?: continue
                if (player.team == team) continue
                val result = context.roomAutomation.lobbyAutomation.setTeam(
                    snapshot, player.playerId, team, expectedSlot = player.slot,
                )
                if (result != LobbyAutomationResult.ACCEPTED) {
                    failed = result
                    break
                }
            }
            if (failed == null && lock) {
                val result = context.roomAutomation.lobbyAutomation.updateSettings(
                    snapshot, teamsLocked = true,
                )
                if (result != LobbyAutomationResult.ACCEPTED) failed = result
            }
            if (failed != null) {
                resetApplied()
                logFailure(context, snapshot, failed)
                return
            }
        }
        // A queue receipt is not a readback: only the next authoritative observation confirms application.
        if (!assignment.satisfied || lock && hasTargets && teamsLocked != true) { resetApplied(); return }
        appliedScope = snapshot.scope
        appliedRoster = expectedRoster(players)
        appliedLock = lock && hasTargets && teamsLocked == true
    }

    private data class Assignment(
        val targets: Set<String>,
        val satisfied: Boolean,
    )

    private fun assignment(players: List<LobbyPlayerState>): Assignment {
        val bySlot = players.filter { it.slot >= 0 }.associateBy { it.slot }
        val targets = config.assignments.keys.mapNotNull(bySlot::get).map { it.playerId }.toSet()
        val satisfied = config.assignments.all { (slot, team) ->
            bySlot[slot]?.let { player -> player.connected && player.team == team } != false
        }
        return Assignment(targets, satisfied)
    }

    private fun roster(players: List<LobbyPlayerState>): List<Pair<Int, Int>> =
        players.map { it.slot to (it.team ?: -1) }.sortedBy { it.first }

    private fun expectedRoster(players: List<LobbyPlayerState>): List<Pair<Int, Int>> =
        players.map { player ->
            player.slot to (config.assignmentFor(player.slot) ?: player.team ?: -1)
        }.sortedBy { it.first }

    private fun consistent(view: RoomViewSnapshot): Boolean {
        if (!config.enabled) return true
        val targets = view.connections.filter { connection ->
            connection.connected() && config.assignmentFor(connection.slot) != null
        }
        if (targets.isEmpty()) return true
        if (config.lockTeams && view.teamsLocked != true) return false
        return targets.all { connection -> connection.team == config.assignmentFor(connection.slot) }
    }

    private fun ConnectionView.connected(): Boolean =
        remoteHuman || ai == true || spectator == true

    private fun logFailure(context: PluginContext, snapshot: AutomationSnapshot, result: LobbyAutomationResult) {
        val failure = snapshot.scope to result
        if (lastSubmissionFailure != failure) context.logger.warning("固定分队未应用：$result，代次=${snapshot.scope.generation}")
        lastSubmissionFailure = failure
    }

    private fun resetApplied() {
        appliedScope = null
        appliedRoster = null
        appliedLock = false
    }

    private fun status(): String {
        val scope = latest?.scope
        val active = config.enabled && config.assignments.isNotEmpty()
        val meaningful = active && observedTargets
        return "固定分队：${if (config.enabled) "启用" else "关闭"}；锁队=${config.lockTeams}；" +
            "规则=${config.assignments.size}；执行待人工核验=${scope != null && uncertainScope == scope}；已应用=${!meaningful || scope != null && appliedScope == scope &&
                appliedLock == config.lockTeams}"
    }
}
