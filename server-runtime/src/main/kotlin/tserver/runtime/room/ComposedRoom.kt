package tserver.runtime.room

import tserver.api.room.*
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.room.*
import tserver.runtime.application.HostedRoom
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.logging.Logger

/** P1 的房间装配宿主；由 RoomHost 持有，生产官方/入口适配在后续接线。 */
class ComposedRoom(val ref: RoomRef, val plan: RoomAssemblyPlan) : HostedRoom {
    private val thread = RoomThread()
    private data class Owned(val provider: RoomComponentRegistry.Provider, val component: RoomComponent, var started: Boolean = false)
    private data class Published(val key: RoomCapabilityKey<*>, val value: Any, val owner: RoomComponentRegistry.Provider)
    private val owned = mutableListOf<Owned>()
    private val published = linkedMapOf<RoomCapabilityId, Published>()
    // 失效不可逆：即使外部租约之后返回 true，旧引用也不能复活。
    private val invalid = mutableSetOf<RoomComponentRegistry.Provider>()
    private var current = ComposedRoomState.NEW
    private var active = false
    private var busy = false
    private enum class Gate { GATED, OPEN, CLOSED }
    private var gate = Gate.GATED
    internal val isBusy: Boolean get() { thread.check(); return busy }
    var failure: String? = null
        private set

    /** 准入屏障：READY 只表示组件就绪，不隐含可接纳；统一宿主在必需插件启用成功后调用一次。 */
    fun activateAdmission(): OperationResult {
        thread.check()
        if (busy || current != ComposedRoomState.READY || gate != Gate.GATED) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        gate = Gate.OPEN
        return OperationResult.Accepted
    }

    /** Permanent close of this instance's admission barrier; retained components may still be cleaning up. */
    internal fun deactivateAdmission() {
        thread.check()
        gate = Gate.CLOSED
    }

    /** 可接纳用途与生命周期、能力健康分别表达；RESTRICTED = 停止新接纳、保留存量。 */
    fun admissionDecision(): AdmissionDecision {
        thread.check()
        if (gate != Gate.OPEN || current != ComposedRoomState.READY && current != ComposedRoomState.DEGRADED) return AdmissionDecision.CLOSED
        reconcile()
        return if (plan.ordered.any { it.definition.admissionCritical && it in invalid }) AdmissionDecision.RESTRICTED
        else AdmissionDecision.OPEN
    }

    /** 按拓扑顺序收敛租约和传递依赖，仅使受影响组件失效。 */
    private fun reconcile() = guardLeaseChecks {
        for (provider in plan.ordered) {
            if (provider in invalid) continue
            if (!provider.active() || provider.definition.requires.any { required ->
                    val item = published[required.id]
                    item == null || item.key != required || item.owner in invalid ||
                        owned.none { it.provider === item.owner && it.started }
                }) invalid += provider
        }
    }

    private inline fun <T> guardLeaseChecks(block: () -> T): T = try {
        block()
    } catch (error: Throwable) {
        active = false
        current = ComposedRoomState.FAILED
        failure = "COMPONENT_LEASE_${error.javaClass.simpleName}"
        if (error is InterruptedException) Thread.currentThread().interrupt()
        throw error
    }

    val state: ComposedRoomState get() {
        thread.check()
        if (current == ComposedRoomState.READY) {
            reconcile()
            if (invalid.isNotEmpty()) return ComposedRoomState.DEGRADED
        }
        return current
    }

    fun capabilities(): List<RoomCapabilityStatus> {
        thread.check()
        if (current == ComposedRoomState.READY) reconcile()
        return Collections.unmodifiableList(plan.capabilities.sortedWith(compareBy({ it.value }, { it.version })).map { id ->
            val item = published[id]
            val status = when {
                current == ComposedRoomState.CLOSED -> RoomCapabilityState.STOPPED
                current == ComposedRoomState.FAILED || current == ComposedRoomState.CLEANUP_FAILED -> RoomCapabilityState.FAILED
                current == ComposedRoomState.STARTING -> RoomCapabilityState.STARTING
                current == ComposedRoomState.READY && item != null && item.owner in invalid -> RoomCapabilityState.DEGRADED
                current == ComposedRoomState.READY && item != null -> RoomCapabilityState.READY
                else -> RoomCapabilityState.ABSENT
            }
            RoomCapabilityStatus(id, status, when (status) {
                RoomCapabilityState.FAILED -> failure
                RoomCapabilityState.DEGRADED -> failure ?: "COMPONENT_LEASE_OR_DEPENDENCY_REVOKED"
                else -> null
            })
        })
    }

    override fun open(): OperationResult {
        thread.check()
        if (busy || current != ComposedRoomState.NEW) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        busy = true
        current = ComposedRoomState.STARTING
        active = true
        try {
            // 先完整复核，避免后面的注册已撤销时前面的工厂仍产生副作用。
            for (provider in plan.ordered) {
                check(provider.active()) { "Component registration is inactive" }
            }
            for (provider in plan.ordered) {
                check(provider.active()) { "Component registration is inactive" }
                val component = provider.factory.create(ref)
                val item = Owned(provider, component)
                owned += item // 即使 start 抛出也必须保留供清理。
                check(provider.active()) { "Component lease was revoked during creation" }
                val context = StartContext(provider)
                try { component.start(context) } finally { context.closePublication() }
                check(active && current == ComposedRoomState.STARTING) { "Room failed during component start" }
                check(provider.active()) { "Component lease was revoked during start" }
                check(provider.definition.provides.all { published[it.id]?.let { value -> value.key == it && value.owner === provider } == true }) {
                    "Component did not publish every declared capability"
                }
                item.started = true
                // start 期间依赖可能被撤销；不得发布一个虚假的 READY。
                reconcileStarted()
                check(provider !in invalid) { "Component dependency was revoked during start" }
            }
            reconcile()
            check(invalid.isEmpty()) { "Component lease was revoked during start" }
            current = ComposedRoomState.READY
            return OperationResult.Accepted
        } catch (error: Throwable) {
            active = false
            current = ComposedRoomState.FAILED
            failure = "COMPONENT_START_${error.javaClass.simpleName}"
            logFailure()
            if (error is InterruptedException) {
                Thread.currentThread().interrupt()
                throw error
            }
            if (error !is Exception) throw error
            return OperationResult.Rejected(RejectReason.OPEN_FAILED)
        } finally {
            busy = false
        }
    }

    /** 只检查已经开始的前缀，不能把尚未创建的后续组件误判为失效。 */
    private fun reconcileStarted() = guardLeaseChecks {
        for (item in owned) {
            val provider = item.provider
            if (!item.started || provider in invalid) continue
            if (!provider.active() || provider.definition.requires.any { required ->
                    val dependency = published[required.id]
                    dependency == null || dependency.key != required || dependency.owner in invalid ||
                        owned.none { it.provider === dependency.owner && it.started }
                }) invalid += provider
        }
    }

    /** 由所属编排线程显式驱动；失败只沿声明的依赖传播。 */
    fun step(): OperationResult {
        thread.check()
        if (busy || current != ComposedRoomState.READY) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        busy = true
        try {
            reconcile()
            for (item in owned.toList()) {
                reconcile()
                if (item.provider in invalid) continue
                try {
                    item.component.step()
                    if (!active || current != ComposedRoomState.READY) return OperationResult.Rejected(RejectReason.INVALID_STATE)
                } catch (error: Throwable) {
                    invalid += item.provider
                    failure = "COMPONENT_STEP_${error.javaClass.simpleName}"
                    logFailure()
                    if (error is InterruptedException || error !is Exception) {
                        active = false
                        current = ComposedRoomState.FAILED
                        if (error is InterruptedException) Thread.currentThread().interrupt()
                        throw error
                    }
                }
            }
            reconcile()
            return if (invalid.isEmpty()) OperationResult.Accepted else OperationResult.Rejected(RejectReason.INVALID_STATE)
        } catch (error: Throwable) {
            // 租约回调本身也可能失败，不能让旧能力继续对外可用。
            if (current != ComposedRoomState.FAILED) {
                active = false
                current = ComposedRoomState.FAILED
                failure = "COMPONENT_STEP_${error.javaClass.simpleName}"
            }
            if (error is InterruptedException) Thread.currentThread().interrupt()
            throw error
        } finally {
            busy = false
        }
    }

    override fun close(): OperationResult {
        thread.check()
        if (busy) return OperationResult.Rejected(RejectReason.INVALID_STATE)
        if (current == ComposedRoomState.CLOSED) return OperationResult.Accepted
        busy = true
        active = false
        gate = Gate.CLOSED
        try {
            // 失败时停在原位：消费者未确认关闭前，不能释放它的依赖。
            // 清理有效期：执行租约已撤销，但组件可经声明依赖退订/释放（提供者按逆拓扑尚未关闭）。
            while (owned.isNotEmpty()) {
                val item = owned.last()
                try {
                    item.component.close(CleanupContext(item.provider))
                } catch (_: RoomComponentClosePendingException) {
                    // 清理已提交仍在推进：保留组件和它的依赖，由 RoomHost 按期限轮询。
                    current = ComposedRoomState.CLOSING
                    return OperationResult.Rejected(RejectReason.RELEASE_FAILED)
                } catch (error: Throwable) {
                    current = ComposedRoomState.CLEANUP_FAILED
                    failure = "COMPONENT_CLEANUP_${error.javaClass.simpleName}"
                    logFailure()
                    if (error is InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw error
                    }
                    if (error !is Exception) throw error
                    return OperationResult.Rejected(RejectReason.RELEASE_FAILED)
                }
                owned.removeAt(owned.lastIndex)
                published.entries.removeIf { it.value.owner === item.provider }
            }
            current = ComposedRoomState.CLOSED
            return OperationResult.Accepted
        } finally {
            busy = false
        }
    }

    override fun isCloseConfirmed(): Boolean { thread.check(); return current == ComposedRoomState.CLOSED && owned.isEmpty() }

    override fun isClosePending(): Boolean { thread.check(); return current == ComposedRoomState.CLOSING }

    /** 宿主构造插件作用域视图；来源、声明和授权不能由插件自行选择。 */
    internal fun pluginAccess(expected: RoomRef, declared: Set<RoomCapabilityId>, granted: Set<RoomCapabilityId>, leaseActive: () -> Boolean): PluginRoomCapabilities {
        thread.check()
        val declarations = declared.toSet()
        val grants = granted.toSet()
        return object : PluginRoomCapabilities {
            private var revoked = false
            private fun leaseValid(): Boolean {
                if (!active || expected != ref || !guardLeaseChecks { leaseActive() }) revoked = true
                return !revoked
            }
            override fun <T : Any> find(key: RoomCapabilityKey<T>): RoomCapabilityLookup<T> {
                thread.check()
                if (expected != ref) return RoomCapabilityLookup.Stale
                if (key.id !in declarations || key.id !in grants) return RoomCapabilityLookup.NotAuthorized
                if (current == ComposedRoomState.NEW || current == ComposedRoomState.STARTING) return RoomCapabilityLookup.NotReady
                if (!leaseValid()) return RoomCapabilityLookup.Stale
                if (current != ComposedRoomState.READY) return RoomCapabilityLookup.NotReady
                reconcile()
                val item = published[key.id] ?: return RoomCapabilityLookup.Unsupported
                if (item.key != key) return RoomCapabilityLookup.Unsupported
                if (item.owner in invalid) return RoomCapabilityLookup.NotReady
                return RoomCapabilityLookup.Available(proxy(key, item) { leaseValid() })
            }
        }
    }

    private inner class StartContext(private val provider: RoomComponentRegistry.Provider) : RoomComponentContext {
        override val room: RoomRef get() = ref
        override val isAdmissionOpen: Boolean get() { thread.check(); return gate == Gate.OPEN }
        private var canPublish = true
        fun closePublication() { canPublish = false }

        override fun <T : Any> publish(key: RoomCapabilityKey<T>, implementation: T) {
            thread.check()
            check(active && current == ComposedRoomState.STARTING && canPublish && provider.active()) { "Component publication is closed" }
            require(key in provider.definition.provides) { "Undeclared capability publication" }
            require(key.contract.isInstance(implementation)) { "Capability implementation has the wrong type" }
            check(published.putIfAbsent(key.id, Published(key, implementation, provider)) == null) { "Capability already published" }
        }

        override fun <T : Any> require(key: RoomCapabilityKey<T>): T {
            thread.check()
            check(active && current == ComposedRoomState.STARTING && canPublish && provider.active()) { "Component start is no longer active" }
            require(key in provider.definition.requires) { "Undeclared capability dependency" }
            reconcileStarted()
            val item = checkNotNull(published[key.id]) { "Required capability is not ready" }
            check(item.key == key && item.owner !in invalid && owned.any { it.provider === item.owner && it.started }) { "Required capability is unavailable" }
            return proxy(key, item) { provider.active() && provider !in invalid }
        }
    }

    /** 清理有效期句柄：不复查执行租约（active/busy），仅绑定线程、RoomRef 与发布实例身份；提供者关闭后立即失效。 */
    private inner class CleanupContext(private val provider: RoomComponentRegistry.Provider) : RoomCleanupContext {
        override val room: RoomRef get() = ref

        override fun <T : Any> require(key: RoomCapabilityKey<T>): T {
            thread.check()
            require(key in provider.definition.requires) { "Undeclared cleanup dependency" }
            val item = checkNotNull(published[key.id]) { "Required capability is not published" }
            check(item.key == key) { "Required capability is unavailable" }
            check(owned.any { it.provider === item.owner }) { "Capability provider has already closed" }
            return cleanupProxy(key, item)
        }
    }

    private fun <T : Any> cleanupProxy(key: RoomCapabilityKey<T>, item: Published): T {
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            if (method.declaringClass == Any::class.java) {
                when (method.name) {
                    "toString" -> "RoomCleanupCapability(${key.id.value}@${key.id.version})"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> throw UnsupportedOperationException(method.name)
                }
            } else {
                thread.check()
                check(owned.any { it.provider === item.owner } && published[key.id] === item) { "Cleanup lease has expired" }
                try { method.invoke(item.value, *(args ?: emptyArray())) }
                catch (error: InvocationTargetException) { throw error.targetException }
            }
        }
        return key.contract.cast(Proxy.newProxyInstance(key.contract.classLoader, arrayOf(key.contract), handler))
    }

    private fun <T : Any> proxy(key: RoomCapabilityKey<T>, item: Published, consumerActive: () -> Boolean): T {
        var revoked = false
        val handler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            if (method.declaringClass == Any::class.java) {
                when (method.name) {
                    "toString" -> "RoomCapability(${key.id.value}@${key.id.version})"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> throw UnsupportedOperationException(method.name)
                }
            } else {
                thread.check()
                if (current == ComposedRoomState.STARTING) reconcileStarted() else if (current == ComposedRoomState.READY) reconcile()
                if (!active || !guardLeaseChecks { consumerActive() && item.owner.active() } || item.owner in invalid || published[key.id] !== item) revoked = true
                if (revoked) throw RoomCapabilityRevokedException()
                val wasBusy = busy
                busy = true
                try { method.invoke(item.value, *(args ?: emptyArray())) }
                catch (error: InvocationTargetException) {
                    val cause = error.targetException
                    if (cause is InterruptedException || cause !is Exception) {
                        active = false
                        current = ComposedRoomState.FAILED
                        failure = "CAPABILITY_CALL_${cause.javaClass.simpleName}"
                        if (cause is InterruptedException) Thread.currentThread().interrupt()
                    }
                    throw cause
                } finally {
                    busy = wasBusy
                }
            }
        }
        return key.contract.cast(Proxy.newProxyInstance(key.contract.classLoader, arrayOf(key.contract), handler))
    }

    private fun logFailure() {
        Logger.getLogger(ComposedRoom::class.java.name).warning("[ERROR] room=${ref.instance.value} code=$failure")
    }
}
