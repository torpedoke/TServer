package tserver.plugins.units

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.CommandAccess
import tserver.api.CommandCall
import tserver.api.CommandResponse
import tserver.api.PluginCommand
import tserver.api.PluginCommandHandler
import tserver.api.PluginContext
import tserver.api.PluginCommands
import tserver.api.Registration
import tserver.api.ReplyStatus
import tserver.api.RoomActions
import tserver.api.RoomPhase
import tserver.api.gameplay.GameplayContext
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitMemoryValue
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitRef
import tserver.api.gameplay.UnitSnapshot
import tserver.api.gameplay.UnitView
import java.nio.file.Path
import java.util.logging.Logger

class UnitCommandsPluginTest {
    private val context = GameplayContext("session", 3, 1)

    private class FakeGameplay : PluginGameplay {
        var result: UnitQueryResult =
            UnitQueryResult.Available(UnitSnapshot(GameplayContext("session", 3, 1), 42, emptyList()))
        var rules: tserver.api.gameplay.UnitActionRulesResult =
            tserver.api.gameplay.UnitActionRulesResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
        override fun readActionRules() = rules
        var submission: UnitActionSubmission =
            UnitActionSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED)
        val queries = mutableListOf<UnitQuery>()
        val submissions = mutableListOf<Triple<String, UnitRef, String>>()

        override fun readUnits(query: UnitQuery): UnitQueryResult {
            queries += query
            return result
        }

        override fun submit(operationId: String, target: UnitRef, actionId: String): UnitActionSubmission {
            submissions += Triple(operationId, target, actionId)
            return submission
        }
    }

    private class TestContext(override val gameplay: FakeGameplay) : PluginContext {
        val definitions = linkedMapOf<String, Pair<PluginCommand, PluginCommandHandler>>()
        override val dataDirectory: Path = Path.of("unused")
        override val logger: Logger = Logger.getLogger("unit-command-test")
        override val commands: PluginCommands = object : PluginCommands {
            override fun register(command: PluginCommand, handler: PluginCommandHandler): Registration {
                definitions[command.name] = command to handler
                return Registration {}
            }
        }
    }

    private fun setup(
        vararg units: UnitView,
        result: UnitQueryResult? = null,
        submission: UnitActionSubmission = UnitActionSubmission.Rejected(UnitGameplayFailure.UNSUPPORTED),
    ): Pair<FakeGameplay, TestContext> {
        val gameplay = FakeGameplay().apply {
            this.result = result ?: UnitQueryResult.Available(UnitSnapshot(context, 42, units.toList()))
            this.submission = submission
        }
        val test = TestContext(gameplay)
        UnitCommandsPlugin().onEnable(test)
        return gameplay to test
    }

    private fun execute(
        context: TestContext,
        name: String,
        arguments: Map<String, String?>,
    ): CommandResponse {
        val (_, handler) = context.definitions.getValue(name)
        return handler.execute(object : CommandCall {
            override fun argument(name: String): String? = arguments[name]
            override val room = object : RoomActions {
                override fun requestReturnToLobby(delaySeconds: Int) = tserver.api.RoomReturnResult.ACCEPTED
            }
        })
    }

    private fun unit(
        id: Long = 209,
        actionIds: List<String>? = listOf("clab0001", "cburst0001"),
        memory: Map<String, UnitMemoryValue>? = linkedMapOf(
            "seq" to UnitMemoryValue.Number(4.0),
            "flag" to UnitMemoryValue.Bool(false),
            "note" to UnitMemoryValue.Text("op:lab-0001"),
            "blank" to UnitMemoryValue.Text(null),
            "missing" to UnitMemoryValue.Missing,
            "target" to UnitMemoryValue.Unit(UnitRef(context, id)),
        ),
        dead: Boolean = false,
    ) = UnitView(
        ref = UnitRef(context, id),
        typeKey = "tserverProbe",
        ownerSlot = 0,
        team = 1,
        hp = 90.0,
        maxHp = 100.0,
        x = 500.0,
        y = 500.0,
        dead = dead,
        instanceTags = linkedSetOf("t_alpha", "t_beta"),
        declaredTags = linkedSetOf("t_alpha"),
        memory = memory,
        actionIds = actionIds,
    )

    @Test
    fun `all commands require independent debug permission and only run in match`() {
        val (_, test) = setup()
        assertEquals(setOf("unit rules", "units", "unit show", "unit action"), test.definitions.keys)
        test.definitions.values.forEach { (command, _) ->
            assertEquals(CommandAccess.DEBUG, command.access)
            assertEquals(if (command.name == "unit rules") setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH)
                else setOf(RoomPhase.IN_MATCH), command.phases)
        }
    }

    @Test
    fun `ruleDiagnosticsAreReadOnlyBoundedAndNotEffectReceipts`() {
        val (gameplay, test) = setup()
        gameplay.rules = tserver.api.gameplay.UnitActionRulesResult.Available(tserver.api.gameplay.UnitActionRulesSnapshot(
            context, 1, listOf(tserver.api.gameplay.UnitActionRule("pad", "action:deploy", true, true,
                tserver.api.gameplay.UnitActionClientScope.UNIT_TYPE)), 2, 3))
        val response = execute(test, "unit rules", emptyMap())
        assertEquals(ReplyStatus.SUCCESS, response.status)
        assertTrue(response.text.contains("revision=1"))
        assertTrue(response.text.contains("规则拒绝=2"))
        assertTrue(response.text.contains("pad/action:deploy"))
        assertTrue(response.text.contains("运行中冻结"))
        assertTrue(response.text.contains("不拦截 AI"))
        assertTrue(gameplay.submissions.isEmpty())
        assertTrue(gameplay.queries.isEmpty())
        gameplay.rules = tserver.api.gameplay.UnitActionRulesResult.Rejected(UnitGameplayFailure.UNSUPPORTED)
        assertEquals(ReplyStatus.REJECTED, execute(test, "unit rules", emptyMap()).status)
    }

    @Test
    fun `units pages with a hard cap and always reports total and tick`() {
        val units = (1L..12L).map { unit(id = it, memory = null) }
        val (gameplay, test) = setup(
            *units.toTypedArray(),
            result = UnitQueryResult.Available(UnitSnapshot(context, 77, units)),
        )

        val first = execute(test, "units", mapOf("页码" to "1"))
        assertEquals(ReplyStatus.SUCCESS, first.status)
        assertTrue(first.text.startsWith("单位列表 1/3（共 12 个，tick 77）"))
        assertTrue(first.text.contains("#1 tserverProbe"))
        assertTrue(first.text.contains("#5 "))
        assertFalse(first.text.contains("#6 "))
        assertEquals(UnitQuery.MAX_LIMIT, gameplay.queries.single().limit)

        val last = execute(test, "units", mapOf("页码" to "3"))
        assertTrue(last.text.contains("#11 "))
        assertTrue(last.text.contains("#12 "))
        val outside = execute(test, "units", mapOf("页码" to "4"))
        assertEquals(ReplyStatus.REJECTED, outside.status)
        assertTrue(outside.text.contains("共 3 页"))
        assertEquals(ReplyStatus.REJECTED, execute(test, "units", mapOf("页码" to "0")).status)
        assertEquals(ReplyStatus.REJECTED, execute(test, "units", mapOf("页码" to "abc")).status)
    }

    @Test
    fun `show samples tags memory actions and separates missing from typed null`() {
        val (gameplay, test) = setup(unit())
        val response = execute(test, "unit show", mapOf("单位编号" to "209"))
        assertEquals(ReplyStatus.SUCCESS, response.status)
        assertTrue(response.text.contains("单位 #209（tserverProbe）"))
        assertTrue(response.text.contains("实例标签：t_alpha, t_beta"))
        assertTrue(response.text.contains("声明标签：t_alpha"))
        assertTrue(response.text.contains("note=Text(\"op:lab-0001\")"))
        assertTrue(response.text.contains("blank=Text(null)"))
        assertTrue(response.text.contains("missing=Missing"))
        assertTrue(response.text.contains("target=Unit(#209)"))
        assertTrue(response.text.contains("clab0001"))
        assertTrue(response.text.contains("unit action 209"))
        val query = gameplay.queries.single()
        assertTrue(query.tags && query.memory && query.actions && query.includeDead)
        assertEquals(209L, query.unitId)
        assertEquals(1, query.limit)
    }

    @Test
    fun `show rejects unknown ids and non numeric input`() {
        val (_, test) = setup(unit())
        val missing = execute(test, "unit show", mapOf("单位编号" to "999"))
        assertEquals(ReplyStatus.REJECTED, missing.status)
        assertTrue(missing.text.contains("找不到单位 #999"))
        assertEquals(ReplyStatus.REJECTED, execute(test, "unit show", mapOf("单位编号" to "-1")).status)
        assertEquals(ReplyStatus.REJECTED, execute(test, "unit show", mapOf("单位编号" to "abc")).status)
    }

    @Test
    fun `action verifies the sampled whitelist and reports queued as not client confirmed`() {
        val queued = UnitActionSubmission.Queued(context, 88)
        val (gameplay, test) = setup(unit(), submission = queued)
        val response = execute(test, "unit action", mapOf("单位编号" to "209", "动作" to "clab0001"))
        assertEquals(ReplyStatus.ACCEPTED, response.status)
        assertTrue(response.text.contains("目标 tick 88"))
        assertTrue(response.text.contains("不代表客户端已执行"))
        val submission = gameplay.submissions.single()
        assertTrue(submission.first.startsWith("unit-"))
        assertEquals("clab0001", submission.third)
        assertEquals(209L, submission.second.id)

        val notListed = execute(test, "unit action", mapOf("单位编号" to "209", "动作" to "cother"))
        assertEquals(ReplyStatus.REJECTED, notListed.status)
        assertTrue(notListed.text.contains("可用动作：clab0001, cburst0001"))
        assertEquals(1, gameplay.submissions.size)
    }

    @Test
    fun nativeActionIdsAreSubmittedUnchanged() {
        val (gameplay, test) = setup(unit(actionIds = listOf("_0")), submission = UnitActionSubmission.Queued(context, 88))
        val response = execute(test, "unit action", mapOf("单位编号" to "209", "动作" to "_0"))
        assertEquals(ReplyStatus.ACCEPTED, response.status)
        assertEquals("_0", gameplay.submissions.single().third)
        assertEquals(209L, gameplay.submissions.single().second.id)
    }

    @Test
    fun namedSelectorsAreResolvedOnlyByTheCoreAndKeepHostAuthorization() {
        val (gameplay, test) = setup(unit(actionIds = listOf("_0")), submission = UnitActionSubmission.Rejected(UnitGameplayFailure.NOT_AUTHORIZED))
        val response = execute(test, "unit action", mapOf("单位编号" to "209", "动作" to "action:撤离233666"))
        assertEquals(ReplyStatus.REJECTED, response.status)
        assertEquals("action:撤离233666", gameplay.submissions.single().third)
        assertTrue(response.text.contains("白名单未授权"))
        assertEquals(209L, gameplay.queries.single().unitId)
        assertEquals(1, gameplay.queries.single().limit)
    }

    @Test
    fun `action reports unknown without inviting a blind retry`() {
        val (_, test) = setup(unit(), submission = UnitActionSubmission.Unknown(context))
        val response = execute(test, "unit action", mapOf("单位编号" to "209", "动作" to "clab0001"))
        assertEquals(ReplyStatus.REJECTED, response.status)
        assertTrue(response.text.contains("结果未知"))
        assertTrue(response.text.contains("不要重复提交"))
    }

    @Test
    fun `query failures map to actionable messages`() {
        val (_, test) = setup(result = UnitQueryResult.Rejected(UnitGameplayFailure.STALE_CONTEXT))
        val response = execute(test, "units", mapOf("页码" to "1"))
        assertEquals(ReplyStatus.REJECTED, response.status)
        assertTrue(response.text.contains("单位引用已过期"))
    }

    @Test
    fun `line formatting removes control characters and retains readable memory types`() {
        assertEquals("a b c", UnitFormatting.singleLine("a\nb\tc"))
        assertEquals("Number(1.5)", UnitFormatting.memory(UnitMemoryValue.Number(1.5)))
        assertEquals("Number(0)", UnitFormatting.memory(UnitMemoryValue.Number(0.0)))
        assertEquals("Bool(false)", UnitFormatting.memory(UnitMemoryValue.Bool(false)))
        assertEquals("Text(null)", UnitFormatting.memory(UnitMemoryValue.Text(null)))
        assertEquals("Unit(null)", UnitFormatting.memory(UnitMemoryValue.Unit(null)))
        assertEquals("Missing", UnitFormatting.memory(UnitMemoryValue.Missing))
        assertEquals("Unsupported(vector)", UnitFormatting.memory(UnitMemoryValue.Unsupported("vector")))
        assertTrue(UnitFormatting.clip("字".repeat(200)).endsWith("…"))
    }

    @Test
    fun `long memory output stays within chat frame limits`() {
        val values = (1..40).associate { index ->
            "field$index" to UnitMemoryValue.Text("value-$index-" + "x".repeat(20))
        }
        val (_, test) = setup(unit(memory = values))
        val response = execute(test, "unit show", mapOf("单位编号" to "209"))
        assertEquals(ReplyStatus.SUCCESS, response.status)
        val lines = response.text.lines()
        assertTrue(lines.size <= 12)
        val omitted = lines.first { "未展开" in it }
        assertTrue(Regex("另有 \\d+ 项未展开").containsMatchIn(omitted))
        assertTrue(lines.drop(1).all { it.length <= UnitFormatting.MAX_LINE_CODE_POINTS + 1 })
    }

    @Test
    fun `memory omission count is exact even when it breaks between lines`() {
        val entries = (1..40).map {
            "key$it" to UnitFormatting.memory(UnitMemoryValue.Text("value$it-" + "x".repeat(20)))
        }
        val lines = UnitFormatting.memoryLines("Memory：", entries, maxLines = 2, maxFields = 16)
        val shown = entries.count { (key, _) -> lines.any { key + "=" in it } }
        val omitted = Regex("另有 (\\d+) 项").find(lines.last())!!.groupValues[1].toInt()
        assertEquals(40, shown + omitted)
        assertEquals(2, lines.size)
    }
}
