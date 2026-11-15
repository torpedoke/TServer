package tserver.plugins.units

import tserver.api.CommandAccess
import tserver.api.CommandResponse
import tserver.api.Plugin
import tserver.api.PluginCommand
import tserver.api.PluginContext
import tserver.api.ReplyStatus
import tserver.api.RoomPhase
import tserver.api.TextArgument
import tserver.api.gameplay.PluginGameplay
import tserver.api.gameplay.UnitActionSubmission
import tserver.api.gameplay.UnitGameplayFailure
import tserver.api.gameplay.UnitQuery
import tserver.api.gameplay.UnitQueryResult
import tserver.api.gameplay.UnitView
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level

/**
 * 默认分发的只读单位查询与无参数 Mod action 提交插件。
 *
 * 全部命令使用独立DEBUG权限；默认仅控制台，测试服可显式授权当前房主。
 * 插件不持有引擎对象；每次调用都重新读取当前上下文，只使用宿主返回的不可变快照。
 */
class UnitCommandsPlugin : Plugin {
    private var gameplay: PluginGameplay? = null
    private var logger: java.util.logging.Logger? = null
    private val operationSequence = AtomicLong(0)
    private sealed interface ReadResult {
        data class Loaded(val snapshot: tserver.api.gameplay.UnitSnapshot) : ReadResult
        data class Failed(val message: String) : ReadResult
    }

    override fun onEnable(context: PluginContext) {
        gameplay = context.gameplay
        logger = context.logger
        operationSequence.set(0)
        val active = requireNotNull(gameplay)
        context.commands.register(PluginCommand(
            name = "unit rules",
            description = "只读：查看宿主行动准入规则及客户端拦截计数",
            access = CommandAccess.DEBUG,
            phases = setOf(RoomPhase.LOBBY, RoomPhase.IN_MATCH),
            aliases = listOf("行动规则"),
            examples = listOf("unit rules"),
        )) { showRules(active) }
        context.commands.register(PluginCommand(
            name = "units",
            description = "列出当前对局单位快照，每页 5 个",
            access = CommandAccess.DEBUG,
            phases = setOf(RoomPhase.IN_MATCH),
            aliases = listOf("单位列表"),
            arguments = listOf(TextArgument(
                name = "页码",
                optional = true,
                defaultValue = "1",
                type = tserver.api.TextArgumentType.POSITIVE_INTEGER,
                purpose = "从 1 开始的整数页码",
                example = "2",
            )),
            examples = listOf("units", "units 2"),
        )) { call -> listUnits(active, call.argument("页码")) }
        context.commands.register(PluginCommand(
            name = "unit show",
            description = "查看一个单位的类型、归属、位置、标签、Memory 与可用动作",
            access = CommandAccess.DEBUG,
            phases = setOf(RoomPhase.IN_MATCH),
            aliases = listOf("查看单位"),
            arguments = listOf(TextArgument(
                name = "单位编号",
                type = tserver.api.TextArgumentType.NON_NEGATIVE_INTEGER,
                purpose = "units 列表中显示的 long 单位 ID",
                example = "209",
            )),
            examples = listOf("unit show 209"),
        )) { call -> showUnit(active, call.argument("单位编号")) }
        context.commands.register(PluginCommand(
            name = "unit action",
            description = "对白名单内的单位提交一个无参数 Mod action",
            access = CommandAccess.DEBUG,
            phases = setOf(RoomPhase.IN_MATCH),
            aliases = listOf("单位动作"),
            arguments = listOf(
                TextArgument(
                    name = "单位编号",
                    type = tserver.api.TextArgumentType.NON_NEGATIVE_INTEGER,
                    purpose = "当前快照中的 long 单位 ID",
                    example = "209",
                ),
                TextArgument(
                    name = "动作",
                    purpose = "unit show 的「动作」行里列出的真实 ID",
                    example = "clab0001",
                ),
            ),
            examples = listOf("unit action 209 clab0001"),
        )) { call ->
            submitAction(active, call.argument("单位编号"), call.argument("动作"))
        }
    }

    override fun onDisable() {
        gameplay = null
        logger = null
    }

    private fun showRules(active: PluginGameplay): CommandResponse = when (val result = active.readActionRules()) {
        is tserver.api.gameplay.UnitActionRulesResult.Rejected -> rejected("行动规则读取失败：${result.reason}")
        is tserver.api.gameplay.UnitActionRulesResult.Available -> {
            val snapshot = result.snapshot
            val shown = snapshot.rules.take(32)
            val text = buildString {
                append("行动规则 revision=${snapshot.revision}（运行中冻结），共 ${snapshot.rules.size} 条")
                append("\n客户端主动命令：规则拒绝=${snapshot.deniedClientCommands}，校验失败=${snapshot.failedClientChecks}")
                for (rule in shown) {
                    append("\n${rule.typeKey}/${rule.actionSelector}：插件提交=")
                    append(if (rule.serverAllowed) "宿主已授权（仍需原版检查）" else "未授权")
                    append("，客户端=").append(if (rule.clientDenied) "拒绝" else "原版校验")
                    if (rule.clientDenied && rule.clientScope == tserver.api.gameplay.UnitActionClientScope.LEGACY_GLOBAL_ID)
                        append("（旧 c ID 全局保留）")
                }
                if (snapshot.rules.size > shown.size) append("\n其余 ${snapshot.rules.size - shown.size} 条请通过只读 API 查询。")
                append("\n不拦截 AI 或 Mod 内部转调；规则不代表效果回执。")
            }
            CommandResponse(ReplyStatus.SUCCESS, text)
        }
    }

    private fun listUnits(gameplay: PluginGameplay, rawPage: String?): CommandResponse {
        val page = rawPage?.toIntOrNull()
            ?: return rejected("页码必须是正整数，例如 units 2。")
        if (page < 1) return rejected("页码必须是正整数，例如 units 2。")
        val loaded = when (val result = read(gameplay, UnitQuery(limit = UnitQuery.MAX_LIMIT))) {
            is ReadResult.Loaded -> result.snapshot
            is ReadResult.Failed -> return rejected(result.message)
        }
        return listUnitsPage(loaded, page)
    }

    private fun listUnitsPage(snapshot: tserver.api.gameplay.UnitSnapshot, page: Int): CommandResponse {
        val units = snapshot.units.sortedBy { it.ref.id }
        val pages = maxOf(1, (units.size + UnitFormatting.PAGE_SIZE - 1) / UnitFormatting.PAGE_SIZE)
        if (page > pages) return rejected("页码超出范围：当前共 $pages 页。")

        val lines = mutableListOf<String>()
        lines += "单位列表 $page/$pages（共 ${units.size} 个，tick ${snapshot.tick}）"
        units.drop((page - 1) * UnitFormatting.PAGE_SIZE).take(UnitFormatting.PAGE_SIZE).forEach { unit ->
            lines += "#${unit.ref.id} ${unit.typeKey} | 槽位 ${UnitFormatting.slot(unit.ownerSlot)}" +
                " | 队伍 ${UnitFormatting.team(unit.team)} | HP ${UnitFormatting.number(unit.hp)}/" +
                "${UnitFormatting.number(unit.maxHp)} | ${unit.x}, ${unit.y}" +
                if (unit.dead) " | 已死亡" else ""
        }
        if (units.isEmpty()) lines += "当前没有可读单位。"
        lines += "查看详情：unit show <单位编号>"
        return success(lines)
    }

    private fun showUnit(gameplay: PluginGameplay, rawId: String?): CommandResponse {
        val id = rawId?.toLongOrNull()
            ?: return rejected("单位编号必须是非负整数。")
        if (id < 0) return rejected("单位编号必须是非负整数。")
        val snapshot = when (val result = read(gameplay, UnitQuery(
            unitId = id,
            includeDead = true,
            tags = true,
            memory = true,
            actions = true,
            limit = 1,
        ))) {
            is ReadResult.Loaded -> result.snapshot
            is ReadResult.Failed -> return rejected(result.message)
        }
        val unit = snapshot.units.firstOrNull { it.ref.id == id }
            ?: return rejected("找不到单位 #$id；请先运行 units，或单位已被引擎移除。")

        val head = mutableListOf<String>()
        head += "单位 #${unit.ref.id}（${unit.typeKey}）"
        head += "槽位 ${UnitFormatting.slot(unit.ownerSlot)}；队伍 ${UnitFormatting.team(unit.team)}；" +
            "HP ${UnitFormatting.number(unit.hp)}/${UnitFormatting.number(unit.maxHp)}；" +
            if (unit.dead) "已死亡" else "存活"
        head += "位置 ${UnitFormatting.number(unit.x)},${UnitFormatting.number(unit.y)}；" +
            "tick ${snapshot.tick}；gen ${unit.ref.context.generation}/epoch ${unit.ref.context.epoch}"
        head += "实例标签：${UnitFormatting.values(unit.instanceTags)}"
        head += "声明标签：${UnitFormatting.values(unit.declaredTags)}"
        val memoryLines = mutableListOf<String>()
        val memory = unit.memory
        when {
            memory == null -> memoryLines += "Memory：未采样"
            memory.isEmpty() -> memoryLines += "Memory：无"
            else -> {
                val entries = memory.entries.sortedBy { it.key }
                    .map { it.key to UnitFormatting.memory(it.value) }
                // 一帧标题 + 至多两帧 Memory；动作和提交提示必须保留。
                memoryLines += UnitFormatting.memoryLines("Memory（${entries.size} 项）：", entries, maxLines = 2, maxFields = 16)
            }
        }
        val tail = mutableListOf<String>()
        val actions = unit.actionIds
        tail += "动作：${UnitFormatting.values(actions)}"
        if (!actions.isNullOrEmpty()) tail += "提交：unit action ${unit.ref.id} <动作ID>"
        return success(head + memoryLines + tail)
    }

    private fun submitAction(gameplay: PluginGameplay, rawId: String?, rawAction: String?): CommandResponse {
        val id = rawId?.toLongOrNull()
            ?: return rejected("单位编号必须是非负整数。")
        if (id < 0) return rejected("单位编号必须是非负整数。")
        val actionId = rawAction?.trim().orEmpty()
        if (actionId.isBlank() || actionId.length > 135 || actionId.any { Character.isISOControl(it) }) {
            return rejected("动作选择器无效；使用 unit show 的原生 ID，或 action:配置行动名称。")
        }
        val snapshot = when (val result = read(gameplay, UnitQuery(
            unitId = id,
            actions = true,
            limit = 1,
        ))) {
            is ReadResult.Loaded -> result.snapshot
            is ReadResult.Failed -> return rejected(result.message)
        }
        val unit = snapshot.units.firstOrNull { it.ref.id == id }
            ?: return rejected("找不到存活单位 #$id；请先运行 units 和 unit show。")
        val actions = unit.actionIds
        if (actions == null) return rejected("该单位没有返回动作采样，当前不能提交。")
        // Named selectors are resolved and authorized only by the core on the game thread.
        if (!actionId.startsWith("action:") && actionId !in actions) {
            val available = if (actions.isEmpty()) "当前没有可用动作" else "可用动作：" + actions.joinToString(", ")
            return rejected("动作 $actionId 不在宿主白名单，或当前单位不可执行；$available。")
        }

        val operationId = nextOperationId()
        val result = gameplay.submit(operationId, unit.ref, actionId)
        logger?.info("unit action unit=#${unit.ref.id} action=$actionId operationId=$operationId result=$result")
        return when (result) {
            is UnitActionSubmission.Queued -> CommandResponse(ReplyStatus.ACCEPTED,
                "已提交 #${unit.ref.id} 的 $actionId；operationId=$operationId；目标 tick ${result.targetTick}。" +
                    "这只表示进入官方锁步队列，不代表客户端已执行。")
            is UnitActionSubmission.Unknown -> {
                logger?.warning("unit action result is unknown: unit=#${unit.ref.id} action=$actionId operationId=$operationId")
                CommandResponse(ReplyStatus.REJECTED,
                    "提交结果未知，可能已经入队；operationId=$operationId。不要重复提交，先运行 " +
                        "unit show ${unit.ref.id} 检查 Memory 或回执。")
            }
            is UnitActionSubmission.Rejected -> CommandResponse(ReplyStatus.REJECTED,
                failureText(result.reason, operationId, unit.ref.id, actionId))
        }
    }

    private fun read(gameplay: PluginGameplay, query: UnitQuery): ReadResult {
        return when (val result = gameplay.readUnits(query)) {
            is UnitQueryResult.Available -> ReadResult.Loaded(result.snapshot)
            is UnitQueryResult.Rejected -> {
                logger?.log(Level.FINE, "unit query rejected: ${result.reason}")
                ReadResult.Failed(failureText(result.reason))
            }
        }
    }

    private fun nextOperationId(): String =
        "unit-" + UUID.randomUUID().toString().replace("-", "") + "-" + operationSequence.incrementAndGet()

    private fun success(lines: List<String>): CommandResponse =
        CommandResponse(ReplyStatus.SUCCESS, lines.map(UnitFormatting::line).joinToString("\n"))

    private fun rejected(message: String): CommandResponse = CommandResponse(ReplyStatus.REJECTED, message)

    private fun failureText(
        reason: UnitGameplayFailure,
        operationId: String? = null,
        unitId: Long? = null,
        actionId: String? = null,
    ): String {
        val subject = if (operationId == null) "读取单位失败" else "提交失败"
        val detail = when (reason) {
            UnitGameplayFailure.UNSUPPORTED -> "当前宿主或引擎没有提供单位能力。"
            UnitGameplayFailure.NOT_READY -> "当前不在对局内，或正在执行返厅/结束流程。"
            UnitGameplayFailure.STALE_CONTEXT -> "单位引用已过期（resync、返厅或新局）；请重新运行 units 和 unit show。"
            UnitGameplayFailure.INVALID_ARGUMENT -> "参数无效。"
            UnitGameplayFailure.NOT_FOUND -> "单位或动作已不存在。"
            UnitGameplayFailure.ACTION_UNAVAILABLE -> "该动作当前不可用。"
            UnitGameplayFailure.LIMIT_EXCEEDED -> "匹配单位数超过 ${UnitQuery.MAX_LIMIT} 个，当前无法完整采样。"
            UnitGameplayFailure.ENGINE_FAILURE -> "引擎处理失败；结果可能不确定，请检查日志。"
            UnitGameplayFailure.OWNER_CLOSED -> "插件已停用或宿主已关闭。"
            UnitGameplayFailure.WRONG_THREAD -> "调用不在宿主线程，已拒绝。"
            UnitGameplayFailure.DUPLICATE_OPERATION -> "operationId 已被使用，未再次提交。"
            UnitGameplayFailure.LEDGER_FULL -> "本插件租约的 operationId 账本已满；重启或重新加载插件后才能继续写入。"
            UnitGameplayFailure.NOT_AUTHORIZED -> "宿主白名单未授权该单位类型与动作。"
            UnitGameplayFailure.BUDGET_EXCEEDED -> "查询扫描、扩展字段、文本或耗时预算已超限，请缩小查询范围。"
            UnitGameplayFailure.RATE_LIMITED -> "单位查询过于频繁，请稍后再试。"
        }
        val context = if (operationId == null) "" else
            "（operationId=$operationId" +
                (unitId?.let { "，单位 #$it" } ?: "") +
                (actionId?.let { "，动作 $it" } ?: "") + "）"
        return "$subject：$detail$context"
    }
}
