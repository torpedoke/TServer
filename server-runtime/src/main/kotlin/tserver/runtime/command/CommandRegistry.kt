package tserver.runtime.command

import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal class RegisteredCommand(
    val owner: String,
    val definition: CommandDefinition,
    val paths: List<List<String>>,
) {
    val active = AtomicBoolean(true)
}

/** 宿主内部的注册表；未来插件只拿绑定归属的注册器，不自行指定 owner。 */
class CommandRegistry {
    private val entries = mutableListOf<RegisteredCommand>()

    @Synchronized
    fun register(owner: String, definition: CommandDefinition): AutoCloseable {
        require(owner.matches(Regex("[a-z][a-z0-9_-]*"))) { "无效的命名空间" }
        val names = listOf(definition.name) + definition.aliases
        val shortPaths = names.map(::commandPath)
        val full = commandPath(definition.name).toMutableList().also { it[0] = "$owner:${it[0]}" }
        val paths = shortPaths + listOf(full)
        require(paths.distinct().size == paths.size) { "名称与别名重复" }
        // 拒绝终结命令与子命令的前缀歧义，参数不参与命令查找。
        val existing = entries.flatMap { it.paths }
        fun overlaps(a: List<String>, b: List<String>): Boolean = a.take(b.size) == b || b.take(a.size) == a
        require(paths.indices.none { i -> paths.indices.any { j -> i != j && overlaps(paths[i], paths[j]) } }) {
            "命令与别名路径存在歧义"
        }
        require(paths.none { path -> existing.any { overlaps(path, it) } }) { "命令名称或别名冲突" }
        val entry = RegisteredCommand(owner, definition, paths)
        entries += entry
        return AutoCloseable { synchronized(this) { entry.active.set(false); entries.remove(entry) } }
    }

    @Synchronized
    fun unregisterOwner(owner: String) {
        entries.filter { it.owner == owner }.forEach { it.active.set(false) }
        entries.removeAll { it.owner == owner }
    }

    @Synchronized
    internal fun resolve(tokens: List<String>): Pair<RegisteredCommand, Int>? {
        val lowered = tokens.map { it.lowercase(Locale.ROOT) }
        return entries.firstNotNullOfOrNull { entry ->
            entry.paths.firstOrNull { lowered.take(it.size) == it }?.let { entry to it.size }
        }
    }

    fun visible(invocation: CommandInvocation, policy: CommandPermissionPolicy): List<CommandDefinition> {
        return visibleEntries(invocation, policy).map { it.definition }
    }

    /** 权限过滤后的注册快照；供诊断列出允许的子命令，不得用于执行。 */
    internal fun visibleEntries(
        invocation: CommandInvocation,
        policy: CommandPermissionPolicy,
    ): List<RegisteredCommand> {
        val snapshot = synchronized(this) { entries.toList() }
        return snapshot.filter {
            it.active.get() &&
                it.definition.accepts(invocation.source) &&
                policy.allows(invocation, it.definition.permission)
        }
    }

}
