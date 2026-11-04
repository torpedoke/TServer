package tserver.api

import java.util.Collections
import java.util.Locale
import java.util.Random

/** Teams are zero-based; GROUPS describes exact capacities, not merely a number of sides. */
enum class TeamLayoutKind { TWO_SIDES, THREE_SIDES, FREE_FOR_ALL, ALL_SPECTATORS, GROUPS }

/** Detached value. In particular, 2v2 is GROUPS([2, 2]), not TWO_SIDES. */
class TeamLayoutSpec(
    val kind: TeamLayoutKind,
    sizes: List<Int> = emptyList(),
    val includeAi: Boolean = true,
) {
    val sizes: List<Int> = Collections.unmodifiableList(ArrayList(sizes))

    init {
        if (kind == TeamLayoutKind.GROUPS) {
            require(this.sizes.size in 2..MAX_LAYOUT_TEAMS) { "自定义编队必须有 2..100 支队伍。" }
            require(this.sizes.all { it > 0 }) { "每支队伍的人数必须为正数。" }
            require(this.sizes.sumOf { it.toLong() } <= LobbyState.MAX_MEMBERS) { "自定义编队总人数不能超过 512。" }
        } else {
            require(this.sizes.isEmpty()) { "只有 GROUPS 可以指定每队人数。" }
        }
    }

    override fun equals(other: Any?): Boolean = other is TeamLayoutSpec &&
        kind == other.kind && sizes == other.sizes && includeAi == other.includeAi

    override fun hashCode(): Int = 31 * (31 * kind.hashCode() + sizes.hashCode()) + includeAi.hashCode()
    override fun toString(): String = "TeamLayoutSpec(kind=$kind, sizes=$sizes, includeAi=$includeAi)"
}

/**
 * Intended assignments, NOT proof that a plan has executed. Includes retained combatants and every
 * member to be moved to spectator (-3); excludes pre-existing spectators and departed members.
 * Callers must confirm both team and spectator status against a fresh, authoritative snapshot.
 *
 * ready only describes the submitted snapshot: it is false whenever a plan still needs execution.
 * blocked distinguishes unsafe/unsupported decisions from a satisfied layout, or a safe layout
 * still waiting for players. A shortage may have a plan without being blocked. Collections detach.
 */
class TeamLayoutDecision(
    val plan: LobbyPlan?,
    assignments: Map<String, Int>,
    val ready: Boolean,
    problems: List<String>,
    val blocked: Boolean = false,
) {
    val assignments: Map<String, Int> = Collections.unmodifiableMap(LinkedHashMap(assignments))
    val problems: List<String> = Collections.unmodifiableList(ArrayList(problems))
}

/**
 * Pure snapshot-to-intent planner; never reads a backend, retains state or starts a match.
 *
 * A non-null seed shuffles people deterministically before assigning teams. Combatant birth slots
 * are deliberately preserved, including in one-shot mode; only spectator moves change positions.
 * This implements the preset team semantics, not the native shuffle's exact order/slot spacing.
 *
 * Without a seed, remembered teams have priority, then valid current teams, then vacancies. GROUPS
 * has hard capacities; FFA retains sparse team numbers. Remembered TWO/THREE_SIDES members are never
 * rebalanced on departure; newcomers fill the less populated sides. On first use, retain current
 * sides up to the balanced size rather than shuffling the roster.
 *
 * All member changes refer to the ORIGINAL state refs. The host must follow actual positions during
 * execution (even spectator allocation can change a slot). Existing spectators are never recalled,
 * including those remembered with -3. Manually returned combatants are eligible again.
 * includeAi=false refuses any still-active ordinary AI; it never silently discounts an opponent.
 * Unobserved ordinary-member AI/spectator flags block rather than being treated as false.
 */
object TeamLayouts {
    fun parse(text: String): TeamLayoutSpec? {
        val normalized = text.trim().lowercase(Locale.ROOT)
        val kind = when (normalized) {
            "2t", "two", "two_sides", "two-sides", "layout_2sides", "两队" -> TeamLayoutKind.TWO_SIDES
            "3t", "three", "three_sides", "three-sides", "layout_3sides", "三队" -> TeamLayoutKind.THREE_SIDES
            "ffa", "free_for_all", "free-for-all", "layout_ffa", "混战", "自由混战" -> TeamLayoutKind.FREE_FOR_ALL
            "spectator", "spectators", "all_spectators", "layout_spectators", "全员观战", "全员观察" -> TeamLayoutKind.ALL_SPECTATORS
            else -> null
        }
        if (kind != null) return TeamLayoutSpec(kind)
        val parts = normalized.split('v', limit = MAX_LAYOUT_TEAMS + 1)
        if (parts.size !in 2..MAX_LAYOUT_TEAMS) return null
        val sizes = ArrayList<Int>(parts.size)
        var total = 0L
        for (part in parts) {
            val number = part.trim()
            if (number.isEmpty() || number.any { it !in '0'..'9' }) return null
            val size = number.toIntOrNull()?.takeIf { it > 0 } ?: return null
            total += size
            if (total > LobbyState.MAX_MEMBERS) return null
            sizes += size
        }
        return TeamLayoutSpec(TeamLayoutKind.GROUPS, sizes)
    }

    fun plan(
        state: LobbyState,
        spec: TeamLayoutSpec,
        shuffleSeed: Long? = null,
        previousAssignments: Map<String, Int> = emptyMap(),
    ): TeamLayoutDecision {
        val problems = prerequisites(state)
        if (problems.isNotEmpty()) return refused(problems)
        val capacity = requireNotNull(state.settings.capacity)
        val participants = ArrayList<LobbyMemberState>()
        val excludedAi = ArrayList<LobbyMemberState>()
        for (member in state.members) {
            if (!member.connected || member.spectator == true) continue
            // A positively identified non-remote, non-AI member is the internal host, not a player.
            if (!member.remoteHuman && member.ai == false) continue
            if (member.ai == null || member.remoteHuman && member.ai == true) {
                problems += "成员 ${member.id} 的参战身份未定义：AI 状态未知或身份相互矛盾，不能将其猜作普通玩家。"
                continue
            }
            if (member.spectator == null) {
                problems += "成员 ${member.id} 的观战状态未知，无法安全编队。"
                continue
            }
            if (member.slot !in 0 until capacity) {
                problems += "参战成员 ${member.id} 的出生槽位 ${member.slot} 超出房间容量 $capacity。"
                continue
            }
            if (member.ai == true && !spec.includeAi) excludedAi += member else participants += member
        }
        if (excludedAi.isNotEmpty()) {
            problems += "当前模式不允许AI参战，请移除AI或转观战（仍有 ${excludedAi.size} 名 AI 参战）。"
        }
        if (spec.kind == TeamLayoutKind.GROUPS) {
            val required = spec.sizes.sum()
            if (required > capacity) problems += "严格编队需要 $required 个参战槽位，房间容量仅为 $capacity。"
        }
        if (spec.kind == TeamLayoutKind.FREE_FOR_ALL && participants.size > MAX_LAYOUT_TEAMS) {
            problems += "自由混战需要每人独立队伍；后端只有 100 个有效队号，当前有 ${participants.size} 名参战者。"
        }
        if (problems.isNotEmpty()) return refused(problems)

        val assignments = if (spec.kind == TeamLayoutKind.ALL_SPECTATORS) {
            participants.associateTo(LinkedHashMap()) { it.id to SPECTATOR_TEAM }
        } else if (shuffleSeed != null) {
            shuffledAssignments(participants, spec, shuffleSeed)
        } else {
            stableAssignments(participants, spec, previousAssignments.toMap())
        }
        val changes = ArrayList<LobbyChange>()
        // SET_FIXED_TEAMS belongs to the teams writer; do not touch the independent teamsLocked rule.
        if (state.settings.fixedTeams == true) changes += LobbyChange.SettingsPatch(fixedTeams = false)
        for (member in participants) {
            val target = assignments.getValue(member.id)
            if (target == SPECTATOR_TEAM) changes += LobbyChange.Move(member.ref)
            else if (member.team != target) changes += LobbyChange.SetTeam(member.ref, target)
        }
        val spectators = assignments.values.count { it == SPECTATOR_TEAM }
        if (spectators > 0 && state.settings.allowSpectators != true) {
            problems += "需要将 $spectators 名参战者移至观战，但房间禁止观战；不会踢人或提交部分编队。"
        }
        val requiredSupport = changes.mapTo(linkedSetOf()) { change ->
            when (change) {
                is LobbyChange.SetTeam -> LobbyOperation.SET_TEAM
                is LobbyChange.Move -> LobbyOperation.MOVE_PLAYER
                is LobbyChange.SettingsPatch -> LobbyOperation.SET_FIXED_TEAMS
                else -> error("Unexpected team layout change")
            }
        }
        for (operation in requiredSupport) {
            if (operation !in state.supportedOperations) {
                problems += "后端不支持编队所需操作 ${operation.name}；不会提交部分编队。"
            }
        }
        if (changes.size > LobbyPlan.MAX_CHANGES) {
            problems += "本次编队需要 ${changes.size} 步，超过单计划 ${LobbyPlan.MAX_CHANGES} 步上限；不能截断或部分执行。"
        }
        if (problems.isNotEmpty()) return refused(problems, assignments)

        val targetTeams = assignments.values.filter { it >= 0 }.toSet()
        val full = spec.kind != TeamLayoutKind.GROUPS || participants.size == spec.sizes.sum()
        when {
            spec.kind == TeamLayoutKind.ALL_SPECTATORS -> problems += "全员观战预设不允许自动开局。"
            spec.kind == TeamLayoutKind.GROUPS && participants.size < spec.sizes.sum() -> {
                val counts = assignments.values.groupingBy { it }.eachCount()
                val vacancies = spec.sizes.indices.filter { (counts[it] ?: 0) < spec.sizes[it] }
                    .joinToString("，") { "第 ${it + 1} 队 ${counts[it] ?: 0}/${spec.sizes[it]} 人" }
                problems += "严格编队尚缺 ${spec.sizes.sum() - participants.size} 名参战者（$vacancies），不能开局。"
            }
            targetTeams.size < 2 -> problems += "至少需要 2 个有效对立阵营才能开局；当前编队只有 ${targetTeams.size} 个。"
        }
        if (changes.isNotEmpty()) problems += "编队尚待执行确认；必须在计划完成后读取新的大厅快照，不能将目标分配当作已完成事实。"
        val observed = participants.all { member ->
            val team = assignments.getValue(member.id)
            member.spectator == false && team >= 0 && member.team == team
        }
        val ready = spec.kind != TeamLayoutKind.ALL_SPECTATORS && changes.isEmpty() &&
            full && targetTeams.size >= 2 && observed
        return TeamLayoutDecision(
            if (changes.isEmpty()) null else LobbyPlan(state.revision, changes),
            assignments, ready, problems,
        )
    }

    private fun shuffledAssignments(
        members: List<LobbyMemberState>, spec: TeamLayoutSpec, seed: Long,
    ): LinkedHashMap<String, Int> {
        val shuffled = ArrayList(members)
        Collections.shuffle(shuffled, Random(seed))
        val limits = limits(spec)
        val counts = IntArray(limits.size)
        val result = LinkedHashMap<String, Int>()
        for (member in shuffled) {
            val team = vacancy(counts, limits)
            result[member.id] = team ?: SPECTATOR_TEAM
            if (team != null) counts[team]++
        }
        return result
    }

    private fun stableAssignments(
        members: List<LobbyMemberState>, spec: TeamLayoutSpec, previous: Map<String, Int>,
    ): LinkedHashMap<String, Int> {
        val limits = limits(spec)
        val counts = IntArray(limits.size)
        val result = LinkedHashMap<String, Int>()
        fun retain(member: LobbyMemberState, team: Int?): Boolean {
            if (team == null || team !in limits.indices || counts[team] >= limits[team]) return false
            result[member.id] = team
            counts[team]++
            return true
        }
        // Reserve EVERY old player's place before considering a newcomer's current/default team.
        for (member in members) retain(member, previous[member.id])
        val flexibleSides = spec.kind == TeamLayoutKind.TWO_SIDES || spec.kind == TeamLayoutKind.THREE_SIDES
        val currentLimits = if (flexibleSides) {
            // Grow vacancies around the reserved players, NEVER shrink their teams. When several
            // sides are equally short, prefer the remaining roster's current sides (no renumbering
            // merely to give a lower-numbered side the odd extra player).
            val desired = counts.copyOf()
            val currentCounts = IntArray(limits.size)
            for (member in members) {
                val current = member.team
                if (member.id !in result && current != null && current in limits.indices) currentCounts[current]++
            }
            repeat(members.size - result.size) {
                val team = requireNotNull(desired.indices.minWithOrNull(
                    compareBy<Int> { desired[it] }.thenByDescending { currentCounts[it] }.thenBy { it },
                ))
                desired[team]++
            }
            desired
        } else limits
        for (member in members) {
            if (member.id in result) continue
            val current = member.team
            if (current != null && current in currentLimits.indices && counts[current] < currentLimits[current]) {
                retain(member, current)
            }
        }
        for (member in members) {
            if (member.id in result) continue
            val team = vacancy(counts, currentLimits)
            result[member.id] = team ?: SPECTATOR_TEAM
            if (team != null) counts[team]++
        }
        // Stable public iteration order does not depend on which preference pass placed someone.
        return members.associateTo(LinkedHashMap()) { it.id to result.getValue(it.id) }
    }

    private fun limits(spec: TeamLayoutSpec): IntArray = when (spec.kind) {
        TeamLayoutKind.TWO_SIDES -> IntArray(2) { LobbyState.MAX_MEMBERS }
        TeamLayoutKind.THREE_SIDES -> IntArray(3) { LobbyState.MAX_MEMBERS }
        TeamLayoutKind.FREE_FOR_ALL -> IntArray(MAX_LAYOUT_TEAMS) { 1 }
        TeamLayoutKind.GROUPS -> spec.sizes.toIntArray()
        TeamLayoutKind.ALL_SPECTATORS -> error("Spectators have no combatant team capacities")
    }

    private fun vacancy(counts: IntArray, limits: IntArray): Int? = limits.indices
        .filter { counts[it] < limits[it] }
        .minWithOrNull(compareBy<Int> { counts[it] }.thenBy { it })

    private fun prerequisites(state: LobbyState): ArrayList<String> {
        val problems = ArrayList<String>()
        if (state.scope.phase != RoomPhase.LOBBY) problems += "当前不是战役室阶段，不能安全编队。"
        val settings = state.settings
        // LobbySettingsState itself is non-null, but all-null fields represent absent backend facts.
        // The host write gate requires the complete settings/rules, even for a team-only operation.
        if (settings.map == null || settings.aiDifficulty == null || settings.startingUnits == null ||
            settings.fog == null || settings.startingCredits == null || settings.incomeMultiplier == null ||
            settings.noNukes == null || settings.sharedControl == null) {
            problems += "房间设置尚未完整采样，无法确认安全写入前提。"
        }
        if (settings.map?.id?.isBlank() == true || settings.startingUnits?.isBlank() == true ||
            settings.incomeMultiplier?.let { !it.isFinite() || it <= 0f } == true ||
            (settings.startingCredits as? LobbyStartingCredits.Preset)?.index?.let { it !in 0..8 } == true) {
            problems += "房间设置包含无效值，无法确认安全写入前提。"
        }
        if (settings.capacity == null || settings.capacity <= 0) problems += "房间容量未知或无效，不能猜测出生槽位。"
        if (settings.fixedTeams == null) problems += "固定队伍规则 fixedTeams 未知，不能猜测是否需要关闭。"
        if (settings.teamsLocked == null) problems += "队伍锁定规则 teamsLocked 未知，无法确认安全写入前提。"
        if (settings.allowSpectators == null) problems += "是否允许观战的规则 allowSpectators 未知，无法确认安全写入前提。"
        return problems
    }

    private fun refused(problems: List<String>, assignments: Map<String, Int> = emptyMap()): TeamLayoutDecision =
        TeamLayoutDecision(null, assignments, ready = false, problems = problems, blocked = true)
}

private const val MAX_LAYOUT_TEAMS = 100
private const val SPECTATOR_TEAM = -3
