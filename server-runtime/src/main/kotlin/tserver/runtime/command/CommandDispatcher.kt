package tserver.runtime.command

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

data class CommandLimits(
    val maxTextLength: Int = 1024,
    val maxTokens: Int = 32,
    val queueCapacity: Int = 128,
    val pendingPerSource: Int = 8,
) {
    init { require(maxTextLength > 0 && maxTokens > 0 && queueCapacity > 0 && pendingPerSource > 0) }
}

/** 外部可注入按时间的来源限流；即使拒绝也不能改变游戏状态。 */
fun interface CommandAdmissionPolicy { fun allows(source: CommandSource): Boolean }

/** 网络/输入线程可提交，只有唯一 runtime 编排器调用 drain；处理器不得阻塞。 */
class CommandDispatcher(
    private val registry: CommandRegistry,
    private val permissions: CommandPermissionPolicy,
    private val guard: CommandExecutionGuard,
    private val admission: CommandAdmissionPolicy,
    private val limits: CommandLimits = CommandLimits(),
    private val onError: (Exception) -> Unit = {
        java.util.logging.Logger.getLogger(CommandDispatcher::class.java.name)
            .log(java.util.logging.Level.WARNING, "命令系统异常", it)
    },
) : AutoCloseable {
    private data class Pending(
        val entry: RegisteredCommand,
        val context: CommandContext,
    )
    private val queue = ArrayDeque<Pending>()
    private val draining = AtomicBoolean(false)
    private var closed = false

    /** ACCEPTED 只作为同步返回值；失败和实际执行结果定向回复，避免结果早于接收提示。 */
    fun submit(text: String, invocation: CommandInvocation): CommandMessage {
        val response = try { prepare(text, invocation) } catch (error: Exception) {
            report(error)
            CommandMessage(CommandStatus.FAILED, "命令处理失败")
        }
        if (response.status != CommandStatus.ACCEPTED) reply(invocation, response)
        return response
    }

    private fun prepare(text: String, invocation: CommandInvocation): CommandMessage {
        synchronized(queue) {
            if (closed) return CommandMessage(CommandStatus.STALE, "命令系统已关闭")
            if (queue.size >= limits.queueCapacity || queue.count {
                    it.context.invocation.source.key == invocation.source.key
                } >= limits.pendingPerSource) return CommandMessage(CommandStatus.BUSY, "命令队列已满")
        }
        if (text.length > limits.maxTextLength || text.any { it.isISOControl() && it != '\t' }) {
            return CommandMessage(CommandStatus.INVALID_ARGUMENT, "命令过长或包含控制字符")
        }
        if (!admission.allows(invocation.source)) return CommandMessage(CommandStatus.BUSY, "请求过于频繁")
        val tokens = try { CommandText.tokens(text, limits.maxTokens) } catch (error: IllegalArgumentException) {
            return CommandMessage(CommandStatus.INVALID_ARGUMENT, error.message ?: "输入无效")
        }
        val resolved = registry.resolve(tokens) ?: return CommandMessage(CommandStatus.UNKNOWN_COMMAND, "未知命令")
        val (entry, consumed) = resolved
        if (!permissions.allows(invocation, entry.definition.permission)) {
            return CommandMessage(CommandStatus.DENIED, "没有执行此命令的权限")
        }
        guard.rejection(invocation)?.let { return it }
        val values = mutableMapOf<CommandArgument<*>, Any?>()
        var index = consumed
        fun invalid(message: String) = CommandMessage(CommandStatus.INVALID_ARGUMENT,
            "$message；用法：${entry.definition.usage()}")
        for (argument in entry.definition.arguments) {
            if (index == tokens.size) {
                if (!argument.optional) return invalid("缺少参数：${argument.name}")
                values[argument] = argument.missing()
                continue
            }
            val raw = if (argument.remaining) tokens.drop(index).joinToString(" ") else tokens[index]
            index = if (argument.remaining) tokens.size else index + 1
            when (val parsed = argument.type.parse(raw, invocation)) {
                is ArgumentResult.Invalid -> return invalid("${argument.name}：${parsed.message}")
                is ArgumentResult.Value -> values[argument] = parsed.value
            }
        }
        if (index != tokens.size) return invalid("参数过多")
        synchronized(queue) {
            if (closed || !entry.active.get()) return CommandMessage(CommandStatus.STALE, "命令已失效")
            if (queue.size >= limits.queueCapacity || queue.count {
                    it.context.invocation.source.key == invocation.source.key
                } >= limits.pendingPerSource) return CommandMessage(CommandStatus.BUSY, "命令队列已满")
            queue.addLast(Pending(entry, CommandContext(invocation, values.toMap())))
        }
        return CommandMessage(CommandStatus.ACCEPTED, "请求已接收")
    }

    /** 单次处理数量有上限，避免持续输入饿死会话循环。 */
    fun drain(maxCommands: Int = 16): Int {
        require(maxCommands > 0)
        check(draining.compareAndSet(false, true)) { "不能并发或递归执行命令队列" }
        var count = 0
        try {
            repeat(maxCommands) {
                val pending = synchronized(queue) { queue.pollFirst() } ?: return count
                val invocation = pending.context.invocation
                val result = try {
                    when {
                        !pending.entry.active.get() -> CommandMessage(CommandStatus.STALE, "命令已注销")
                        !permissions.allows(invocation, pending.entry.definition.permission) ->
                            CommandMessage(CommandStatus.DENIED, "执行权限已失效")
                        else -> guard.rejection(invocation) ?: pending.entry.definition.execute(pending.context)
                    }
                } catch (error: Exception) {
                    report(error)
                    CommandMessage(CommandStatus.FAILED, "命令执行失败")
                }
                reply(invocation, result)
                count++
            }
        } finally { draining.set(false) }
        return count
    }

    private fun report(error: Exception) { try { onError(error) } catch (_: Exception) { } }
    private fun reply(invocation: CommandInvocation, message: CommandMessage) {
        try { invocation.reply.send(message) } catch (error: Exception) { report(error) }
    }

    override fun close() {
        val abandoned = synchronized(queue) {
            closed = true
            queue.toList().also { queue.clear() }
        }
        abandoned.forEach { reply(it.context.invocation, CommandMessage(CommandStatus.STALE, "命令系统已关闭")) }
    }
}
