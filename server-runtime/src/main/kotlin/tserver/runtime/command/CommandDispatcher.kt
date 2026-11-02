package tserver.runtime.command

import java.util.ArrayDeque
import java.util.Locale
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
    /** A queue cut plus explicitly admitted captured inputs; guarded by the queue lock. */
    internal class Boundary internal constructor(
        internal val owner: CommandDispatcher,
        internal val acceptedThrough: Long,
    ) {
        internal var drained = false
    }

    private data class Pending(
        val entry: RegisteredCommand,
        val context: CommandContext,
        val sequence: Long,
        val boundary: Boundary?,
    )
    private val queue = ArrayDeque<Pending>()
    private val draining = AtomicBoolean(false)
    private var closed = false
    private var acceptedSequence = 0L

    /** ACCEPTED 只作为同步返回值；失败和实际执行结果定向回复，避免结果早于接收提示。 */
    fun submit(text: String, invocation: CommandInvocation): CommandMessage = submit(text, invocation, null)

    /** Only the host's previously captured text may join this cut after fact/policy callbacks. */
    internal fun submitCaptured(text: String, invocation: CommandInvocation, boundary: Boundary): CommandMessage =
        submit(text, invocation, boundary)

    private fun submit(text: String, invocation: CommandInvocation, boundary: Boundary?): CommandMessage {
        val response = try { prepare(text, invocation, boundary) } catch (error: Exception) {
            report(error)
            CommandMessage(CommandStatus.FAILED, "命令处理失败")
        }
        if (response.status != CommandStatus.ACCEPTED) reply(invocation, response)
        return response
    }

    private fun prepare(text: String, invocation: CommandInvocation, boundary: Boundary?): CommandMessage {
        synchronized(queue) {
            if (closed) return CommandMessage(CommandStatus.STALE, "命令系统已关闭")
            if (boundary != null && (boundary.owner !== this || boundary.drained))
                return CommandMessage(CommandStatus.STALE, "命令输入边界已失效")
            if (queue.size >= limits.queueCapacity || queue.count {
                    it.context.invocation.source.key == invocation.source.key
                } >= limits.pendingPerSource) return CommandMessage(CommandStatus.BUSY, "命令队列已满")
        }
        if (text.length > limits.maxTextLength || text.any { it.isISOControl() && it != '\t' }) {
            return CommandMessage(CommandStatus.INVALID_ARGUMENT, "命令过长或包含控制字符")
        }
        if (!admission.allows(invocation.source)) return CommandMessage(CommandStatus.BUSY, "请求过于频繁")
        val scanned = try { CommandText.scan(text, limits.maxTokens) } catch (error: CommandTextException) {
            return CommandDiagnostics.lexical(text, error)
        }
        val tokens = scanned.map { it.text }
        if (tokens.isEmpty() || tokens.first().isEmpty()) {
            return CommandDiagnostics.emptyCommand(registry.visible(invocation, permissions)
                .filter { guard.rejection(invocation, it) == null })
        }
        val resolved = registry.resolve(tokens)
            ?: return registry.resolveUnavailable(tokens, invocation, permissions)?.let {
                CommandMessage(CommandStatus.DENIED, "${it.name}当前不可用，请使用 help 查看可用命令")
            } ?: diagnoseUnknown(text, scanned, invocation)
        val (entry, consumed) = resolved
        // 顺序：来源 -> guard（会话/代次与阶段）-> available -> permission -> 参数。
        if (!entry.definition.accepts(invocation.source)) {
            return CommandMessage(CommandStatus.DENIED, "当前来源不能执行此命令")
        }
        guard.rejection(invocation, entry.definition)?.let { return it }
        if (!entry.definition.isAvailable()) return CommandMessage(CommandStatus.DENIED, "此命令当前不可用")
        if (!permissions.allows(invocation, entry.definition.permission)) {
            return CommandMessage(CommandStatus.DENIED, "没有执行此命令的权限")
        }
        val values = mutableMapOf<CommandArgument<*>, Any?>()
        var index = consumed
        for ((argumentIndex, argument) in entry.definition.arguments.withIndex()) {
            if (index == tokens.size) {
                if (!argument.optional) {
                    return CommandDiagnostics.missingArgument(text, entry.definition, argumentIndex, argument)
                }
                values[argument] = argument.missing()
                continue
            }
            val tokenIndex = index
            val raw = if (argument.remaining) tokens.drop(index).joinToString(" ") else tokens[index]
            index = if (argument.remaining) tokens.size else index + 1
            when (val parsed = argument.type.parse(raw, invocation)) {
                is ArgumentResult.Invalid -> return CommandDiagnostics.invalidArgument(
                    text, entry.definition, argumentIndex, argument, raw, parsed.message, scanned[tokenIndex].start)
                is ArgumentResult.Value -> values[argument] = parsed.value
            }
        }
        if (index != tokens.size) {
            return CommandDiagnostics.extraArgument(text, entry.definition, index, scanned[index].text, scanned[index].start)
        }
        synchronized(queue) {
            if (closed || !entry.active.get()) return CommandMessage(CommandStatus.STALE, "命令已失效")
            if (boundary != null && (boundary.owner !== this || boundary.drained))
                return CommandMessage(CommandStatus.STALE, "命令输入边界已失效")
            if (queue.size >= limits.queueCapacity || queue.count {
                    it.context.invocation.source.key == invocation.source.key
                } >= limits.pendingPerSource) return CommandMessage(CommandStatus.BUSY, "命令队列已满")
            queue.addLast(Pending(entry, CommandContext(invocation, values.toMap()), ++acceptedSequence, boundary))
        }
        return CommandMessage(CommandStatus.ACCEPTED, "请求已接收")
    }

    /**
     * 注册表没有完整匹配时，只从当前来源有权看到的命令里找同组子命令。
     * 隐藏的命令不会出现在提示中；大小写与命令查找一致。
     */
    private fun diagnoseUnknown(
        text: String,
        tokens: List<CommandToken>,
        invocation: CommandInvocation,
    ): CommandMessage {
        val entries = registry.visibleEntries(invocation, permissions)
            .filter { guard.rejection(invocation, it.definition) == null }
        val visible = entries.map { it.definition }.distinctBy { it.name to it.permission }
        val words = tokens.map { it.text.lowercase(Locale.ROOT) }
        data class Shared(val entry: RegisteredCommand, val common: Int, val pathLength: Int)
        val shared = entries.flatMap { entry ->
            entry.paths.map { path ->
                var common = 0
                while (common < path.size && common < words.size && path[common] == words[common]) common++
                Shared(entry, common, path.size)
            }
        }.filter { it.common > 0 }
        if (shared.isEmpty()) {
            val first = tokens.first()
            return CommandDiagnostics.unknownCommand(text, first.text, first.start, visible)
        }
        val groupLength = shared.maxOf { it.common }
        val group = tokens.take(groupLength).joinToString(" ") { it.text }
        val candidates = shared
            .filter { it.common >= groupLength && it.pathLength > groupLength }
            .map { it.entry.definition }
            .distinctBy { it.name to it.permission }
        if (groupLength >= tokens.size) {
            return CommandDiagnostics.unknownSubcommand(text, group, null, text.length, candidates)
        }
        val offending = tokens[groupLength]
        return CommandDiagnostics.unknownSubcommand(
            text, group, offending.text, offending.start, candidates)
    }

    /** Keep entries queued for quota/close accounting; capture their membership, not only a count. */
    internal fun captureBoundary(): Boundary = synchronized(queue) { Boundary(this, acceptedSequence) }

    /** 单次处理数量有上限，避免持续输入饿死会话循环。 */
    fun drain(maxCommands: Int = 16): Int = drain(captureBoundary(), maxCommands)

    internal fun drain(boundary: Boundary, maxCommands: Int = 16): Int {
        require(maxCommands > 0)
        require(boundary.owner === this) { "命令输入边界不属于此队列" }
        check(draining.compareAndSet(false, true)) { "不能并发或递归执行命令队列" }
        var count = 0
        try {
            val batch = synchronized(queue) {
                check(!boundary.drained) { "命令输入边界已执行" }
                boundary.drained = true
                queue.filter { it.sequence <= boundary.acceptedThrough || it.boundary === boundary }.take(maxCommands)
            }
            for (pending in batch) {
                // close() may have cleared later entries while an earlier command was executing.
                if (!synchronized(queue) { queue.remove(pending) }) continue
                val invocation = pending.context.invocation
                val result = try {
                    when {
                        !pending.entry.active.get() -> CommandMessage(CommandStatus.STALE, "命令已注销")
                        !pending.entry.definition.accepts(invocation.source) ->
                            CommandMessage(CommandStatus.DENIED, "当前来源不能执行此命令")
                        else -> guard.rejection(invocation, pending.entry.definition)
                            ?: when {
                                !pending.entry.definition.isAvailable() ->
                                    CommandMessage(CommandStatus.DENIED, "此命令当前不可用")
                                !permissions.allows(invocation, pending.entry.definition.permission) ->
                                    CommandMessage(CommandStatus.DENIED, "执行权限已失效")
                                else -> pending.entry.definition.execute(pending.context)
                            }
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
