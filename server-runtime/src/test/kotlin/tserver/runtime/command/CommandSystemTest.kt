package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CommandSystemTest {
    private val messages = mutableListOf<CommandMessage>()
    private val invocation = CommandInvocation(CommandSource.Console, null, CommandReply { messages += it })
    private fun dispatcher(registry: CommandRegistry, policy: CommandPermissionPolicy = CommandPermissionPolicy { _, _ -> true },
        limits: CommandLimits = CommandLimits(), guard: CommandExecutionGuard = CommandExecutionGuard { null }) =
        CommandDispatcher(registry, policy, guard, CommandAdmissionPolicy { true }, limits)

    @Test fun explicitCutSkipsFactAndParserSubmissionsAndDefersHandlerSubmissions() {
        val registry = CommandRegistry()
        val executed = mutableListOf<String>()
        lateinit var dispatcher: CommandDispatcher
        registry.register("custom", command("mark") {
            permission = "view"
            val label = required("label", CommandTypes.text)
            execute { context ->
                executed += context[label]
                if (context[label] == "before") dispatcher.submit("mark handler", invocation)
                CommandMessage(CommandStatus.SUCCESS, "done")
            }
        })
        registry.register("custom", command("captured") {
            permission = "view"
            val label = required("label", CommandArgumentType { text, _ ->
                dispatcher.submit("mark parser", invocation)
                ArgumentResult.Value(text)
            })
            execute { context -> executed += context[label]; CommandMessage(CommandStatus.SUCCESS, "done") }
        })
        dispatcher = dispatcher(registry)
        assertEquals(CommandStatus.ACCEPTED, dispatcher.submit("mark before", invocation).status)
        val boundary = dispatcher.captureBoundary()
        assertEquals(CommandStatus.ACCEPTED, dispatcher.submit("mark fact", invocation).status)
        assertEquals(CommandStatus.ACCEPTED, dispatcher.submitCaptured("captured input", invocation, boundary).status)

        assertEquals(2, dispatcher.drain(boundary))
        assertEquals(listOf("before", "input"), executed)
        assertEquals(3, dispatcher.drain())
        assertEquals(listOf("before", "input", "fact", "parser", "handler"), executed)
    }

    @Test fun explicitCutPreservesCapacityAndLimitWithRemainderAvailableToTheNextBoundary() {
        val registry = CommandRegistry()
        val executed = mutableListOf<String>()
        registry.register("custom", command("mark") {
            permission = "view"
            val label = required("label", CommandTypes.text)
            execute { context -> executed += context[label]; CommandMessage(CommandStatus.SUCCESS, "done") }
        })
        val dispatcher = dispatcher(registry, limits = CommandLimits(queueCapacity = 3, pendingPerSource = 3))
        dispatcher.submit("mark before", invocation)
        val boundary = dispatcher.captureBoundary()
        dispatcher.submit("mark callback", invocation)
        dispatcher.submitCaptured("mark captured", invocation, boundary)
        assertEquals(CommandStatus.BUSY, dispatcher.submit("mark overflow", invocation).status)
        assertEquals(1, dispatcher.drain(boundary, maxCommands = 1))
        assertEquals(listOf("before"), executed)
        assertEquals(CommandStatus.STALE, dispatcher.submitCaptured("mark reuse", invocation, boundary).status)
        assertThrows(IllegalStateException::class.java) { dispatcher.drain(boundary) }
        assertEquals(2, dispatcher.drain())
        assertEquals(listOf("before", "callback", "captured"), executed)
    }

    @Test fun rejectedCapturedTextCannotMakeAnUnrelatedCallbackEligible() {
        val registry = CommandRegistry()
        var calls = 0
        registry.register("custom", command("probe") {
            permission = "view"
            execute { calls++; CommandMessage(CommandStatus.SUCCESS, "done") }
        })
        val dispatcher = dispatcher(registry)
        val boundary = dispatcher.captureBoundary()
        dispatcher.submit("probe", invocation)
        assertNotEquals(CommandStatus.ACCEPTED, dispatcher.submitCaptured("missing-command", invocation, boundary).status)
        assertEquals(0, dispatcher.drain(boundary))
        assertEquals(0, calls)
        assertEquals(1, dispatcher.drain())
        assertEquals(1, calls)
    }

    @Test fun closingDuringSlicedDrainRepliesOnceToUnexecutedCommands() {
        val registry = CommandRegistry()
        var calls = 0
        lateinit var dispatcher: CommandDispatcher
        registry.register("custom", command("stop") {
            permission = "view"
            execute { calls++; dispatcher.close(); CommandMessage(CommandStatus.SUCCESS, "closed") }
        })
        dispatcher = dispatcher(registry)
        dispatcher.submit("stop", invocation)
        val boundary = dispatcher.captureBoundary()
        dispatcher.submit("stop", invocation)
        dispatcher.submitCaptured("stop", invocation, boundary)
        assertEquals(1, dispatcher.drain(boundary))
        assertEquals(1, calls)
        assertEquals(2, messages.count { it.status == CommandStatus.STALE })
        assertEquals(1, messages.count { it.status == CommandStatus.SUCCESS })
        assertEquals(0, dispatcher.drain())
    }

    @Test fun commandsEnqueuedByACommandWaitForTheNextBoundary() {
        val registry = CommandRegistry()
        lateinit var dispatcher: CommandDispatcher
        var calls = 0
        registry.register("custom", command("again") {
            permission = "view"
            execute {
                calls++
                if (calls == 1) dispatcher.submit("again", invocation)
                CommandMessage(CommandStatus.SUCCESS, "done")
            }
        })
        dispatcher = dispatcher(registry)
        dispatcher.submit("again", invocation)
        assertEquals(1, dispatcher.drain())
        assertEquals(1, calls)
        assertEquals(1, dispatcher.drain())
        assertEquals(2, calls)
    }

    @Test
    fun `typed arguments aliases namespace and generated usage share one definition`() {
        val registry = CommandRegistry()
        var result = ""
        val definition = command("kick") {
            text = "踢出玩家"
            aliases("踢出")
            permission = "room.kick"
            val target = required("玩家", CommandTypes.integer(1, 10))
            val reason = optional("原因", CommandTypes.text, remaining = true)
            execute { context ->
                result = "${context[target]}:${context[reason]}"
                CommandMessage(CommandStatus.SUCCESS, "完成")
            }
        }
        assertEquals(".kick <玩家> [原因…]", definition.usage("."))
        registry.register("tserver", definition)
        val dispatcher = dispatcher(registry)
        assertEquals(CommandStatus.ACCEPTED, dispatcher.submit("踢出 2 '恶意 刷屏' 多次", invocation).status)
        assertEquals("", result)
        dispatcher.drain()
        assertEquals("2:恶意 刷屏 多次", result)
        dispatcher.submit("TSERVER:KICK 3", invocation)
        dispatcher.drain()
        assertEquals("3:null", result)
        assertEquals(CommandStatus.INVALID_ARGUMENT, dispatcher.submit("kick 99", invocation).status)
    }

    @Test
    fun `strict lexer and longest prefix do not turn ordinary chat into commands`() {
        val prefixes = CommandPrefixes(listOf(".", "..", "/"))
        assertNull(prefixes.extract("start"))
        assertEquals("help", prefixes.extract("..help"))
        assertEquals("help", prefixes.extract("/help"))
        assertEquals(listOf("a", "", "b c", "d e", "C:\\maps"),
            CommandText.tokens("a '' 'b c' \"d e\" C:\\maps", 8))
        assertThrows(IllegalArgumentException::class.java) { CommandText.tokens("'broken", 8) }
        assertThrows(IllegalArgumentException::class.java) { CommandText.tokens("'bad\\q'", 8) }
        assertThrows(IllegalArgumentException::class.java) { CommandText.tokens("a b", 1) }
        assertThrows(IllegalArgumentException::class.java) { CommandPrefixes(listOf("")) }
    }

    @Test
    fun `registration is atomic and unloading invalidates queued handlers`() {
        val registry = CommandRegistry()
        var executions = 0
        fun definition() = command("status") {
            permission = "view"
            execute { executions++; CommandMessage(CommandStatus.SUCCESS, "ok") }
        }
        val registration = registry.register("first", definition())
        assertThrows(IllegalArgumentException::class.java) { registry.register("second", definition()) }
        val dispatcher = dispatcher(registry)
        dispatcher.submit("status", invocation)
        registration.close()
        registry.register("second", definition())
        dispatcher.drain()
        assertEquals(0, executions)
        assertEquals(CommandStatus.STALE, messages.last().status)
        assertEquals(1, registry.visible(invocation, CommandPermissionPolicy { _, _ -> true }).size)
    }

    @Test
    fun `permission and scope are checked again and input cannot choose server identity`() {
        var allowed = true
        var stale = false
        var parses = 0
        val registry = CommandRegistry()
        registry.register("tserver", command("map set") {
            permission = "map.set"
            required("地图", CommandArgumentType { text, _ -> parses++; ArgumentResult.Value(text) })
            execute { error("不能执行过期请求") }
        })
        val policy = CommandPermissionPolicy { _, _ -> allowed }
        val dispatcher = dispatcher(registry, policy, guard = CommandExecutionGuard {
            if (stale) CommandMessage(CommandStatus.STALE, "代次过期") else null
        })
        dispatcher.submit("map set trial", invocation)
        allowed = false
        dispatcher.drain()
        assertEquals(CommandStatus.DENIED, messages.last().status)
        assertEquals(CommandStatus.DENIED, dispatcher.submit("map set another", invocation).status)
        assertEquals(1, parses)
        assertTrue(registry.visible(invocation, policy).isEmpty())
        allowed = true
        dispatcher.submit("map set trial", invocation)
        stale = true
        dispatcher.drain()
        assertEquals(CommandStatus.STALE, messages.last().status)
    }

    @Test
    fun `bounded queue close and throwing handler preserve subsequent processing`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("test") {
            permission = "test"
            execute { throw IllegalStateException("private path") }
        })
        val dispatcher = dispatcher(registry, limits = CommandLimits(queueCapacity = 1, pendingPerSource = 1))
        assertEquals(CommandStatus.ACCEPTED, dispatcher.submit("test", invocation).status)
        assertEquals(CommandStatus.BUSY, dispatcher.submit("test", invocation).status)
        assertEquals(1, dispatcher.drain())
        assertEquals(CommandMessage(CommandStatus.FAILED, "命令执行失败"), messages.last())
        dispatcher.submit("test", invocation)
        dispatcher.close()
        assertEquals(CommandStatus.STALE, messages.last().status)
        assertEquals(0, dispatcher.drain())
        assertEquals(CommandStatus.STALE, dispatcher.submit("test", invocation).status)
    }

    @Test
    fun `invalid definition is rejected before registration`() {
        assertThrows(IllegalArgumentException::class.java) {
            command(".help") { permission = "help"; execute { CommandMessage(CommandStatus.SUCCESS, "ok") } }
        }
        assertThrows(IllegalArgumentException::class.java) {
            command("test") {
                permission = "test"
                optional("first", CommandTypes.text)
                required("second", CommandTypes.text)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            command("test") {
                permission = "test"
                required("rest", CommandTypes.text, remaining = true)
                optional("after", CommandTypes.text)
            }
        }
    }

    @Test
    fun `numeric types reject non finite and out of range input`() {
        val decimal = CommandTypes.decimal(0.0, 10.0)
        assertTrue(decimal.parse("NaN", invocation) is ArgumentResult.Invalid)
        assertTrue(decimal.parse("Infinity", invocation) is ArgumentResult.Invalid)
        assertTrue(decimal.parse("11", invocation) is ArgumentResult.Invalid)
        assertEquals(ArgumentResult.Value(2.5), decimal.parse("2.5", invocation))
        assertEquals(ArgumentResult.Value(true), CommandTypes.boolean.parse("TRUE", invocation))
    }

    @Test
    fun `admission refusal happens before argument parsing and failing replies are isolated`() {
        var parsed = false
        val registry = CommandRegistry()
        registry.register("tserver", command("test") {
            permission = "test"
            required("value", CommandArgumentType { value, _ -> parsed = true; ArgumentResult.Value(value) })
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val dispatcher = CommandDispatcher(registry, CommandPermissionPolicy { _, _ -> true },
            CommandExecutionGuard { null }, CommandAdmissionPolicy { false }, onError = {})
        val brokenReply = invocation.copy(reply = CommandReply { error("offline") })
        assertEquals(CommandStatus.BUSY, dispatcher.submit("test value", brokenReply).status)
        assertFalse(parsed)
    }

    @Test
    fun `acceptance is not emitted after execution and limiter has bounded source state`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("test") {
            permission = "test"
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val dispatcher = dispatcher(registry)
        dispatcher.submit("test", invocation)
        assertTrue(messages.isEmpty())
        dispatcher.drain()
        assertEquals(listOf(CommandMessage(CommandStatus.SUCCESS, "ok")), messages)
        var now = 0L
        val limiter = CommandRateLimit(requests = 1, windowNanos = 100, maxSources = 1, nanoTime = { now })
        assertTrue(limiter.allows(CommandSource.Console))
        assertFalse(limiter.allows(CommandSource.Console))
        val other = CommandSource.Player(tserver.game.PlayerId("other"))
        assertFalse(limiter.allows(other))
        now = 100
        assertTrue(limiter.allows(other))
    }
}
