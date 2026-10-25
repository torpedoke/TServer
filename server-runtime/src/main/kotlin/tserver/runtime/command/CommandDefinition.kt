package tserver.runtime.command

import java.util.Collections
import java.util.Locale

internal fun commandPath(raw: String): List<String> {
    val words = raw.trim().split(Regex("\\s+"))
    require(words.isNotEmpty() && words.all { word ->
        word.isNotEmpty() && word.first().isLetterOrDigit() &&
            word.all { it.isLetterOrDigit() || it == '_' || it == '-' }
    }) { "命令名无效" }
    return words.map { it.lowercase(Locale.ROOT) }
}

class CommandDefinition internal constructor(
    val name: String,
    val text: String,
    val description: String,
    val aliases: List<String>,
    val permission: String,
    val domain: CommandDomain,
    val sources: Set<CommandSourceKind>,
    val arguments: List<CommandArgument<*>>,
    val examples: List<String>,
    val phases: Set<tserver.game.EnginePhase>,
    /** 控制帮助可见性，并在接收与执行时复查；不替代权限/会话校验。 */
    val available: () -> Boolean,
    internal val execute: (CommandContext) -> CommandMessage,
) {
    fun accepts(source: CommandSource): Boolean = source.kind in sources

    /** 可见性谓词异常按不可用处理，避免把异常带入命令循环。 */
    internal fun isAvailable(): Boolean = try { available() } catch (_: Exception) { false }

    fun usage(prefix: String = ""): String = buildString {
        append(prefix).append(name)
        arguments.forEach {
            append(' ').append(if (it.optional) '[' else '<').append(it.name)
            if (it.remaining) append("…")
            append(if (it.optional) ']' else '>')
        }
    }
}

class CommandBuilder internal constructor(private val name: String) {
    var text: String = name
    var description: String = ""
    var permission: String = ""
    var domain: CommandDomain = CommandDomain.ROOM
    var sources: Set<CommandSourceKind> = setOf(CommandSourceKind.CONSOLE, CommandSourceKind.PLAYER)
    var phases: Set<tserver.game.EnginePhase> = emptySet()
    var available: () -> Boolean = { true }
    private val aliases = mutableListOf<String>()
    private val arguments = mutableListOf<CommandArgument<*>>()
    private val exampleLines = mutableListOf<String>()
    private var handler: ((CommandContext) -> CommandMessage)? = null

    fun aliases(vararg names: String) { aliases.addAll(names) }
    fun examples(vararg lines: String) { exampleLines.addAll(lines.map { it.trim() }) }
    fun example(line: String) = examples(line)

    fun <T> required(
        name: String,
        type: CommandArgumentType<T>,
        remaining: Boolean = false,
        purpose: String? = null,
        example: String? = null,
    ): CommandArgument<T> =
        add(CommandArgument(name, type, false, remaining, { error("缺少必填参数") }, purpose, example))

    fun <T> optional(
        name: String,
        type: CommandArgumentType<T>,
        remaining: Boolean = false,
        purpose: String? = null,
        example: String? = null,
    ): CommandArgument<T?> {
        val nullable = object : CommandArgumentType<T?> {
            override fun parse(text: String, invocation: CommandInvocation) = type.parse(text, invocation)
            override val label get() = type.label
            override val example get() = type.example
        }
        return add(CommandArgument(name, nullable, true, remaining, { null }, purpose, example))
    }

    fun <T> optional(
        name: String,
        type: CommandArgumentType<T>,
        default: T,
        purpose: String? = null,
        example: String? = null,
    ): CommandArgument<T> =
        add(CommandArgument(name, type, true, false, { default }, purpose, example))

    private fun <T> add(argument: CommandArgument<T>): CommandArgument<T> {
        require(argument.name.isNotBlank() && argument.name.none { it.isISOControl() || it in "<>[]" })
        require(arguments.none { it.name == argument.name }) { "参数重名" }
        require(arguments.none { it.remaining }) { "剩余文本必须放最后" }
        require(argument.optional || arguments.none { it.optional }) { "必填参数不能位于可选参数后" }
        arguments += argument
        return argument
    }

    fun execute(handler: (CommandContext) -> CommandMessage) {
        check(this.handler == null) { "重复定义执行器" }
        this.handler = handler
    }

    internal fun build(): CommandDefinition {
        require(permission.isNotBlank()) { "必须显式声明权限" }
        val declaredSources = Collections.unmodifiableSet(sources.toSet())
        require(declaredSources.isNotEmpty()) { "必须至少声明一个命令来源" }
        commandPath(name)
        aliases.forEach(::commandPath)
        require(exampleLines.all { it.isNotBlank() && it.none { ch -> ch.isISOControl() } }) { "命令示例无效" }
        return CommandDefinition(
            name,
            text,
            description,
            aliases.toList(),
            permission,
            domain,
            declaredSources,
            arguments.toList(),
            exampleLines.toList(),
            phases.toSet(),
            available,
            requireNotNull(handler) { "缺少执行器" },
        )
    }
}

fun command(name: String, definition: CommandBuilder.() -> Unit): CommandDefinition =
    CommandBuilder(name).apply(definition).build()
