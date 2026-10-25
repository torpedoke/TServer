package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CommandDiagnosticsTest {
    private val replies = mutableListOf<CommandMessage>()
    private val invocation = CommandInvocation(CommandSource.Console, null, CommandReply { replies += it })

    private fun dispatcher(
        registry: CommandRegistry,
        policy: CommandPermissionPolicy = CommandPermissionPolicy { _, _ -> true },
        limits: CommandLimits = CommandLimits(),
        guard: CommandExecutionGuard = CommandExecutionGuard { null },
    ) = CommandDispatcher(registry, policy, guard,
        CommandAdmissionPolicy { true }, limits)

    private fun execute(dispatcher: CommandDispatcher, text: String): CommandMessage {
        val immediate = dispatcher.submit(text, invocation)
        dispatcher.drain()
        return if (immediate.status == CommandStatus.ACCEPTED) replies.last() else immediate
    }

    private fun CommandMessage.caretColumn(): Int {
        val lines = text.lines()
        val inputIndex = lines.indexOfFirst { it.startsWith("输入（不含聊天前缀）：") }
        assertTrue(inputIndex >= 0, "缺少回显行：$text")
        val caret = lines.getOrNull(inputIndex + 1)
        assertNotNull(caret, "缺少箭头行：$text")
        val caretLine = caret!!
        assertTrue(caretLine.startsWith("."), "箭头行不能用会被聊天裁剪的前导空格：$caretLine")
        return caretLine.indexOf('↑')
    }

    private fun CommandMessage.inputLine(): String =
        text.lines().first { it.startsWith("输入（不含聊天前缀）：") }
            .removePrefix("输入（不含聊天前缀）：")

    @Test
    fun `missing argument reports position type example purpose and aligned caret`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("demo") {
            description = "演示命令"
            permission = "demo"
            examples("demo 1 文本")
            required("序号", CommandTypes.integer(1), purpose = "要处理的序号", example = "1")
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val message = execute(dispatcher(registry), "demo")
        assertEquals(CommandStatus.INVALID_ARGUMENT, message.status)
        assertTrue(message.text.contains("缺少参数：第 1 个参数「序号」"))
        assertTrue(message.text.contains("需：<序号:1 起的整数>"))
        assertTrue(message.text.contains("用途：要处理的序号"))
        assertTrue(message.text.contains("示例值：1"))
        assertTrue(message.text.contains("用法：demo <序号>"))
        assertTrue(message.text.contains("例：demo 1 文本"))
        assertEquals("demo", message.inputLine())
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）：") + CommandDiagnostics.displayWidth("demo"),
            message.caretColumn(),
        )
    }

    @Test
    fun `invalid value points at the offending token and keeps type and example`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("demo") {
            description = "演示命令"
            permission = "demo"
            examples("demo 2")
            required("页码", CommandTypes.integer(1), purpose = "目录页码", example = "2")
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val message = execute(dispatcher(registry), "demo abc")
        assertEquals(CommandStatus.INVALID_ARGUMENT, message.status)
        assertTrue(message.text.contains("参数 1「页码」的值「abc」无效"))
        assertTrue(message.text.contains("需：1 起的整数"))
        assertTrue(message.text.contains("示例值：2"))
        assertTrue(message.text.contains("例：demo 2"))
        assertEquals("demo abc", message.inputLine())
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）：") + CommandDiagnostics.displayWidth("demo "),
            message.caretColumn(),
        )
    }

    @Test
    fun `extra arguments point at the first surplus token`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("demo") {
            description = "演示命令"
            permission = "demo"
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val message = execute(dispatcher(registry), "demo extra value")
        assertEquals(CommandStatus.INVALID_ARGUMENT, message.status)
        assertTrue(message.text.contains("参数过多：第 2 个词「extra」多余"))
        assertTrue(message.text.contains("此命令不接受参数。"))
        assertTrue(message.text.contains("例：demo"))
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）：") + CommandDiagnostics.displayWidth("demo "),
            message.caretColumn(),
        )
    }

    @Test
    fun `unknown and missing subcommands list only permitted usages`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("map list") {
            description = "列出地图"
            permission = "map.list"
            examples("map list custom 2")
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        registry.register("tserver", command("map set") {
            description = "选择地图"
            permission = "map.set"
            examples("map set custom \"a.tmx\"")
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        var allowed = setOf("map.list")
        val policy = CommandPermissionPolicy { _, permission -> permission in allowed }

        val unknown = execute(dispatcher(registry, policy), "map xyz")
        assertEquals(CommandStatus.UNKNOWN_COMMAND, unknown.status)
        assertTrue(unknown.text.contains("未知子命令「xyz」：map"))
        assertTrue(unknown.text.contains("map list：列出地图"))
        assertFalse(unknown.text.contains("map set"))
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）：") + CommandDiagnostics.displayWidth("map "),
            unknown.caretColumn(),
        )

        val missing = execute(dispatcher(registry, policy), "map")
        assertEquals(CommandStatus.INVALID_ARGUMENT, missing.status)
        assertTrue(missing.text.contains("缺少子命令：map"))
        assertTrue(missing.text.contains("map list：列出地图"))
        assertFalse(missing.text.contains("map set"))
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）：") + CommandDiagnostics.displayWidth("map"),
            missing.caretColumn(),
        )

        allowed = setOf("map.list", "map.set")
        val both = execute(dispatcher(registry, policy), "map")
        assertTrue(both.text.contains("map list：列出地图"))
        assertTrue(both.text.contains("map set：选择地图"))
        assertTrue(both.text.contains("例：map list custom 2"))

        allowed = emptySet()
        val hidden = execute(dispatcher(registry, policy), "map xyz")
        assertEquals(CommandStatus.UNKNOWN_COMMAND, hidden.status)
        assertTrue(hidden.text.contains("未知命令「map」"))
        assertFalse(hidden.text.contains("map list"))
        assertFalse(hidden.text.contains("map set"))
    }

    @Test
    fun `unknown command lists visible commands without leaking denied ones`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("status") {
            description = "房间状态"
            permission = "room.view"
            examples("status")
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        registry.register("tserver", command("secret") {
            description = "内部命令"
            permission = "admin.secret"
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val policy = CommandPermissionPolicy { _, permission -> permission == "room.view" }
        val message = execute(dispatcher(registry, policy), "nope")
        assertEquals(CommandStatus.UNKNOWN_COMMAND, message.status)
        assertTrue(message.text.contains("未知命令「nope」"))
        assertTrue(message.text.contains("status：房间状态"))
        assertFalse(message.text.contains("secret"))
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）："),
            message.caretColumn(),
        )
    }

    @Test
    fun `permission and phase rejection stay ahead of argument diagnostics`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("demo") {
            description = "演示命令"
            permission = "demo"
            examples("demo 1")
            required("序号", CommandTypes.integer(1))
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val denied = execute(dispatcher(registry, policy = CommandPermissionPolicy { _, _ -> false }), "demo")
        assertEquals(CommandStatus.DENIED, denied.status)
        assertFalse(denied.text.contains("缺少参数"))
        assertFalse(denied.text.contains("用法："))

        val phase = execute(dispatcher(registry,
            guard = CommandExecutionGuard { CommandMessage(CommandStatus.DENIED, "该命令只能在战役室内使用。") }), "demo")
        assertEquals(CommandStatus.DENIED, phase.status)
        assertEquals("该命令只能在战役室内使用。", phase.text)
    }

    @Test
    fun `long diagnostics stay within line and frame budgets`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("help") {
            description = "命令帮助"
            permission = "help"
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        repeat(6) { index ->
            registry.register("tserver", command("long$index") {
                description = "很长的用途说明".repeat(20)
                permission = "long"
                execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
            })
        }
        val dispatcher = dispatcher(registry)
        val unknown = execute(dispatcher, "nope")
        val lines = unknown.text.lines()
        assertTrue(lines.size <= 11, "命令回执行数超过消息帧预算：${lines.size}")
        assertTrue(lines.all { CommandDiagnostics.displayWidth(it) <= 150 }, unknown.text)
        assertTrue(unknown.text.contains("…"))

        val long = execute(dispatcher, "nope" + "中".repeat(120))
        val longLines = long.text.lines()
        assertTrue(longLines.size <= 11)
        assertTrue(longLines.all { CommandDiagnostics.displayWidth(it) <= 150 }, long.text)
        assertTrue(long.caretColumn() > 0)
    }

    @Test
    fun `lexer errors keep the original position and never execute`() {
        val registry = CommandRegistry()
        var executions = 0
        registry.register("tserver", command("demo") {
            description = "演示命令"
            permission = "demo"
            execute { executions++; CommandMessage(CommandStatus.SUCCESS, "ok") }
        })

        val unclosed = execute(dispatcher(registry), "demo 'unfinished")
        assertEquals(CommandStatus.INVALID_ARGUMENT, unclosed.status)
        assertTrue(unclosed.text.contains("引号未闭合"))
        assertTrue(unclosed.text.contains("位置：第 6 个字符"))
        assertTrue(unclosed.text.contains("↑ 这里的引号没有结束"))
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）：") + CommandDiagnostics.displayWidth("demo "),
            unclosed.caretColumn(),
        )

        val escape = execute(dispatcher(registry), "demo \"bad\\q\"")
        assertTrue(escape.text.contains("无效转义"))
        assertEquals(CommandStatus.INVALID_ARGUMENT, escape.status)

        val limited = execute(dispatcher(registry, limits = CommandLimits(maxTokens = 2)), "demo a b")
        assertTrue(limited.text.contains("参数数量过多（最多 2 个）"))

        val empty = execute(dispatcher(registry), "   ")
        assertEquals(CommandStatus.INVALID_ARGUMENT, empty.status)
        assertTrue(empty.text.contains("命令为空"))

        val quotedEmpty = execute(dispatcher(registry), "''")
        assertEquals(CommandStatus.INVALID_ARGUMENT, quotedEmpty.status)
        assertTrue(quotedEmpty.text.contains("命令为空"))
        assertEquals(0, executions)
    }

    @Test
    fun `lexer keeps token offsets for quoted and wide character input`() {
        val tokens = CommandText.scan("  演示  'a b'", 8)
        assertEquals(listOf("演示", "a b"), tokens.map { it.text })
        assertEquals(2, tokens[0].start)
        assertEquals(4, tokens[0].end)
        assertEquals(6, tokens[1].start)
        assertEquals(11, tokens[1].end)
    }

    @Test
    fun `wide characters and surrounding whitespace keep the caret on the token`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("演示") {
            description = "宽字符命令"
            permission = "demo"
            required("序号", CommandTypes.integer(1), purpose = "序号")
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val missing = execute(dispatcher(registry), "  演示   ")
        assertEquals("演示", missing.inputLine())
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）：") + CommandDiagnostics.displayWidth("演示"),
            missing.caretColumn(),
        )
        assertEquals(4, CommandDiagnostics.displayWidth("演示"))
        assertEquals(10, CommandDiagnostics.displayWidth("输入（不含"))

        val invalid = execute(dispatcher(registry), "  演示   x  ")
        assertEquals("演示   x", invalid.inputLine())
        assertEquals(
            CommandDiagnostics.displayWidth("输入（不含聊天前缀）：") + CommandDiagnostics.displayWidth("演示   "),
            invalid.caretColumn(),
        )
    }

    @Test
    fun `choice values can opt into case insensitive matching`() {
        val registry = CommandRegistry()
        var selected = ""
        val type = CommandTypes.choices(mapOf("custom" to "CUSTOM", "skirmish" to "SKIRMISH"), ignoreCase = true)
        registry.register("tserver", command("pick") {
            permission = "pick"
            val value = required("类型", type)
            execute { context -> selected = context[value]; CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val dispatcher = dispatcher(registry)
        assertEquals(CommandStatus.ACCEPTED, dispatcher.submit("PICK CUSTOM", invocation).status)
        dispatcher.drain()
        assertEquals("CUSTOM", selected)
        assertThrows(IllegalArgumentException::class.java) {
            CommandTypes.choices(mapOf("a" to 1, "A" to 2), ignoreCase = true)
        }
    }
}
