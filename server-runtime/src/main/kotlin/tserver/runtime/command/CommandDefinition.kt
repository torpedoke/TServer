package tserver.runtime.command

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
    val arguments: List<CommandArgument<*>>,
    internal val execute: (CommandContext) -> CommandMessage,
) {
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
    private val aliases = mutableListOf<String>()
    private val arguments = mutableListOf<CommandArgument<*>>()
    private var handler: ((CommandContext) -> CommandMessage)? = null

    fun aliases(vararg names: String) { aliases.addAll(names) }
    fun <T> required(name: String, type: CommandArgumentType<T>, remaining: Boolean = false): CommandArgument<T> =
        add(CommandArgument(name, type, false, remaining) { error("缺少必填参数") })

    fun <T> optional(name: String, type: CommandArgumentType<T>, remaining: Boolean = false): CommandArgument<T?> {
        val nullable = CommandArgumentType<T?> { value, source -> type.parse(value, source) }
        return add(CommandArgument(name, nullable, true, remaining) { null })
    }

    fun <T> optional(name: String, type: CommandArgumentType<T>, default: T): CommandArgument<T> =
        add(CommandArgument(name, type, true, false) { default })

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
        commandPath(name)
        aliases.forEach(::commandPath)
        return CommandDefinition(name, text, description, aliases.toList(), permission, arguments.toList(),
            requireNotNull(handler) { "缺少执行器" })
    }
}

fun command(name: String, definition: CommandBuilder.() -> Unit): CommandDefinition =
    CommandBuilder(name).apply(definition).build()
