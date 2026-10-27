package tserver.headless.official115

import java.lang.reflect.InvocationTargetException
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 来源由 packet 20 的真实字节码入口确定，不能信任命令中由客户端填写的标志。
 * 配置中 action ID 被保留给服务器，在所有单位上禁止客户端提交同 ID，避免借其它类型绕过。
 */
internal object Official115ClientActions {
    private class Policy(val actions: Set<String>) { val rejected = AtomicLong() }
    private val policies = WeakHashMap<ClassLoader, Policy>()
    @Synchronized fun register(loader: ClassLoader, actions: Set<String>) {
        policies[loader] = Policy(actions.map { it.substringAfter('/') }.toSet())
    }
    @Synchronized fun unregister(loader: ClassLoader) { policies.remove(loader) }
    @Synchronized fun rejected(loader: ClassLoader): Long = policies[loader]?.rejected?.get() ?: 0

    private class Binding(type: Class<*>) {
        val official = type.getMethod("l")
        val action = type.getField("k")
    }
    private val bindings = object : ClassValue<Binding>() {
        override fun computeValue(type: Class<*>) = Binding(type)
    }

    @JvmStatic fun validate(command: Any): Boolean {
        val policy = synchronized(this) { policies[command.javaClass.classLoader] }
        try {
            val binding = bindings.get(command.javaClass)
            val action = binding.action.get(command)
            val id = action?.javaClass?.getMethod("a")?.invoke(action) as String?
            if (id != null && policy != null && id in policy.actions) {
                policy.rejected.incrementAndGet()
                return false
            }
            return binding.official.invoke(command) == true
        } catch (error: InvocationTargetException) {
            val cause = error.cause ?: error
            if (cause is VirtualMachineError || cause is ThreadDeath) throw cause
        } catch (error: Exception) {
            // 绑定或读取失败不允许客户端动作越过校验。
        }
        policy?.rejected?.incrementAndGet()
        return false
    }
}
