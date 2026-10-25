package tserver.runtime.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.game.PlayerId

class CommandDeclarationTest {
    private val messages = mutableListOf<CommandMessage>()

    private fun invocation(
        source: CommandSource,
        replies: MutableList<CommandMessage> = messages,
    ) = CommandInvocation(source, null, CommandReply { replies += it })

    private fun dispatcher(
        registry: CommandRegistry,
        policy: CommandPermissionPolicy = CommandPermissionPolicy { _, _ -> true },
        guard: CommandExecutionGuard = CommandExecutionGuard { null },
    ) = CommandDispatcher(registry, policy, guard, CommandAdmissionPolicy { true })

    @Test
    fun `domain and source defaults preserve existing command compatibility`() {
        val registry = CommandRegistry()
        var executions = 0
        val definition = command("status") {
            permission = "status"
            execute { executions++; CommandMessage(CommandStatus.SUCCESS, "ok") }
        }

        assertEquals(CommandDomain.ROOM, definition.domain)
        assertEquals(setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER), definition.sources)
        assertTrue(definition.accepts(CommandSource.Console))
        assertTrue(definition.accepts(CommandSource.Player(PlayerId("guest"))))

        registry.register("tserver", definition)
        val dispatcher = dispatcher(registry)
        assertEquals(CommandStatus.ACCEPTED, dispatcher.submit("status", invocation(CommandSource.Console)).status)
        dispatcher.drain()
        assertEquals(
            CommandStatus.ACCEPTED,
            dispatcher.submit("status", invocation(CommandSource.Player(PlayerId("guest")))).status,
        )
        dispatcher.drain()
        assertEquals(2, executions)
    }

    @Test
    fun `disallowed source is rejected before argument parsing`() {
        var parses = 0
        var executions = 0
        val registry = CommandRegistry()
        registry.register("tserver", command("player-only") {
            permission = "player.only"
            sources = setOf(CommandSourceKind.PLAYER)
            required("value", CommandArgumentType { text, _ ->
                parses++
                ArgumentResult.Value(text)
            })
            execute { executions++; CommandMessage(CommandStatus.SUCCESS, "ok") }
        })

        val dispatcher = dispatcher(registry)
        val response = dispatcher.submit("player-only value", invocation(CommandSource.Console))

        assertEquals(CommandStatus.DENIED, response.status)
        assertEquals("当前来源不能执行此命令", response.text)
        assertEquals(0, parses)
        assertEquals(0, dispatcher.drain())
        assertEquals(0, executions)
    }

    @Test
    fun `source filtering hides commands even when permission policy allows everything`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("console-only") {
            permission = "console.only"
            sources = setOf(CommandSourceKind.CONSOLE)
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        registry.register("tserver", command("player-only") {
            permission = "player.only"
            sources = setOf(CommandSourceKind.PLAYER)
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val policy = CommandPermissionPolicy { _, _ -> true }
        val console = invocation(CommandSource.Console)
        val player = invocation(CommandSource.Player(PlayerId("guest")))

        assertEquals(listOf("console-only"), registry.visible(console, policy).map { it.name })
        assertEquals(listOf("console-only"), registry.visibleEntries(console, policy).map { it.definition.name })
        assertEquals(listOf("player-only"), registry.visible(player, policy).map { it.name })
        assertEquals(listOf("player-only"), registry.visibleEntries(player, policy).map { it.definition.name })
    }

    @Test
    fun `unavailable definitions are hidden guarded and never throw into dispatch`() {
        val registry = CommandRegistry()
        var available = true
        var executions = 0
        registry.register("tserver", command("conditional") {
            permission = "conditional"
            this.available = { available }
            execute { executions++; CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        var throwing = false
        registry.register("tserver", command("faulty") {
            permission = "faulty"
            this.available = { if (throwing) error("test availability failure") else true }
            execute { executions++; CommandMessage(CommandStatus.SUCCESS, "ok") }
        })
        val dispatcher = dispatcher(registry)
        val console = invocation(CommandSource.Console)
        available = false
        assertEquals(listOf("faulty"),
            registry.visible(console, CommandPermissionPolicy { _, _ -> true }).map { it.name })
        val denied = dispatcher.submit("conditional", console)
        assertEquals(CommandStatus.DENIED, denied.status)
        assertEquals("此命令当前不可用", denied.text)
        assertEquals(0, executions)

        throwing = true
        assertEquals(CommandStatus.DENIED, dispatcher.submit("faulty", console).status)
        assertEquals(0, executions)
    }

    @Test
    fun `queued command keeps its immutable source and declaration snapshot`() {
        var executions = 0
        var observedSource: CommandSource? = null
        val declaredSources = mutableSetOf(CommandSourceKind.PLAYER)
        val registry = CommandRegistry()
        registry.register("tserver", command("player-only") {
            permission = "player.only"
            sources = declaredSources
            execute { context ->
                executions++
                observedSource = context.invocation.source
                CommandMessage(CommandStatus.SUCCESS, "ok")
            }
        })
        val dispatcher = dispatcher(registry)
        val player = invocation(CommandSource.Player(PlayerId("guest")))

        assertEquals(CommandStatus.ACCEPTED, dispatcher.submit("player-only", player).status)
        declaredSources += CommandSourceKind.CONSOLE
        assertEquals(
            CommandStatus.DENIED,
            dispatcher.submit("player-only", invocation(CommandSource.Console)).status,
        )
        assertEquals(1, dispatcher.drain())

        assertEquals(CommandStatus.SUCCESS, messages.last().status)
        assertEquals(1, executions)
        assertEquals(CommandSource.Player(PlayerId("guest")), observedSource)
    }

    @Test
    fun `permission remains an independent check for an allowed source`() {
        val registry = CommandRegistry()
        registry.register("tserver", command("player-only") {
            permission = "player.only"
            sources = setOf(CommandSourceKind.PLAYER)
            execute { error("must not execute") }
        })
        val policy = CommandPermissionPolicy { _, _ -> false }
        val player = invocation(CommandSource.Player(PlayerId("guest")))
        val dispatcher = dispatcher(registry, policy)

        assertEquals(CommandStatus.DENIED, dispatcher.submit("player-only", player).status)
        assertEquals("没有执行此命令的权限", messages.last().text)
        assertTrue(registry.visible(player, policy).isEmpty())
    }

    @Test
    fun `empty source set is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            command("no-source") {
                permission = "no.source"
                sources = emptySet()
                execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
            }
        }
    }

    @Test
    fun `definition keeps a copy of caller supplied sources`() {
        val declaredSources = mutableSetOf(CommandSourceKind.PLAYER)
        val definition = command("player-only") {
            permission = "player.only"
            sources = declaredSources
            execute { CommandMessage(CommandStatus.SUCCESS, "ok") }
        }

        declaredSources += CommandSourceKind.CONSOLE
        declaredSources.clear()

        assertEquals(setOf(CommandSourceKind.PLAYER), definition.sources)
        assertFalse(definition.accepts(CommandSource.Console))
        assertTrue(definition.accepts(CommandSource.Player(PlayerId("guest"))))
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (definition.sources as MutableSet<CommandSourceKind>).clear()
        }
    }

}
