package tserver.plugins.fixedteams

import tserver.api.*

/** Host-thread state only. A match/phase transition is never a new permission to add an AI. */
internal class FixedSlotAiBootstrap {
    enum class Status { WAITING, ADD_PENDING, MOVE_PENDING, VERIFYING, COMPLETE, BLOCKED, UNKNOWN }
    private data class Host(val sessionId: String, val instanceId: String)
    private data class Pending(val id: LobbyOperationId, val scope: MessageScope, val revision: Long,
                               val changes: Int, val affectedIndex: Int)
    private class Attempt(val scope: MessageScope, val slot: Int) {
        var status = Status.WAITING
        var reason = "等待首次权威大厅观察后的单次让步"
        var pending: Pending? = null
        var ai: LobbyMemberRef? = null
        var beforeAdd = emptyList<LobbyMemberRef>()
        var preconditionRetries = 0
    }

    // Do not evict a consumed host and accidentally give it another add. Fail closed at the bound.
    private val attempts = linkedMapOf<Host, Attempt>()
    private var observedScope: MessageScope? = null
    private fun host(scope: MessageScope) = Host(scope.sessionId, scope.instanceId)
    private fun attempt(scope: MessageScope) = attempts[host(scope)]

    fun observeScope(scope: MessageScope) {
        val previous = observedScope
        if (previous != null && previous != scope) attempt(previous)?.let { old ->
            when (old.status) {
                Status.WAITING -> stop(old, "INITIAL_SCOPE_EXPIRED：初始化观察作用域已过期；本房间不重试", false)
                Status.ADD_PENDING, Status.MOVE_PENDING, Status.VERIFYING ->
                    stop(old, "SCOPE_EXPIRED：初始化作用域已过期；可能已有副作用，本房间不重放", true)
                else -> Unit
            }
        }
        observedScope = scope
    }

    fun disable() {
        observedScope?.let(::attempt)?.let { current ->
            if (current.status in setOf(Status.ADD_PENDING, Status.MOVE_PENDING, Status.VERIFYING))
                stop(current, "OWNER_DISABLED：初始化未确认时插件已停用；本房间不重试", true)
            else if (current.status == Status.WAITING)
                stop(current, "OWNER_DISABLED：初始化被停用；本房间不重试", false)
        }
    }

    fun status(scope: MessageScope?): String = scope?.let(::attempt)?.status?.name ?: "WAITING"
    fun reason(scope: MessageScope?): String = scope?.let(::attempt)?.reason
        ?: "等待可信大厅观察；不会在 onEnable 添加 AI"
    fun complete(scope: MessageScope): Boolean = attempt(scope)?.status == Status.COMPLETE
    fun uncertain(scope: MessageScope): Boolean = attempt(scope)?.status == Status.UNKNOWN
    fun verifying(scope: MessageScope): Boolean = attempt(scope)?.status == Status.VERIFYING

    fun fail(scope: MessageScope, slot: Int, reason: String, unknown: Boolean = false) {
        val current = attempt(scope) ?: create(scope, slot) ?: return
        if (current.status != Status.COMPLETE && current.status !in setOf(Status.BLOCKED, Status.UNKNOWN))
            stop(current, reason, unknown)
    }

    /** True permits the existing slot-mapping/lock plan. Never writes outside the borrowed callback. */
    fun observe(context: PluginContext, snapshot: AutomationSnapshot, state: LobbyState, slot: Int,
                authorityProblem: String?): Boolean {
        val existing = attempt(snapshot.scope)
        val current = existing ?: create(snapshot.scope, slot) ?: return false
        if (current.slot != slot) {
            stop(current, "CONFIG_CHANGED：同一房间的 bootstrapAiSlot 已变化；必须重建新房间", false)
            return false
        }
        if (current.status in setOf(Status.BLOCKED, Status.UNKNOWN)) return false
        if (authorityProblem != null) {
            stop(current, authorityProblem, false)
            return false
        }
        if (current.status == Status.COMPLETE) return true
        if (state.scope != snapshot.scope) {
            stop(current, "STALE_FACTS：大厅事实与观察作用域不一致；不提交或重放初始化", true)
            return false
        }
        if (current.status == Status.ADD_PENDING || current.status == Status.MOVE_PENDING)
            return consume(context, snapshot, state, current)
        if (current.status == Status.VERIFYING) return validateAtTarget(state, current)

        val capacity = state.settings.capacity
        if (capacity == null || slot !in 0 until capacity) {
            stop(current, "INVALID_CAPACITY：bootstrapAiSlot=$slot 不在已确认普通槽位容量 $capacity 内", false)
            return false
        }
        val occupant = state.members.singleOrNull { it.slot == slot }
        if (occupant != null) {
            if (!isAi(occupant)) {
                stop(current, occupantProblem(occupant), false)
                return false
            }
            current.ai = occupant.ref
            current.status = Status.VERIFYING
            current.reason = "目标已有 AI；不生成，等待原槽位映射与锁队的权威回读"
            return true
        }
        if (!state.supportedOperations.containsAll(listOf(LobbyOperation.ADD_AI, LobbyOperation.MOVE_PLAYER,
                LobbyOperation.SET_TEAMS_LOCKED)) || state.settings.teamsLocked == null) {
            stop(current, "UNSUPPORTED：需要 ADD_AI、MOVE_PLAYER、SET_TEAMS_LOCKED 及已确认队伍锁", false)
            return false
        }
        if (existing == null) {
            // Main/Worker publish ledger admission after this boundary. One explicit yield, not a timer/retry loop.
            if (!context.roomAutomation.requestObservation()) {
                stop(current, "OBSERVATION_UNAVAILABLE：宿主不能安排初始化的单次后续观察", false)
            } else {
                current.reason = "单次观察让步已请求；等待本轮 ledger 准入发布，下一合法观察才尝试 AddAi"
            }
            return false
        }
        current.beforeAdd = state.members.map { it.ref }
        // This no-op patch checks the teams writer in the SAME preflight as the members writer.
        // Missing move authority must not leave behind an AI created with members authority alone.
        val plan = LobbyPlan(state.revision, listOf(
            LobbyChange.SettingsPatch(teamsLocked = state.settings.teamsLocked), LobbyChange.AddAi))
        submit(context, snapshot, state, current, plan, Status.ADD_PENDING, affectedIndex = 1)
        return false
    }

    private fun consume(context: PluginContext, snapshot: AutomationSnapshot, state: LobbyState, current: Attempt): Boolean {
        val pending = requireNotNull(current.pending)
        if (pending.scope != snapshot.scope) {
            stop(current, "SCOPE_EXPIRED：初始化计划已过期；本房间不重放", true)
            return false
        }
        val lookup = context.roomAutomation.lobbyAutomation.operation(pending.id)
        val result = when (lookup) {
            is LobbyPlanLookup.Rejected -> {
                stop(current, "RECEIPT_UNAVAILABLE：${lookup.reason}；不能把查询失败视为添加失败或再次添加", true)
                return false
            }
            is LobbyPlanLookup.Available -> lookup.operation
        }
        if (result.id != pending.id || result.scope != pending.scope || result.expectedRevision != pending.revision) {
            stop(current, "RECEIPT_MISMATCH：操作 ID、作用域或版本不匹配；本房间不重试", true)
            return false
        }
        // Only a complete rejection before ANY step ran is safe to replan. A default-map
        // writer may invalidate the first AddAi plan in the same observation boundary.
        val untouchedAdd = current.status == Status.ADD_PENDING && result.status == LobbyPlanStatus.REJECTED &&
            result.changes.size == pending.changes &&
            result.changes.map { it.index }.toSet() == (0 until pending.changes).toSet() &&
            result.changes.all { it.status == LobbyChangeStatus.REJECTED &&
                it.code == "PLAN_PRECONDITION_CHANGED" && it.affectedMembers.isEmpty() }
        if (untouchedAdd && current.preconditionRetries < 3) {
            current.preconditionRetries++
            current.pending = null
            current.status = Status.WAITING
            current.reason = "PRECONDITION_REPLAN：全部步骤确认未执行，等待新观察重新规划（${current.preconditionRetries}/3）"
            if (!context.roomAutomation.requestObservation())
                stop(current, "OBSERVATION_UNAVAILABLE：无法重新观察大厅", false)
            return false
        }
        when (result.status) {
            LobbyPlanStatus.PENDING, LobbyPlanStatus.RUNNING -> return false
            LobbyPlanStatus.UNKNOWN -> {
                stop(current, "EXECUTION_UNKNOWN：${codes(result)}；可能已执行，本房间不重试", true)
                return false
            }
            LobbyPlanStatus.REJECTED, LobbyPlanStatus.PARTIAL, LobbyPlanStatus.CANCELLED -> {
                stop(current, "EXECUTION_${result.status}：${codes(result)}；本房间不自动重试", false)
                return false
            }
            LobbyPlanStatus.CONFIRMED -> Unit
        }
        if (result.changes.size != pending.changes || result.changes.map { it.index }.toSet() != (0 until pending.changes).toSet() ||
            result.changes.any { it.status != LobbyChangeStatus.CONFIRMED }) {
            stop(current, "RECEIPT_INCOMPLETE：CONFIRMED 缺少完整步骤回执；本房间不重试", true)
            return false
        }
        val affected = result.changes.single { it.index == pending.affectedIndex }.affectedMembers.singleOrNull()
        if (affected == null) {
            stop(current, "AFFECTED_AI_UNAVAILABLE：回执未提供唯一 affectedMembers 化身；绝不按槽位猜测新 AI", true)
            return false
        }
        val member = state.members.singleOrNull { it.ref == affected }
        if (member == null || !isAi(member)) {
            stop(current, "STALE_AI：回执 AI 化身已离开、移动或被替换；不移动真人、不再次添加", false)
            return false
        }
        val adding = current.status == Status.ADD_PENDING
        if (adding && current.beforeAdd.any { it.id == affected.id }) {
            stop(current, "AFFECTED_AI_NOT_NEW：AddAi 回执指向原名册成员；不移动任何成员", true)
            return false
        }
        if (!adding) {
            val original = requireNotNull(current.ai)
            if (affected.id != original.id || affected.joinSequence != original.joinSequence || affected.slot != current.slot) {
                stop(current, "STALE_AI：Move 回执不是原 AI 的目标槽位化身；不重放", true)
                return false
            }
        }
        current.pending = null
        current.ai = affected
        if (member.slot == current.slot) {
            current.status = Status.VERIFYING
            current.reason = "AI 目标槽位已真实回读；等待原槽位映射与锁队确认"
            return true
        }
        val occupant = state.members.singleOrNull { it.slot == current.slot }
        if (occupant != null) {
            stop(current, "TARGET_OCCUPIED_AFTER_ADD：${occupantProblem(occupant)}；不交换、不踢人、不重添 AI", false)
            return false
        }
        val plan = LobbyPlan(state.revision, listOf(LobbyChange.Move(affected, slot = current.slot)))
        submit(context, snapshot, state, current, plan, Status.MOVE_PENDING, affectedIndex = 0)
        return false
    }

    private fun submit(context: PluginContext, snapshot: AutomationSnapshot, state: LobbyState, current: Attempt,
                       plan: LobbyPlan, phase: Status, affectedIndex: Int) {
        // Consume the intent BEFORE calling the public writer. A thrown call is also not a safe retry.
        current.status = phase
        current.reason = "${phase.name}：正在提交；受理不代表真实执行完成"
        val submission = try {
            context.roomAutomation.lobbyAutomation.submit(snapshot,
                if (phase == Status.ADD_PENDING) "bootstrap-ai-add-${current.preconditionRetries}" else "bootstrap-ai-move", plan)
        } catch (error: Exception) {
            stop(current, "SUBMISSION_UNKNOWN：提交调用异常 ${error.javaClass.simpleName}；不能重试", true)
            return
        }
        when (submission) {
            is LobbyPlanSubmission.Accepted -> {
                current.pending = Pending(submission.id, snapshot.scope, state.revision, plan.changes.size, affectedIndex)
                current.reason = "${phase.name}：已受理，等待 CONFIRMED 与权威回读；不会重复提交"
            }
            is LobbyPlanSubmission.Rejected -> {
                val reason = if (submission.reason == LobbyPlanCode.NOT_ALLOWED)
                    "NOT_ALLOWED：需要 room.spec.writers.members=tserver-fixed-teams 与 room.spec.writers.teams=tserver-fixed-teams" else
                    "SUBMISSION_${submission.reason}：步骤=${submission.changeIndex}"
                stop(current, "$reason；本房间不自动重试", submission.reason == LobbyPlanCode.SCOPE_UNCERTAIN)
            }
        }
    }

    /** Called only after the existing mapping plan has confirmed and the current lobby is reread. */
    fun confirmMapping(scope: MessageScope, state: LobbyState, config: FixedTeamsConfiguration, applied: Boolean) {
        val current = attempt(scope) ?: return
        if (current.status != Status.VERIFYING || !validateAtTarget(state, current) || !applied) return
        val targets = state.members.filter { it.connected && it.spectator == false &&
            (it.remoteHuman || it.ai == true) && config.assignmentFor(it.slot) != null }
        if (state.settings.fixedTeams != false || config.lockTeams && state.settings.teamsLocked != true ||
            targets.any { it.team != config.assignmentFor(it.slot) }) return
        current.status = Status.COMPLETE
        current.reason = "AI 槽位、slot.* 队伍映射及锁队均已权威回读；本 host 初始化已消费，移除 AI 不会重生"
    }

    fun hasTargetAi(state: LobbyState, slot: Int): Boolean = state.members.singleOrNull { it.slot == slot }?.let(::isAi) == true

    private fun validateAtTarget(state: LobbyState, current: Attempt): Boolean {
        val target = state.members.singleOrNull { it.slot == current.slot }
        if (target?.ref != current.ai || target == null || !isAi(target)) {
            stop(current, "STALE_AI：初始化 AI 未保持原化身及目标槽位；不替换、不重生", false)
            return false
        }
        return true
    }

    private fun isAi(member: LobbyMemberState) = member.connected && !member.remoteHuman && member.ai == true && member.spectator == false
    private fun occupantProblem(member: LobbyMemberState) = if (member.remoteHuman)
        "TARGET_HUMAN：目标槽位已有真人；不得覆盖、踢人或自动交换" else
        "TARGET_NOT_CONFIRMED_AI：目标已有非参战 AI 或未知成员；不得覆盖或自动交换"
    private fun codes(result: LobbyPlanResult) = result.changes.joinToString { "${it.index}:${it.code}" }
    private fun stop(current: Attempt, reason: String, unknown: Boolean) {
        current.status = if (unknown) Status.UNKNOWN else Status.BLOCKED
        current.reason = reason
        current.pending = null
    }
    private fun create(scope: MessageScope, slot: Int): Attempt? {
        if (attempts.size >= MAX_HOSTS) return null
        return Attempt(scope, slot).also { attempts[host(scope)] = it }
    }
    companion object { private const val MAX_HOSTS = 1024 }
}
