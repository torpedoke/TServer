package tserver.plugins.fixedteams

import tserver.api.*
import tserver.api.policy.*
import tserver.api.room.RoomViewSnapshot
import kotlin.random.Random

/** One rule owner, driven by fact/receipt changes. Commands store intent, never old write snapshots. */
class FixedTeamsPlugin : Plugin {
    private val registrations = mutableListOf<Registration>()
    private val bootstrap = FixedSlotAiBootstrap()
    private var startGateRegistered = false
    private var connectionGateRegistered = false
    private var bootstrapAuthorityProblem: String? = null
    private var active = false
    private var config = FixedTeamsConfiguration()
    private var enabled = false
    private var mode: TeamLayoutSpec? = null
    private var latest: AutomationSnapshot? = null
    private var lobby: LobbyState? = null
    private var requested: LayoutRequest? = null
    private var inFlight: PendingPlan? = null
    private var assignments = emptyMap<String, Int>()
    private var rememberedJoins = emptyMap<String, Long>()
    private var uncertain: MessageScope? = null
    private var failedRevision: Pair<MessageScope, Long>? = null
    private var operationSequence = 0L
    private var applied = false
    private var ready = false
    private var detail = "等待可信大厅快照"
    private var lastNotice: Pair<MessageScope, String>? = null

    private data class LayoutRequest(
        val spec: TeamLayoutSpec?, val persistent: Boolean, val scope: MessageScope,
        val actorId: String?, val target: MessageTarget?,
    )
    private data class PendingPlan(
        val id: LobbyOperationId, val scope: MessageScope, val assignments: Map<String, Int>,
        val lock: Boolean?, val request: LayoutRequest?, val ready: Boolean, val problems: List<String>,
        val joins: Map<String, Long>,
    )

    override fun onEnable(context: PluginContext) {
        config = FixedTeamsConfiguration.load(context.dataDirectory)
        enabled = config.enabled
        mode = config.mode
        active = true
        latest = null
        lobby = null
        requested = null
        inFlight = null
        assignments = emptyMap()
        rememberedJoins = emptyMap()
        uncertain = null
        failedRevision = null
        applied = false
        ready = false
        lastNotice = null
        startGateRegistered = false
        connectionGateRegistered = false
        bootstrapAuthorityProblem = null
        try {
            registrations += context.roomAutomation.subscribeChanges { observe(context, it) }
            registerGates(context)
            registrations += context.commands.register(PluginCommand(
                name = "fixedteams", description = "查看编队模式、执行状态及无法开局的具体条件",
                access = CommandAccess.EVERYONE, phases = RoomPhase.entries.toSet(), aliases = listOf("teamstatus"),
            )) { CommandResponse(ReplyStatus.SUCCESS, status()) }
            registrations += context.commands.register(PluginCommand(
                name = "setteams", description = "一次性重排当前参战者；不持续重排后来加入的人",
                access = CommandAccess.ROOM_CONTROLLER, phases = setOf(RoomPhase.LOBBY),
                aliases = listOf("teams", "设置队伍"),
                arguments = listOf(TextArgument("布局", purpose = "两队、三队、混战、全员观战或人数列表", example = "ffa")),
                examples = listOf("setteams 2t", "setteams 3t", "setteams ffa", "setteams spectators", "setteams 2v2v2v2"),
            )) { call -> request(context, call, persistent = false) }
            registrations += context.commands.register(PluginCommand(
                name = "teammode", description = "设置会话内持续编队规则；新人补位，离开不洗牌；off 停止维护",
                access = CommandAccess.ROOM_CONTROLLER, phases = setOf(RoomPhase.LOBBY), aliases = listOf("编队模式"),
                arguments = listOf(TextArgument("布局", optional = true, defaultValue = "status", example = "2v2v2v2")),
                examples = listOf("teammode ffa", "teammode 2v2v2v2", "teammode off"),
            )) { call -> request(context, call, persistent = true) }
        } catch (error: Throwable) {
            onDisable()
            throw error
        }
        context.logger.info("编队插件就绪：" + status())
    }

    override fun onDisable() {
        active = false
        bootstrap.disable()
        registrations.asReversed().forEach { it.close() }
        registrations.clear()
        requested = null
        inFlight = null
        latest = null
        lobby = null
        assignments = emptyMap()
        rememberedJoins = emptyMap()
    }

    private fun request(context: PluginContext, call: CommandCall, persistent: Boolean): CommandResponse {
        val text = call.argument("布局")?.trim().orEmpty()
        if (persistent && (text.isEmpty() || text.equals("status", true))) return CommandResponse(ReplyStatus.SUCCESS, status())
        val disable = persistent && text.equals("off", true)
        val parsed = if (disable) null else (TeamLayouts.parse(text)
            ?: return rejected("布局无效：使用 2t、3t、ffa、spectators 或 2v2v2v2。"))
        val snapshot = latest?.takeIf { it.scope.phase == RoomPhase.LOBBY }
            ?: return rejected("尚无可信大厅快照，不能提交编队。")
        if (!active || requested != null || inFlight != null) return rejected("已有编队操作待确认，请先用 fixedteams 查看状态。")
        if (uncertain == snapshot.scope || bootstrapWanted() && bootstrap.uncertain(snapshot.scope))
            return rejected("上次执行结果未知，禁止再次改队；请核验并重建房间。")
        if (bootstrapWanted() && !bootstrap.complete(snapshot.scope))
            return rejected("AI 初始化未完成；不能切换编队绕过保护。" + bootstrapStatus())
        val spec = parsed?.let { TeamLayoutSpec(it.kind, it.sizes, config.includeAi) }
        val next = LayoutRequest(spec, persistent, snapshot.scope, call.actor?.playerId, call.actor?.target)
        if (!context.roomAutomation.requestObservation()) return rejected("宿主当前不能调度编队操作。")
        requested = next
        applied = false
        ready = false
        return CommandResponse(ReplyStatus.ACCEPTED, if (disable)
            "已请求停止自动编队；保留现有队伍与锁，等待宿主确认。" else
            "已请求" + (if (persistent) "设置持续模式：" else "一次性重排：") + label(parsed) + "；尚未执行，可用 fixedteams 查看结果。")
    }

    private fun observe(context: PluginContext, snapshot: AutomationSnapshot) {
        if (!active) return
        val previousScope = latest?.scope
        latest = snapshot
        bootstrap.observeScope(snapshot.scope)
        if (previousScope != snapshot.scope) {
            applied = false
            ready = false
            failedRevision = null
            assignments = emptyMap()
            rememberedJoins = emptyMap()
            lobby = null
            inFlight?.let { report(context, it.scope, "编队上下文已变化，旧操作不在新阶段重放。", it.request?.target) }
            inFlight = null
        }
        val receipts = context.roomAutomation.drainExecutions()
        if (receipts.droppedThroughSequence != null || receipts.results.any {
                it.scope == snapshot.scope && it.state == AutomationExecutionState.UNKNOWN
            }) {
            uncertain = snapshot.scope
            applied = false
            ready = false
            detail = "执行结果未知或回执有缺口；需人工核验，不自动重试"
            if (bootstrapWanted()) bootstrap.fail(snapshot.scope, requireNotNull(config.bootstrapAiSlot),
                "RECEIPT_GAP：" + detail, unknown = true)
        }
        if (snapshot.scope.phase != RoomPhase.LOBBY) {
            requested = null
            return
        }
        if (uncertain == snapshot.scope) {
            requested = null
            report(context, snapshot.scope, detail)
            return
        }
        val result = context.roomAutomation.lobbyAutomation.snapshot(snapshot)
        val state = when (result) {
            is LobbyStateResult.Available -> result.state
            is LobbyStateResult.Rejected -> {
                applied = false; ready = false
                detail = "大厅事实不可用：" + result.reason
                return
            }
        }
        lobby = state
        if (bootstrapWanted() && !bootstrap.observe(context, snapshot, state, requireNotNull(config.bootstrapAiSlot), bootstrapAuthorityProblem)) {
            requested = null
            applied = false; ready = false
            detail = bootstrap.reason(snapshot.scope)
            report(context, snapshot.scope, bootstrapStatus())
            return
        }
        remember(state, assignments, rememberedJoins)
        val pending = inFlight
        if (pending != null) {
            when (val lookup = context.roomAutomation.lobbyAutomation.operation(pending.id)) {
                is LobbyPlanLookup.Rejected -> {
                    uncertain = snapshot.scope
                    inFlight = null
                    failBootstrap(snapshot.scope, "MAPPING_RECEIPT_UNAVAILABLE：" + lookup.reason, unknown = true)
                    detail = "无法查询已受理操作：" + lookup.reason + "；不能推断执行失败或重试"
                    report(context, snapshot.scope, detail, pending.request?.target)
                    return
                }
                is LobbyPlanLookup.Available -> when (lookup.operation.status) {
                    LobbyPlanStatus.PENDING, LobbyPlanStatus.RUNNING -> return
                    LobbyPlanStatus.CONFIRMED -> {
                        inFlight = null
                        // A departure before this readback must not erase the surviving players' confirmed assignments.
                        remember(state, pending.assignments, pending.joins)
                        if (!matches(state, pending.assignments, pending.lock)) {
                            applied = false; ready = false
                            detail = "操作已执行，但当前名册又发生变化；重新核对规则"
                        } else {
                            applied = true
                            val confirmed = pending.request?.spec?.let { TeamLayouts.plan(state, it, previousAssignments = assignments) }
                            ready = (confirmed?.ready ?: pending.ready) && snapshot.syncPending == 0
                            detail = (confirmed?.problems ?: pending.problems).joinToString("；").ifEmpty { "权威回读已确认；不是客户端显示确认" }
                            pending.request?.let { report(context, snapshot.scope,
                                "编队已确认：" + label(it.spec) + if (it.persistent) "（持续规则，新人补位）" else "（仅本次，后续进出不重排）", it.target) }
                        }
                        if (!enabled) return
                    }
                    LobbyPlanStatus.UNKNOWN -> {
                        uncertain = snapshot.scope; inFlight = null; applied = false; ready = false
                        detail = "编队执行结果未知；停止自动重试，请人工核验"
                        failBootstrap(snapshot.scope, "MAPPING_UNKNOWN：" + detail, unknown = true)
                        report(context, snapshot.scope, detail, pending.request?.target)
                        return
                    }
                    LobbyPlanStatus.REJECTED, LobbyPlanStatus.PARTIAL, LobbyPlanStatus.CANCELLED -> {
                        inFlight = null; applied = false; ready = false
                        failedRevision = snapshot.scope to state.revision
                        val codes = lookup.operation.changes.filter { it.status != LobbyChangeStatus.CONFIRMED }
                            .joinToString { it.index.toString() + ":" + it.code }
                        detail = "编队未完整完成：" + lookup.operation.status + "；" + codes
                        failBootstrap(snapshot.scope, "MAPPING_FAILED：" + detail)
                        report(context, snapshot.scope, detail, pending.request?.target)
                        return
                    }
                }
            }
        }
        val command = requested
        if (command != null) {
            requested = null
            if (command.scope != snapshot.scope || command.actorId != null &&
                (command.actorId != snapshot.controller || snapshot.players.none { it.id == command.actorId && it.connected && it.remoteHuman })) {
                detail = "编队命令已过期：房间阶段、房主或连接已变化"
                report(context, snapshot.scope, detail, command.target)
                // This fact notification is also the old rule's only wakeup. Do not consume it.
            } else if (command.spec == null) {
                enabled = false; mode = null; assignments = emptyMap(); rememberedJoins = emptyMap(); failedRevision = null
                applied = true; ready = true; detail = "自动编队已关闭；保留当前队伍与锁"
                report(context, snapshot.scope, detail, command.target)
                return
            } else {
                val decision = TeamLayouts.plan(state, command.spec, if (command.persistent) null else Random.nextLong())
                if (decision.blocked) {
                    detail = decision.problems.joinToString("；")
                    report(context, snapshot.scope, "无法编队：" + detail, command.target)
                } else if (applyDecision(context, snapshot, state, decision, command)) return
                // Rejected new layouts leave the old mode active and reconcile it in this same boundary.
            }
        }
        if (!enabled || failedRevision == (snapshot.scope to state.revision)) return
        val decision = mode?.let { TeamLayouts.plan(state, it, previousAssignments = assignments) } ?: slotPlan(state)
        if (decision.blocked) {
            applied = false; ready = false
            detail = decision.problems.joinToString("；")
            failBootstrap(snapshot.scope, "MAPPING_BLOCKED：" + detail)
            return
        }
        val handled = applyDecision(context, snapshot, state, decision, null)
        if (bootstrapWanted()) {
            if (!handled) failBootstrap(snapshot.scope, "MAPPING_REJECTED：" + detail)
            bootstrap.confirmMapping(snapshot.scope, state, config, applied && inFlight == null)
            if (bootstrap.complete(snapshot.scope) && !bootstrap.hasTargetAi(state, requireNotNull(config.bootstrapAiSlot))) {
                ready = false
                detail += "；BOOTSTRAP_AI_MISSING：固定 AI 槽位缺少参战 AI；开局被阻止，本 host 不会自动补 AI"
            }
        }
    }

    private fun applyDecision(context: PluginContext, snapshot: AutomationSnapshot, state: LobbyState,
                              decision: TeamLayoutDecision, command: LayoutRequest?): Boolean {
        val maintain = command?.persistent ?: enabled
        val lock = if (maintain && config.lockTeams && decision.assignments.isNotEmpty()) true else null
        val changes = decision.plan?.changes.orEmpty().toMutableList()
        if (lock == true && state.settings.teamsLocked != true) {
            if (LobbyOperation.SET_TEAMS_LOCKED !in state.supportedOperations || state.settings.teamsLocked == null) {
                detail = "当前后端无法确认或设置队伍锁"
                applied = false; ready = false
                command?.let { report(context, snapshot.scope, detail, it.target) }
                return false
            }
            changes += LobbyChange.SettingsPatch(teamsLocked = true)
        }
        if (changes.size > LobbyPlan.MAX_CHANGES) {
            detail = "编队需要 " + changes.size + " 步，超过单计划上限 " + LobbyPlan.MAX_CHANGES
            applied = false; ready = false
            command?.let { report(context, snapshot.scope, detail, it.target) }
            return false
        }
        ready = decision.ready && snapshot.syncPending == 0
        detail = decision.problems.joinToString("；").ifEmpty { "编队规则已满足" }
        if (snapshot.syncPending > 0) detail += "；仍有 " + snapshot.syncPending + " 人同步模组"
        if (changes.isEmpty()) {
            command?.let { enabled = it.persistent; mode = if (it.persistent) it.spec else null; failedRevision = null }
            remember(state, decision.assignments, state.members.associate { it.id to it.joinSequence })
            applied = matches(state, assignments, lock)
            command?.let { report(context, snapshot.scope, "无需改动：" + label(it.spec) + "；" + detail, it.target) }
            return true
        }
        val plan = LobbyPlan(state.revision, changes)
        when (val submission = context.roomAutomation.lobbyAutomation.submit(snapshot, "teams-" + ++operationSequence, plan)) {
            is LobbyPlanSubmission.Accepted -> {
                command?.let { enabled = it.persistent; mode = if (it.persistent) it.spec else null; failedRevision = null }
                inFlight = PendingPlan(submission.id, snapshot.scope, decision.assignments, lock, command, decision.ready, decision.problems,
                    state.members.associate { it.id to it.joinSequence })
                applied = false; ready = false
                detail = "已入队，等待执行结果和真实名册确认"
                return true
            }
            is LobbyPlanSubmission.Rejected -> {
                applied = false; ready = false
                if (command == null) failedRevision = snapshot.scope to state.revision
                detail = if (submission.reason == LobbyPlanCode.NOT_ALLOWED)
                    "没有编队写权限；请配置 room.spec.writers.teams=tserver-fixed-teams，且不能与其他写者竞争" else
                    "编队未受理：" + submission.reason + (submission.changeIndex?.let { "，步骤=" + it } ?: "")
                report(context, snapshot.scope, detail, command?.target)
                return false
            }
        }
    }

    /** Existing slot mappings are retained as a declarative rule, using the same coordinated plan path. */
    private fun slotPlan(state: LobbyState): TeamLayoutDecision {
        val targets = state.members.filter { it.connected && it.spectator == false &&
            (it.remoteHuman || it.ai == true) && config.assignmentFor(it.slot) != null }
        val wanted = targets.associate { it.id to requireNotNull(config.assignmentFor(it.slot)) }
        if (targets.isEmpty()) return TeamLayoutDecision(null, wanted, true, emptyList())
        val changes = mutableListOf<LobbyChange>()
        if (state.settings.fixedTeams == null) return TeamLayoutDecision(null, wanted, false, listOf("原生固定队伍状态未知"), true)
        if (state.settings.fixedTeams == true) {
            if (LobbyOperation.SET_FIXED_TEAMS !in state.supportedOperations)
                return TeamLayoutDecision(null, wanted, false, listOf("无法关闭原生按奇偶分队"), true)
            changes += LobbyChange.SettingsPatch(fixedTeams = false)
        }
        for (member in targets) if (member.team != wanted.getValue(member.id)) {
            if (LobbyOperation.SET_TEAM !in state.supportedOperations)
                return TeamLayoutDecision(null, wanted, false, listOf("当前后端不支持改队"), true)
            changes += LobbyChange.SetTeam(member.ref, wanted.getValue(member.id))
        }
        if (changes.size > LobbyPlan.MAX_CHANGES)
            return TeamLayoutDecision(null, wanted, false, listOf("槽位编排超过单计划步骤上限"), true)
        return TeamLayoutDecision(changes.takeIf { it.isNotEmpty() }?.let { LobbyPlan(state.revision, it) }, wanted, true, emptyList())
    }

    /** Keep incarnation-bound memories; an ID reused by a later connection never inherits authority. */
    private fun remember(state: LobbyState, expected: Map<String, Int>, joins: Map<String, Long>) {
        val live = state.members.filter { it.connected && it.joinSequence == joins[it.id] }.associateBy { it.id }
        assignments = expected.filterKeys { it in live }
        rememberedJoins = assignments.keys.associateWith { live.getValue(it).joinSequence }
    }

    private fun matches(state: LobbyState, expected: Map<String, Int>, lock: Boolean?): Boolean =
        (lock == null || state.settings.teamsLocked == lock) && expected.all { (id, team) ->
            state.members.firstOrNull { it.id == id && it.connected }?.let { member ->
                if (team == -3) member.spectator == true else member.spectator == false && member.team == team
            } == true
        }

    private fun gate(view: RoomViewSnapshot): GateDecision {
        if (bootstrapWanted()) {
            if (bootstrapAuthorityProblem != null) return GateDecision.Deny(GateReason.POLICY)
            if (bootstrap.uncertain(view.scope)) return GateDecision.Deny(GateReason.UNKNOWN)
            if (!bootstrap.complete(view.scope)) return GateDecision.Deny(GateReason.NOT_READY)
            val occupant = view.connections.singleOrNull { it.slot == config.bootstrapAiSlot }
                ?: return GateDecision.Deny(GateReason.NOT_READY)
            if (occupant.ai == null || occupant.spectator == null) return GateDecision.Deny(GateReason.FACTS_UNAVAILABLE)
            if (occupant.remoteHuman || occupant.ai != true || occupant.spectator != false)
                return GateDecision.Deny(GateReason.NOT_READY)
        }
        if (uncertain == view.scope) return GateDecision.Deny(GateReason.UNKNOWN)
        if (requested != null || inFlight != null) return GateDecision.Deny(GateReason.NOT_READY)
        if (!enabled) return GateDecision.Allow
        val spec = mode
        if (spec == null) {
            val targets = view.connections.filter { (it.remoteHuman || it.ai == true) && it.spectator == false && config.assignmentFor(it.slot) != null }
            if (targets.isEmpty()) return GateDecision.Allow
            return if ((!config.lockTeams || view.teamsLocked == true) &&
                targets.all { it.team == config.assignmentFor(it.slot) }) GateDecision.Allow else GateDecision.Deny(GateReason.NOT_READY)
        }
        val candidates = view.connections.filter { it.spectator != true && !(!it.remoteHuman && it.ai == false) }
        if (candidates.any { it.spectator == null || it.ai == null || it.remoteHuman && it.ai == true }) return GateDecision.Deny(GateReason.FACTS_UNAVAILABLE)
        if (!spec.includeAi && candidates.any { it.spectator == false && it.ai == true }) return GateDecision.Deny(GateReason.NOT_READY)
        val players = candidates.filter { it.spectator == false && (spec.includeAi || it.ai == false) }
        if (config.lockTeams && players.isNotEmpty() && view.teamsLocked != true) return GateDecision.Deny(GateReason.NOT_READY)
        val counts = players.groupingBy { it.team }.eachCount()
        val valid = when (spec.kind) {
            TeamLayoutKind.GROUPS -> players.size == spec.sizes.sum() &&
                counts.keys.all { it != null && it in spec.sizes.indices } &&
                spec.sizes.indices.all { counts[it] == spec.sizes[it] }
            TeamLayoutKind.FREE_FOR_ALL -> players.size >= 2 && players.all { it.team != null && it.team in 0..99 } && counts.size == players.size
            TeamLayoutKind.TWO_SIDES, TeamLayoutKind.THREE_SIDES -> players.size >= 2 && counts.size >= 2 &&
                counts.keys.all { it != null && it in 0 until (if (spec.kind == TeamLayoutKind.TWO_SIDES) 2 else 3) }
            TeamLayoutKind.ALL_SPECTATORS -> false
        }
        return if (valid) GateDecision.Allow else GateDecision.Deny(GateReason.NOT_READY)
    }

    private fun gateProblem(view: RoomViewSnapshot): String {
        if (bootstrapWanted()) {
            bootstrapAuthorityProblem?.let { return "AI 初始化权限不可用：$it" }
            if (bootstrap.uncertain(view.scope)) return "AI 初始化结果不确定：${bootstrap.reason(view.scope)}"
            if (!bootstrap.complete(view.scope)) return "AI 初始化尚未完成：${bootstrap.reason(view.scope)}"
            val occupant = view.connections.singleOrNull { it.slot == config.bootstrapAiSlot }
                ?: return "固定 AI 槽位 ${config.bootstrapAiSlot} 为空或成员不唯一"
            if (occupant.ai == null || occupant.spectator == null) return "无法确认固定 AI 是否参赛"
            if (occupant.remoteHuman || occupant.ai != true || occupant.spectator != false) return "固定 AI 槽位被其他成员占用或处于观战"
        }
        if (uncertain == view.scope) return "编队操作结果不确定，需管理员核查"
        if (requested != null || inFlight != null) return "编队操作尚未完成：$detail"
        if (config.lockTeams && view.teamsLocked != true) return "房间尚未确认锁队"
        if (mode == null) {
            val mismatches = view.connections.filter { (it.remoteHuman || it.ai == true) && it.spectator == false && config.assignmentFor(it.slot) != null && it.team != config.assignmentFor(it.slot) }
            if (mismatches.isNotEmpty()) return "槽位队伍映射尚未生效：" + mismatches.joinToString("、") { "槽位${it.slot + 1} 当前=${it.team} 预期=${config.assignmentFor(it.slot)}" }
        }
        return "编队条件不满足：$detail；${bootstrapStatus()}"
    }

    private fun report(context: PluginContext, scope: MessageScope, text: String, target: MessageTarget? = null) {
        if (target == null && lastNotice == (scope to text)) return
        lastNotice = scope to text
        context.logger.info(text)
        if (context.supports(HostCapability.MESSAGES)) {
            val message = RoomMessage(text, scope, MessageColor.YELLOW)
            if (target == null) context.messages.toRoom(message) else context.messages.toPlayer(target, message)
        }
    }

    private fun status(): String = "固定分队：" + (if (enabled) "启用" else "关闭") +
        "；模式=" + (if (mode != null) label(mode) else "槽位映射") + "；锁队=" + config.lockTeams +
        "；规则=" + config.assignments.size + "；已应用=" + applied + "；满足开局编队条件=" + ready +
        "；执行待人工核验=" + (latest?.scope?.let { uncertain == it || bootstrapWanted() && bootstrap.uncertain(it) } == true) +
        "；" + bootstrapStatus() + "；" + detail +
        "。严格开局须选择 room.spec.policies.start_gates=tserver-fixed-teams:fixed-teams。"

    private fun bootstrapWanted() = config.enabled && enabled && mode == null && config.bootstrapAiSlot != null

    private fun bootstrapStatus(): String = "AI初始化=" + (if (bootstrapWanted())
        if (bootstrapAuthorityProblem != null) "BLOCKED" else bootstrap.status(latest?.scope) else "DISABLED") +
        "；bootstrapAiSlot=" + (config.bootstrapAiSlot?.toString() ?: "未配置") +
        "；AI初始化原因=" + (if (bootstrapWanted()) bootstrapAuthorityProblem ?: bootstrap.reason(latest?.scope) else "未启用一次性 AI 初始化")

    private fun failBootstrap(scope: MessageScope, reason: String, unknown: Boolean = false) {
        if (bootstrapWanted() && bootstrap.verifying(scope))
            bootstrap.fail(scope, requireNotNull(config.bootstrapAiSlot), reason, unknown)
    }

    private fun registerGates(context: PluginContext) {
        val errors = mutableListOf<String>()
        // Registration is not selection. Missing bootstrap authority must not break non-bootstrap team modes.
        if (context.supports(HostCapability.POLICIES)) {
            try {
                registrations += context.policies.registerStartGate("fixed-teams") { facts ->
                    val decision = gate(facts.view)
                    if (decision is GateDecision.Deny) {
                        val text = "固定分队开局检查未通过：${gateProblem(facts.view)}"
                        context.logger.warning(text)
                        val controllerId = facts.view.connections.singleOrNull { it.controller && it.remoteHuman }?.playerId
                        val current = (context.roomView.snapshot() as? tserver.api.room.RoomViewResult.Available)?.snapshot
                        val controller = current?.takeIf { it.scope == facts.scope }?.connections
                            ?.singleOrNull { it.controller && it.remoteHuman && it.playerId == controllerId }?.target
                        if (controller != null && context.supports(HostCapability.MESSAGES)) {
                            try { context.messages.toPlayer(controller, RoomMessage(text, facts.scope, MessageColor.YELLOW)) }
                            catch (error: Exception) { context.logger.warning("开局原因消息发送失败：${error.javaClass.simpleName}") }
                        }
                    }
                    decision
                }
                startGateRegistered = true
            } catch (error: UnsupportedOperationException) {
                errors += "START_GATE_UNAVAILABLE：${error.javaClass.simpleName}"
            } catch (error: IllegalStateException) {
                errors += "START_GATE_NOT_AUTHORIZED：${error.javaClass.simpleName}"
            }
        } else errors += "START_GATE_UNAVAILABLE：缺少 HostCapability.POLICIES"
        if (context.supports(HostCapability.CONNECTION_ADMISSION) && context.connectionAdmission.supported) {
            try {
                registrations += context.connectionAdmission.register("bootstrap-ai") { facts, completion ->
                    val decision = when {
                        !bootstrapWanted() -> ConnectionAdmissionDecision.Allow
                        !active || !connectionGateRegistered || bootstrapAuthorityProblem != null ->
                            ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.PROVIDER_UNAVAILABLE)
                        facts.sampleQuality != tserver.room.RoomSampleQuality.FRESH ->
                            ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.FACTS_UNAVAILABLE)
                        !bootstrap.complete(facts.scope) ->
                            ConnectionAdmissionDecision.Deny(ConnectionAdmissionReason.NOT_READY)
                        else -> ConnectionAdmissionDecision.Allow
                    }
                    // AI ledger occupancy never visits this applicant-only path. Do not close the room ledger.
                    completion.complete(decision)
                }
                connectionGateRegistered = true
            } catch (error: UnsupportedOperationException) {
                errors += "CONNECTION_ADMISSION_UNAVAILABLE：${error.javaClass.simpleName}"
            } catch (error: IllegalStateException) {
                errors += "CONNECTION_ADMISSION_NOT_AUTHORIZED：${error.javaClass.simpleName}"
            }
        } else errors += "CONNECTION_ADMISSION_UNAVAILABLE：缺少已授权的 deferred-registration 申请者接口"
        if (config.bootstrapAiSlot != null && (!startGateRegistered || !connectionGateRegistered)) {
            bootstrapAuthorityProblem = errors.joinToString("；") +
                "；需要 policies.start_gates=tserver-fixed-teams:fixed-teams、policies.connection_admission=tserver-fixed-teams:bootstrap-ai" +
                " 及对应 policy_domains 授权；禁止用房间级 admission_gates 代替"
            context.logger.warning(requireNotNull(bootstrapAuthorityProblem))
        }
    }

    private fun label(spec: TeamLayoutSpec?): String = when (spec?.kind) {
        TeamLayoutKind.TWO_SIDES -> "两队"
        TeamLayoutKind.THREE_SIDES -> "三队"
        TeamLayoutKind.FREE_FOR_ALL -> "自由混战"
        TeamLayoutKind.ALL_SPECTATORS -> "全员观战"
        TeamLayoutKind.GROUPS -> spec.sizes.joinToString("v")
        null -> "关闭"
    }

    private fun rejected(text: String) = CommandResponse(ReplyStatus.REJECTED, text)
}
