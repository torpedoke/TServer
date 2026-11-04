package tserver.api

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.Locale

class TeamLayoutsTest {
    private fun settings(capacity: Int = 32) = LobbySettingsState(
        map = LobbyMapSelection(LobbyMapType.SKIRMISH, "test-map"),
        aiDifficulty = LobbyAiDifficulty.NORMAL,
        startingUnits = "1", fog = LobbyFogMode.BASIC,
        startingCredits = LobbyStartingCredits.Default, incomeMultiplier = 1f,
        noNukes = false, sharedControl = false, teamsLocked = false,
        fixedTeams = false, allowSpectators = true, capacity = capacity,
    )

    private fun member(
        id: String, slot: Int, team: Int? = 0, join: Long = slot.toLong() + 1,
        connected: Boolean = true, remoteHuman: Boolean = true,
        ai: Boolean? = false, spectator: Boolean? = false,
    ) = LobbyMemberState(id, join, slot, connected, remoteHuman, ai, spectator, team)

    private fun roster(size: Int, team: Int? = 0) = List(size) { member("p$it", it, team) }

    private fun state(
        members: List<LobbyMemberState>, settings: LobbySettingsState = settings(),
        support: List<LobbyOperation> = LobbyOperation.entries.toList(), revision: Long = 17,
        phase: RoomPhase = RoomPhase.LOBBY,
    ) = LobbyState(MessageScope("session", "instance", 1, phase), revision, 10,
        members, settings, null, support)

    /** Test-only authoritative readback. Original refs must remain unchanged through every step. */
    private fun applyPlan(initial: LobbyState, decision: TeamLayoutDecision): LobbyState {
        val plan = requireNotNull(decision.plan)
        assertEquals(initial.revision, plan.expectedRevision)
        assertTrue(plan.changes.size in 1..LobbyPlan.MAX_CHANGES)
        val originals = initial.members.associate { it.id to it.ref }
        var members = initial.members
        var settings = initial.settings
        for (change in plan.changes) {
            when (change) {
                is LobbyChange.SettingsPatch -> {
                    assertEquals(LobbyChange.SettingsPatch(fixedTeams = false), change)
                    settings = settings.copy(fixedTeams = false)
                }
                is LobbyChange.SetTeam -> {
                    assertEquals(originals[change.member.id], change.member)
                    assertEquals(false, settings.fixedTeams)
                    assertTrue(change.team in 0..99)
                    members = members.map { if (it.id == change.member.id) it.copy(team = change.team) else it }
                }
                is LobbyChange.Move -> {
                    assertEquals(originals[change.member.id], change.member)
                    assertNull(change.slot, "This implementation only moves to spectator, never birth slots")
                    assertNull(change.team)
                    assertEquals(true, settings.allowSpectators)
                    val free = maxOf(requireNotNull(settings.capacity), members.maxOf { it.slot } + 1)
                    members = members.map {
                        if (it.id == change.member.id) it.copy(slot = free, team = null, spectator = true) else it
                    }
                }
                else -> fail<Unit>("Unexpected change $change")
            }
        }
        for ((id, team) in decision.assignments) {
            val actual = members.single { it.id == id }
            assertTrue(actual.connected)
            assertEquals(team == -3, actual.spectator)
            if (team != -3) assertEquals(team, actual.team)
        }
        return state(members, settings, initial.supportedOperations, initial.revision + 1)
    }

    private fun blocked(decision: TeamLayoutDecision, reason: String) {
        assertTrue(decision.blocked, decision.problems.toString())
        assertFalse(decision.ready)
        assertNull(decision.plan)
        assertTrue(decision.problems.any { reason in it }, decision.problems.toString())
    }

    @Test fun parsesEveryBuiltinAliasAndStrictGroups() {
        val aliases = mapOf(
            TeamLayoutKind.TWO_SIDES to listOf("2t", "two", "two_sides", "layout_2sides", "两队"),
            TeamLayoutKind.THREE_SIDES to listOf("3t", "three", "three_sides", "layout_3sides", "三队"),
            TeamLayoutKind.FREE_FOR_ALL to listOf("ffa", "free_for_all", "layout_ffa", "混战", "自由混战"),
            TeamLayoutKind.ALL_SPECTATORS to listOf("spectators", "all_spectators", "layout_spectators", "全员观战", "全员观察"),
        )
        for ((kind, names) in aliases) for (name in names) {
            assertEquals(TeamLayoutSpec(kind), TeamLayouts.parse("  ${name.uppercase(Locale.ROOT)}  "), name)
        }
        for ((text, sizes) in mapOf("2v2v2v2" to listOf(2, 2, 2, 2), "2v2" to listOf(2, 2),
            "3v3v3" to listOf(3, 3, 3), " 1 V 3 " to listOf(1, 3))) {
            assertEquals(TeamLayoutSpec(TeamLayoutKind.GROUPS, sizes), TeamLayouts.parse(text))
        }
        assertNotEquals(TeamLayouts.parse("2t"), TeamLayouts.parse("2v2"))
        assertEquals(100, TeamLayouts.parse(List(100) { "1" }.joinToString("v"))!!.sizes.size)
        assertEquals(listOf(256, 256), TeamLayouts.parse("256v256")!!.sizes)
    }

    @Test fun rejectsInvalidParsingAndValidatesSpecsWithoutIntegerOverflow() {
        val invalid = listOf("", " ", "four", "2", "2v", "v2", "2vv2", "0v2", "-1v2", "+2v2",
            "2.0v2", "2x2", "２v２", "2v2 trailing", "2147483648v1", "2147483647v2147483647",
            "256v257", List(101) { "1" }.joinToString("v"))
        for (text in invalid) assertNull(TeamLayouts.parse(text), text)
        for (sizes in listOf(emptyList(), listOf(1), listOf(0, 2), listOf(-1, 2), List(101) { 1 },
            listOf(256, 257), listOf(Int.MAX_VALUE, Int.MAX_VALUE))) {
            assertThrows(IllegalArgumentException::class.java) { TeamLayoutSpec(TeamLayoutKind.GROUPS, sizes) }
        }
        for (kind in TeamLayoutKind.entries.filter { it != TeamLayoutKind.GROUPS }) {
            assertThrows(IllegalArgumentException::class.java) { TeamLayoutSpec(kind, listOf(2, 2)) }
        }
    }

    @Test fun specsAndDecisionsDetachAndDefendMutableCollections() {
        val sizes = mutableListOf(2, 2)
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, sizes)
        sizes[0] = 99
        assertEquals(listOf(2, 2), spec.sizes)
        assertEquals(TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 2)), spec)
        assertEquals(TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 2)).hashCode(), spec.hashCode())
        assertNotEquals(TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 2), false), spec)
        assertThrows(UnsupportedOperationException::class.java) { (spec.sizes as MutableList<Int>)[0] = 7 }
        val assignments = linkedMapOf("human" to 0, "extra" to -3)
        val problems = mutableListOf("等待确认")
        val decision = TeamLayoutDecision(null, assignments, false, problems)
        assignments.clear(); problems.clear()
        assertEquals(mapOf("human" to 0, "extra" to -3), decision.assignments)
        assertEquals(listOf("等待确认"), decision.problems)
        assertFalse(decision.blocked)
        assertThrows(UnsupportedOperationException::class.java) { (decision.assignments as MutableMap<String, Int>)["human"] = 9 }
        assertThrows(UnsupportedOperationException::class.java) { (decision.problems as MutableList<String>).add("changed") }
    }

    @Test fun oneShotTwoAndThreeSidesAreBalancedButNotReadyBeforeReadback() {
        for ((kind, sides) in listOf(TeamLayoutKind.TWO_SIDES to 2, TeamLayoutKind.THREE_SIDES to 3)) {
            val initial = state(roster(7, 99))
            val spec = TeamLayoutSpec(kind)
            val decision = TeamLayouts.plan(initial, spec, shuffleSeed = 123)
            assertFalse(decision.blocked)
            assertFalse(decision.ready)
            assertEquals(initial.members.map { it.id }.toSet(), decision.assignments.keys)
            val counts = decision.assignments.values.groupingBy { it }.eachCount()
            assertEquals((0 until sides).toSet(), counts.keys)
            assertTrue(counts.values.max() - counts.values.min() <= 1)
            assertTrue(requireNotNull(decision.plan).changes.all { it is LobbyChange.SetTeam })
            val confirmed = applyPlan(initial, decision)
            assertEquals(initial.members.map { it.slot }, confirmed.members.map { it.slot })
            val next = TeamLayouts.plan(confirmed, spec, previousAssignments = decision.assignments)
            assertTrue(next.ready, next.problems.toString())
            assertFalse(next.blocked)
            assertNull(next.plan)
            assertTrue(next.problems.isEmpty())
            assertTrue(initial.members.all { it.team == 99 }, "Planning must not mutate the input")
        }
    }

    @Test fun oneShotFreeForAllAndCustomUnequalGroupsAssignEveryRequiredTeam() {
        val ffaState = state(roster(6, 99))
        val ffaSpec = TeamLayoutSpec(TeamLayoutKind.FREE_FOR_ALL)
        val ffa = TeamLayouts.plan(ffaState, ffaSpec, shuffleSeed = 78)
        assertEquals((0..5).toSet(), ffa.assignments.values.toSet())
        assertEquals(6, ffa.assignments.values.distinct().size)
        assertFalse(ffa.ready)
        assertTrue(TeamLayouts.plan(applyPlan(ffaState, ffa), ffaSpec, previousAssignments = ffa.assignments).ready)
        for (sizes in listOf(listOf(2, 2, 2, 2), listOf(2, 2), listOf(3, 3, 3), listOf(1, 3, 2))) {
            val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, sizes)
            val initial = state(roster(sizes.sum(), 99))
            val decision = TeamLayouts.plan(initial, spec, shuffleSeed = 4)
            assertFalse(decision.blocked)
            assertFalse(decision.ready)
            assertEquals(sizes.indices.associateWith { sizes[it] }, decision.assignments.values.groupingBy { it }.eachCount())
            assertTrue(TeamLayouts.plan(applyPlan(initial, decision), spec, previousAssignments = decision.assignments).ready)
        }
    }

    @Test fun seededShuffleIsRepeatableIndependentOfInputOrderAndIgnoresMemories() {
        val members = roster(12, 99)
        val spec = TeamLayoutSpec(TeamLayoutKind.THREE_SIDES)
        val initial = state(members)
        val first = TeamLayouts.plan(initial, spec, 123456L)
        val previous = members.associate { it.id to 0 }
        val second = TeamLayouts.plan(state(members.reversed()), spec, 123456L, previous)
        assertEquals(first.assignments, second.assignments)
        assertEquals(first.plan, second.plan)
        assertEquals(first.problems, second.problems)
        val alternatives = (0L..12L).map { TeamLayouts.plan(initial, spec, it).assignments }.distinct()
        assertTrue(alternatives.size > 1, "The seed must actually affect which people share teams")
        val spectator = member("watch", 30, -3, spectator = true)
        val withSpectator = TeamLayouts.plan(state(members + spectator), spec, 123456L)
        assertEquals(first.assignments, withSpectator.assignments)
        assertEquals(first.plan, withSpectator.plan)
    }

    @Test fun allSpectatorsRecordsMinusThreeAndNeverClaimsReady() {
        val participants = roster(3) + member("ai", 3, 1, remoteHuman = false, ai = true)
        val initial = state(participants + member("watch", 20, -3, spectator = true) +
            member("host", 21, null, remoteHuman = false) + member("offline", 22, connected = false))
        val spec = TeamLayoutSpec(TeamLayoutKind.ALL_SPECTATORS)
        val decision = TeamLayouts.plan(initial, spec, 7)
        assertEquals(participants.associate { it.id to -3 }, decision.assignments)
        assertFalse(decision.blocked)
        assertFalse(decision.ready)
        assertTrue(requireNotNull(decision.plan).changes.all { it is LobbyChange.Move && it.slot == null })
        val next = TeamLayouts.plan(applyPlan(initial, decision), spec, previousAssignments = decision.assignments)
        assertNull(next.plan)
        assertFalse(next.blocked)
        assertFalse(next.ready)
        assertTrue(next.assignments.isEmpty())
        assertTrue(next.problems.any { "全员观战" in it })
    }

    @Test fun groupsReserveRememberedPlayersBeforeCurrentTeamsThenFillNewcomerVacancies() {
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 2))
        val a = member("a", 0, 1)
        val b = member("b", 1, 1)
        val c = member("c", 2, 0)
        val newcomer = member("new", 3, 0, join = 0)
        val previous = mutableMapOf("a" to 0, "b" to 0, "c" to 1)
        val initial = state(listOf(newcomer, a, b, c))
        val decision = TeamLayouts.plan(initial, spec, previousAssignments = previous)
        assertEquals(mapOf("a" to 0, "b" to 0, "c" to 1, "new" to 1), decision.assignments)
        assertFalse(decision.ready)
        assertFalse(decision.blocked)
        previous.clear()
        assertEquals(4, decision.assignments.size)
        val confirmed = applyPlan(initial, decision)
        val departed = state(confirmed.members.filter { it.id != "b" }, confirmed.settings)
        val leftMemory = decision.assignments.filterKeys { it != "b" }
        val hole = TeamLayouts.plan(departed, spec, previousAssignments = leftMemory)
        assertEquals(mapOf("a" to 0, "c" to 1, "new" to 1), hole.assignments)
        assertNull(hole.plan)
        assertFalse(hole.ready)
        assertFalse(hole.blocked)
        val replacement = member("replacement", 1, 1, join = 10)
        val refill = TeamLayouts.plan(state(departed.members + replacement), spec, previousAssignments = hole.assignments)
        assertEquals(0, refill.assignments["replacement"])
        assertEquals(listOf(LobbyChange.SetTeam(replacement.ref, 0)), requireNotNull(refill.plan).changes)
        assertEquals(0, refill.assignments["a"])
        assertEquals(1, refill.assignments["c"])
        assertEquals(1, refill.assignments["new"])
    }

    @Test fun departedIdsAndPastSpectatorsNeverReappearInAssignmentsOrPlans() {
        val a = member("a", 0, 0)
        val b = member("b", 1, 1)
        val watch = member("watch", 9, -3, spectator = true)
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(1, 1))
        val initial = state(listOf(a, b, watch))
        for (watchMemory in listOf(-3, 0, 1)) {
            val decision = TeamLayouts.plan(initial, spec, previousAssignments =
                mapOf("a" to 0, "b" to 1, "departed" to 0, "watch" to watchMemory))
            assertEquals(mapOf("a" to 0, "b" to 1), decision.assignments)
            assertNull(decision.plan)
            assertTrue(decision.ready)
        }
        val returned = watch.copy(slot = 2, spectator = false, team = -3)
        val withVacancy = TeamLayouts.plan(state(listOf(a, returned)), spec,
            previousAssignments = mapOf("a" to 0, "watch" to -3))
        assertEquals(1, withVacancy.assignments["watch"])
        assertEquals(listOf(LobbyChange.SetTeam(returned.ref, 1)), requireNotNull(withVacancy.plan).changes)
    }

    @Test fun freeForAllKeepsSparseTeamNumbersAndReusesOnlyVacancies() {
        val spec = TeamLayoutSpec(TeamLayoutKind.FREE_FOR_ALL)
        val a = member("a", 0, 8)
        val b = member("b", 1, 42)
        val initial = state(listOf(a, b))
        val memory = mapOf("a" to 8, "b" to 42, "left" to 0)
        val same = TeamLayouts.plan(initial, spec, previousAssignments = memory)
        assertEquals(mapOf("a" to 8, "b" to 42), same.assignments)
        assertNull(same.plan)
        assertTrue(same.ready)
        val newcomer = member("new", 2, 8)
        val withNew = TeamLayouts.plan(state(listOf(a, b, newcomer)), spec, previousAssignments = memory)
        assertEquals(mapOf("a" to 8, "b" to 42, "new" to 0), withNew.assignments)
        assertEquals(listOf(LobbyChange.SetTeam(newcomer.ref, 0)), requireNotNull(withNew.plan).changes)
        val departed = TeamLayouts.plan(state(listOf(b)), spec, previousAssignments = mapOf("b" to 42))
        assertEquals(mapOf("b" to 42), departed.assignments)
        assertNull(departed.plan)
        assertFalse(departed.ready)
        assertFalse(departed.blocked)
    }

    @Test fun flexibleSidesBalanceFirstUseButNeverRebalanceRememberedSurvivors() {
        for ((kind, sides) in listOf(TeamLayoutKind.TWO_SIDES to 2, TeamLayoutKind.THREE_SIDES to 3)) {
            val spec = TeamLayoutSpec(kind)
            val firstState = state(roster(6))
            val first = TeamLayouts.plan(firstState, spec)
            assertEquals((0 until sides).associateWith { 6 / sides }, first.assignments.values.groupingBy { it }.eachCount())
            val confirmed = applyPlan(firstState, first)
            val survivors = confirmed.members.filter { it.team == 0 }
            val memory = first.assignments.filterKeys { id -> survivors.any { it.id == id } }
            val hole = TeamLayouts.plan(state(survivors), spec, previousAssignments = memory)
            assertNull(hole.plan)
            assertFalse(hole.ready)
            assertFalse(hole.blocked)
            assertEquals(memory, hole.assignments)
            val newcomer = member("new", 10, 0)
            val filled = TeamLayouts.plan(state(survivors + newcomer), spec, previousAssignments = memory)
            assertEquals(1, filled.assignments["new"])
            assertEquals(listOf(LobbyChange.SetTeam(newcomer.ref, 1)), requireNotNull(filled.plan).changes)
            for (old in survivors) assertEquals(0, filled.assignments[old.id])
        }
    }

    @Test fun flexibleSidesDoNotRenumberBalancedCurrentTeamsOrCreateRememberedDepartures() {
        val spec = TeamLayoutSpec(TeamLayoutKind.THREE_SIDES)
        val pair = state(listOf(member("a", 0, 1), member("b", 1, 2)))
        val unchanged = TeamLayouts.plan(pair, spec)
        assertNull(unchanged.plan)
        assertTrue(unchanged.ready)
        assertEquals(mapOf("a" to 1, "b" to 2), unchanged.assignments)
        val odd = state(listOf(member("a", 0, 0), member("b", 1, 1), member("c", 2, 1)))
        val two = TeamLayouts.plan(odd, TeamLayoutSpec(TeamLayoutKind.TWO_SIDES))
        assertNull(two.plan)
        assertTrue(two.ready)
        assertEquals(mapOf("a" to 0, "b" to 1, "c" to 1), two.assignments)
    }

    @Test fun aiIsOptionalAndSpectatorsOfflineAndInternalHostAreNeverEdited() {
        val human = member("human", 0, 99)
        val ai = member("ai", 1, 99, remoteHuman = false, ai = true)
        val ignored = listOf(member("watch", 2, -3, spectator = true),
            member("host", 3, null, remoteHuman = false),
            member("offline", 4, 99, connected = false))
        val initial = state(listOf(human, ai) + ignored)
        for (includeAi in listOf(true, false)) {
            val decision = TeamLayouts.plan(initial, TeamLayoutSpec(TeamLayoutKind.FREE_FOR_ALL, includeAi = includeAi), 31)
            if (!includeAi) {
                blocked(decision, "当前模式不允许AI参战，请移除AI或转观战")
                assertTrue(decision.assignments.isEmpty())
                continue
            }
            assertFalse(decision.blocked)
            assertEquals(if (includeAi) setOf("human", "ai") else setOf("human"), decision.assignments.keys)
            assertTrue(requireNotNull(decision.plan).changes.filterIsInstance<LobbyChange.SetTeam>()
                .all { it.member.id in decision.assignments })
            val confirmed = applyPlan(initial, decision)
            for (old in ignored) assertEquals(old, confirmed.members.single { it.id == old.id })
            if (!includeAi) assertEquals(ai, confirmed.members.single { it.id == ai.id })
        }
        val humanOnlyState = state(listOf(human, ai.copy(spectator = true, team = -3)) + ignored)
        val onlyHumans = TeamLayouts.plan(humanOnlyState, TeamLayoutSpec(TeamLayoutKind.ALL_SPECTATORS, includeAi = false))
        assertEquals(mapOf("human" to -3), onlyHumans.assignments)
        assertEquals(listOf(LobbyChange.Move(human.ref)), requireNotNull(onlyHumans.plan).changes)
    }

    @Test fun incompleteIdentityAndSpectatorFactsBlockWithoutTouchingAnyone() {
        val known = roster(2, 99)
        val unknown = listOf(
            member("unknown", 2, remoteHuman = false, ai = null),
            member("unknown-human-ai", 2, remoteHuman = true, ai = null),
            member("conflicting", 2, remoteHuman = true, ai = true),
            member("unobserved", 2, spectator = null),
        )
        for (member in unknown) {
            val decision = TeamLayouts.plan(state(known + member), TeamLayoutSpec(TeamLayoutKind.TWO_SIDES))
            blocked(decision, if (member.spectator == null) "观战状态未知" else "身份未定义")
            assertTrue(decision.assignments.isEmpty())
        }
        val human = member("human", 0, 0)
        // A positively observed spectator is never treated as a combatant to guess its other fields.
        val watch = member("watch", 8, null, remoteHuman = false, ai = null, spectator = true)
        val ignoringSpectator = TeamLayouts.plan(state(listOf(human, member("other", 1, 1), watch)),
            TeamLayoutSpec(TeamLayoutKind.TWO_SIDES))
        assertTrue(ignoringSpectator.ready)
        assertFalse("watch" in ignoringSpectator.assignments)
    }

    @Test fun excludedCombatantAiBlocksStrictGroupsButExistingAiSpectatorsDoNot() {
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(1, 1), includeAi = false)
        val humans = listOf(member("a", 0, 0), member("b", 1, 1))
        val ai = member("ai", 2, 99, remoteHuman = false, ai = true)
        blocked(TeamLayouts.plan(state(humans + ai), spec), "当前模式不允许AI参战，请移除AI或转观战")
        val watched = TeamLayouts.plan(state(humans + ai.copy(spectator = true, team = -3)), spec)
        assertTrue(watched.ready)
        assertFalse(watched.blocked)
        assertNull(watched.plan)
    }

    @Test fun aiDisabledAndUnknownFlagsAreSafeRefusalsAcrossAllPresets() {
        val humans = List(8) { member("p$it", it, it / 2) }
        val ai = member("ai", 8, 99, remoteHuman = false, ai = true)
        val host = member("host", 9, null, remoteHuman = false, ai = false, spectator = null)
        for (kind in TeamLayoutKind.entries) {
            val spec = TeamLayoutSpec(kind, if (kind == TeamLayoutKind.GROUPS) listOf(2, 2, 2, 2) else emptyList(), false)
            blocked(TeamLayouts.plan(state(humans + ai + host), spec), "当前模式不允许AI参战，请移除AI或转观战")
            blocked(TeamLayouts.plan(state(humans + ai.copy(ai = null) + host), spec), "AI 状态未知")
            blocked(TeamLayouts.plan(state(humans + ai.copy(spectator = null) + host), spec), "观战状态未知")
            val watched = TeamLayouts.plan(state(humans + ai.copy(spectator = true, team = -3) + host), spec)
            assertFalse(watched.blocked, watched.problems.toString())
            assertFalse("ai" in watched.assignments)
            assertFalse("host" in watched.assignments)
            val offline = TeamLayouts.plan(state(humans + ai.copy(connected = false) + host), spec)
            assertFalse(offline.blocked, offline.problems.toString())
            assertFalse("ai" in offline.assignments)
            if (kind == TeamLayoutKind.GROUPS) {
                assertTrue(watched.ready)
                assertTrue(offline.ready)
            }
        }
    }

    @Test fun fixedTeamsIsDisabledFirstAndTeamsLockedIsNotItsAlias() {
        val initial = state(roster(2, 99), settings().copy(fixedTeams = true, teamsLocked = true),
            support = listOf(LobbyOperation.SET_FIXED_TEAMS, LobbyOperation.SET_TEAM))
        val spec = TeamLayoutSpec(TeamLayoutKind.TWO_SIDES)
        val decision = TeamLayouts.plan(initial, spec)
        assertFalse(decision.blocked)
        assertFalse(decision.ready)
        assertEquals(LobbyChange.SettingsPatch(fixedTeams = false), requireNotNull(decision.plan).changes.first())
        assertEquals(1, requireNotNull(decision.plan).changes.filterIsInstance<LobbyChange.SettingsPatch>().size)
        val observed = applyPlan(initial, decision)
        assertEquals(true, observed.settings.teamsLocked)
        assertEquals(false, observed.settings.fixedTeams)
        assertTrue(TeamLayouts.plan(observed, spec, previousAssignments = decision.assignments).ready)
        val alreadyGrouped = state(listOf(member("a", 0, 0), member("b", 1, 1)), settings().copy(fixedTeams = true),
            support = listOf(LobbyOperation.SET_FIXED_TEAMS))
        val settingOnly = TeamLayouts.plan(alreadyGrouped, spec)
        assertEquals(listOf(LobbyChange.SettingsPatch(fixedTeams = false)), requireNotNull(settingOnly.plan).changes)
        assertFalse(settingOnly.ready)
        assertFalse(settingOnly.blocked)
        val missingSupport = state(initial.members, initial.settings, support = listOf(LobbyOperation.SET_TEAM))
        blocked(TeamLayouts.plan(missingSupport, spec), "SET_FIXED_TEAMS")
    }

    @Test fun strictOverflowSpectatesOnlyUnplacedMembersAndIncludesThemInAssignments() {
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 2))
        val players = listOf(member("a", 0, 0), member("b", 1, 0), member("c", 2, 1), member("d", 3, 1))
        val extra = member("extra", 4, 0, join = 0)
        val originalWatch = member("watch", 8, -3, spectator = true)
        val previous = players.associate { it.id to requireNotNull(it.team) }
        val initial = state(players + extra + originalWatch)
        val decision = TeamLayouts.plan(initial, spec, previousAssignments = previous)
        assertEquals(previous + ("extra" to -3), decision.assignments)
        assertFalse(decision.ready)
        assertFalse(decision.blocked)
        assertEquals(listOf(LobbyChange.Move(extra.ref)), requireNotNull(decision.plan).changes)
        val observed = applyPlan(initial, decision)
        val next = TeamLayouts.plan(observed, spec, previousAssignments = decision.assignments)
        assertEquals(previous, next.assignments)
        assertNull(next.plan)
        assertTrue(next.ready)
        assertFalse(next.blocked)
        assertEquals(originalWatch, observed.members.single { it.id == "watch" })
    }

    @Test fun overflowAndAllSpectatorsRefuseWithoutPermissionOrMoveSupportAndNeverPartiallyPlan() {
        val initial = state(roster(5, 99), settings().copy(fixedTeams = true))
        val specs = listOf(TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 2)), TeamLayoutSpec(TeamLayoutKind.ALL_SPECTATORS))
        for (spec in specs) {
            val forbidden = TeamLayouts.plan(state(initial.members, initial.settings.copy(allowSpectators = false)), spec)
            blocked(forbidden, "禁止观战")
            assertTrue(forbidden.assignments.values.any { it == -3 })
            val unavailable = TeamLayouts.plan(state(initial.members, initial.settings,
                support = LobbyOperation.entries.filter { it != LobbyOperation.MOVE_PLAYER }), spec)
            blocked(unavailable, "MOVE_PLAYER")
            val unobserved = TeamLayouts.plan(state(initial.members, initial.settings.copy(allowSpectators = null)), spec)
            blocked(unobserved, "allowSpectators 未知")
        }
        val missingTeam = TeamLayouts.plan(state(initial.members, initial.settings,
            support = LobbyOperation.entries.filter { it != LobbyOperation.SET_TEAM }), specs.first())
        blocked(missingTeam, "SET_TEAM")
        assertEquals(5, missingTeam.assignments.size)
    }

    @Test fun seededStrictOverflowKeepsExactCapacitiesAndSpectatesRemainderDeterministically() {
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(1, 2))
        val initial = state(roster(6, 99))
        val first = TeamLayouts.plan(initial, spec, 42)
        val again = TeamLayouts.plan(initial, spec, 42, mapOf("p5" to 0))
        assertEquals(first.assignments, again.assignments)
        assertEquals(first.plan, again.plan)
        assertEquals(mapOf(0 to 1, 1 to 2, -3 to 3), first.assignments.values.groupingBy { it }.eachCount())
        assertFalse(first.ready)
        assertFalse(first.blocked)
        assertEquals(3, requireNotNull(first.plan).changes.filterIsInstance<LobbyChange.Move>().size)
        assertTrue(requireNotNull(first.plan).changes.none { it is LobbyChange.KickPlayer || it is LobbyChange.RemoveAi })
        assertTrue(TeamLayouts.plan(applyPlan(initial, first), spec, previousAssignments = first.assignments).ready)
    }

    @Test fun shortagesAreNotBlockedAndCanStillHaveSafePlans() {
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 2))
        val initial = state(listOf(member("a", 0, 99)))
        val pending = TeamLayouts.plan(initial, spec)
        assertFalse(pending.blocked)
        assertFalse(pending.ready)
        assertNotNull(pending.plan)
        assertTrue(pending.problems.any { "尚缺 3" in it })
        val observed = applyPlan(initial, pending)
        val waiting = TeamLayouts.plan(observed, spec, previousAssignments = pending.assignments)
        assertNull(waiting.plan)
        assertFalse(waiting.blocked)
        assertFalse(waiting.ready)
        assertTrue(waiting.problems.any { "尚缺 3" in it })
        val empty = TeamLayouts.plan(state(emptyList()), spec)
        assertNull(empty.plan)
        assertFalse(empty.blocked)
        assertFalse(empty.ready)
        assertTrue(empty.problems.any { "尚缺 4" in it })
        for (kind in listOf(TeamLayoutKind.TWO_SIDES, TeamLayoutKind.THREE_SIDES, TeamLayoutKind.FREE_FOR_ALL)) {
            val one = TeamLayouts.plan(state(listOf(member("a", 0))), TeamLayoutSpec(kind))
            assertNull(one.plan)
            assertFalse(one.ready)
            assertFalse(one.blocked)
            assertTrue(one.problems.any { "2 个有效对立阵营" in it })
        }
    }

    @Test fun everyUnknownSettingAndCapacityOrWrongPhaseIsAnExplicitBlock() {
        val valid = settings()
        val incomplete = listOf(
            LobbySettingsState(), valid.copy(map = null), valid.copy(aiDifficulty = null),
            valid.copy(startingUnits = null), valid.copy(fog = null), valid.copy(startingCredits = null),
            valid.copy(incomeMultiplier = null), valid.copy(noNukes = null), valid.copy(sharedControl = null),
            valid.copy(fixedTeams = null), valid.copy(teamsLocked = null), valid.copy(allowSpectators = null),
            valid.copy(capacity = null), valid.copy(capacity = 0), valid.copy(capacity = -1),
            valid.copy(incomeMultiplier = Float.NaN), valid.copy(incomeMultiplier = 0f),
            valid.copy(map = LobbyMapSelection(LobbyMapType.SKIRMISH, " ")), valid.copy(startingUnits = ""),
            valid.copy(startingCredits = LobbyStartingCredits.Preset(99)),
        )
        val spec = TeamLayoutSpec(TeamLayoutKind.TWO_SIDES)
        for (incompleteSettings in incomplete) {
            val decision = TeamLayouts.plan(state(roster(2, 99), incompleteSettings), spec)
            assertTrue(decision.blocked, incompleteSettings.toString())
            assertFalse(decision.ready)
            assertNull(decision.plan)
            assertTrue(decision.assignments.isEmpty())
            assertTrue(decision.problems.isNotEmpty())
        }
        blocked(TeamLayouts.plan(state(roster(2), phase = RoomPhase.IN_MATCH), spec), "不是战役室阶段")
        blocked(TeamLayouts.plan(state(listOf(member("bad-slot", 4)), settings(4)), spec), "出生槽位")
        blocked(TeamLayouts.plan(state(roster(3), settings(3)),
            TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 2))), "房间容量仅为 3")
    }

    @Test fun supportsAreRequiredOnlyForNecessaryOperations() {
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(1, 1))
        val members = listOf(member("a", 0, 0), member("b", 1, 1))
        val alreadySatisfied = TeamLayouts.plan(state(members, support = emptyList()), spec)
        assertTrue(alreadySatisfied.ready)
        assertFalse(alreadySatisfied.blocked)
        assertNull(alreadySatisfied.plan)
        val needsTeams = TeamLayouts.plan(state(roster(2, 99), support = listOf(LobbyOperation.MOVE_PLAYER)), spec)
        blocked(needsTeams, "SET_TEAM")
        val teamOnly = TeamLayouts.plan(state(roster(2, 99), support = listOf(LobbyOperation.SET_TEAM)), spec)
        assertFalse(teamOnly.blocked)
        assertNotNull(teamOnly.plan)
        val spectatorOnly = TeamLayouts.plan(state(members, support = listOf(LobbyOperation.MOVE_PLAYER)),
            TeamLayoutSpec(TeamLayoutKind.ALL_SPECTATORS))
        assertFalse(spectatorOnly.blocked)
        assertEquals(2, requireNotNull(spectatorOnly.plan).changes.size)
    }

    @Test fun exactPlanBoundaryIncludesFixedTeamsAndDoesNotTruncateAnyKind() {
        val spec = TeamLayoutSpec(TeamLayoutKind.TWO_SIDES)
        val exact = TeamLayouts.plan(state(roster(32, 99)), spec, 2)
        assertFalse(exact.blocked)
        assertEquals(32, requireNotNull(exact.plan).changes.size)
        val tooMany = TeamLayouts.plan(state(roster(33, 99), settings(33)), spec, 2)
        blocked(tooMany, "33 步")
        assertEquals(33, tooMany.assignments.size)
        val withFixed = TeamLayouts.plan(state(roster(32, 99), settings().copy(fixedTeams = true)), spec, 2)
        blocked(withFixed, "33 步")
        val fitsFixed = TeamLayouts.plan(state(roster(31, 99), settings().copy(fixedTeams = true)), spec, 2)
        assertEquals(32, requireNotNull(fitsFixed.plan).changes.size)
        assertEquals(LobbyChange.SettingsPatch(fixedTeams = false), requireNotNull(fitsFixed.plan).changes.first())
        val allSpec = TeamLayoutSpec(TeamLayoutKind.ALL_SPECTATORS)
        assertEquals(32, requireNotNull(TeamLayouts.plan(state(roster(32)), allSpec).plan).changes.size)
        blocked(TeamLayouts.plan(state(roster(33), settings(33)), allSpec), "32 步上限")
    }

    @Test fun largeAlreadySatisfiedLobbiesDoNotConfuseMemberLimitWithChangeLimit() {
        val ffa = TeamLayoutSpec(TeamLayoutKind.FREE_FOR_ALL)
        val hundred = List(100) { member("p$it", it, it) }
        val satisfied = TeamLayouts.plan(state(hundred, settings(100)), ffa)
        assertNull(satisfied.plan)
        assertTrue(satisfied.ready)
        assertFalse(satisfied.blocked)
        assertEquals(100, satisfied.assignments.size)
        val tooManyTeams = TeamLayouts.plan(state(roster(101), settings(101)), ffa)
        blocked(tooManyTeams, "100 个有效队号")
        val hugeSpec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(256, 256))
        val huge = List(512) { member("p$it", it, if (it < 256) 0 else 1) }
        val hugeSatisfied = TeamLayouts.plan(state(huge, settings(512)), hugeSpec)
        assertNull(hugeSatisfied.plan)
        assertTrue(hugeSatisfied.ready)
        assertEquals(512, hugeSatisfied.assignments.size)
        val hundredGroups = TeamLayoutSpec(TeamLayoutKind.GROUPS, List(100) { 1 })
        assertTrue(TeamLayouts.plan(state(hundred, settings(100)), hundredGroups).ready)
    }

    @Test fun invalidPreviousTeamsAreIgnoredAndCannotLeakInvalidAssignments() {
        val spec = TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(1, 1))
        val initial = state(listOf(member("a", 0, 99), member("b", 1, null)))
        val decision = TeamLayouts.plan(initial, spec, previousAssignments = mapOf("a" to Int.MAX_VALUE, "b" to -3))
        assertEquals(mapOf("a" to 0, "b" to 1), decision.assignments)
        assertFalse(decision.blocked)
        val applied = applyPlan(initial, decision)
        assertTrue(TeamLayouts.plan(applied, spec, previousAssignments = decision.assignments).ready)
    }

    @Test fun boundedSeededAndStablePlansConvergeUsingOnlyObservedSnapshotRefs() {
        val specs = listOf(TeamLayoutSpec(TeamLayoutKind.TWO_SIDES), TeamLayoutSpec(TeamLayoutKind.THREE_SIDES),
            TeamLayoutSpec(TeamLayoutKind.FREE_FOR_ALL), TeamLayoutSpec(TeamLayoutKind.ALL_SPECTATORS),
            TeamLayoutSpec(TeamLayoutKind.GROUPS, listOf(2, 3, 1)))
        for (size in 0..14) for (spec in specs) for (seed in listOf<Long?>(null, 0, 9)) {
            val initial = state(roster(size, 99))
            val decision = TeamLayouts.plan(initial, spec, seed)
            assertFalse(decision.blocked, "$size $spec $seed ${decision.problems}")
            assertEquals(size, decision.assignments.size)
            assertTrue(decision.assignments.values.all { it == -3 || it in 0..99 })
            val observed = if (decision.plan == null) initial else applyPlan(initial, decision)
            val next = TeamLayouts.plan(observed, spec, previousAssignments = decision.assignments)
            assertNull(next.plan, "$size $spec $seed ${next.problems}")
            assertFalse(next.blocked)
            val expectedReady = when (spec.kind) {
                TeamLayoutKind.ALL_SPECTATORS -> false
                TeamLayoutKind.GROUPS -> size >= spec.sizes.sum()
                else -> size >= 2
            }
            assertEquals(expectedReady, next.ready, "$size $spec $seed ${next.problems}")
        }
    }
}
