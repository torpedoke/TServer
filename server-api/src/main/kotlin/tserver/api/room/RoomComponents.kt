package tserver.api.room

import tserver.api.Registration
import tserver.room.RoomCapabilityId
import tserver.room.RoomComponentId
import tserver.room.RoomRef
import java.lang.reflect.Modifier
import java.util.Collections

/**
 * 本进程的有类型公共接口；对外描述只发布 id/version，不序列化 Class 或实现对象。
 * 接口入参和返回值不得泄漏未经租约保护的可调用句柄（包括嵌套在容器、回调或 DTO 中的句柄）；
 * 若确需返回句柄，提供者和宿主必须确保其每次使用均复查同一作用域与租约，否则不得暴露。
 * 此约束不是对任意对象图进行自动代理或序列化的承诺。
 */
data class RoomCapabilityKey<T : Any>(val id: RoomCapabilityId, val contract: Class<T>) {
    init {
        require(contract.isInterface && Modifier.isPublic(contract.modifiers)) { "Capability contract must be a public interface" }
    }
}

/** 单个组件可提供多项能力；同一房间的同一能力只允许一个提供者。 */
class RoomComponentDefinition(
    val id: RoomComponentId,
    provides: Set<RoomCapabilityKey<*>>,
    requires: Set<RoomCapabilityKey<*>> = emptySet(),
    conflicts: Set<RoomComponentId> = emptySet(),
    /** 该组件失效时房间必须停止新接纳（存量连接处置由组件能力语义决定）。 */
    val admissionCritical: Boolean = false,
) {
    val provides: Set<RoomCapabilityKey<*>> = Collections.unmodifiableSet(LinkedHashSet(provides))
    val requires: Set<RoomCapabilityKey<*>> = Collections.unmodifiableSet(LinkedHashSet(requires))
    val conflicts: Set<RoomComponentId> = Collections.unmodifiableSet(LinkedHashSet(conflicts))

    init {
        require(this.provides.size <= 128 && this.requires.size <= 128 && this.conflicts.size <= 128) { "Component declaration limit exceeded" }
        require(this.provides.map { it.id }.distinct().size == this.provides.size) { "Duplicate provided capability ID" }
        require(this.requires.map { it.id }.distinct().size == this.requires.size) { "Duplicate required capability ID" }
        require(id !in this.conflicts) { "Component cannot conflict with itself" }
    }
}

/** 仅在所属 Room 编排线程创建；工厂异常前创建的资源由工厂自行释放。 */
fun interface RoomComponentFactory {
    fun create(room: RoomRef): RoomComponent
}

/**
 * 同步生命周期，由所属房间编排线程调用。start 正常返回只表示同步启动步骤完成；
 * 失败时抛错，宿主仍须对已创建组件执行清理。未接线异步启动协议不能视为已经就绪。
 * step 是每帧有界工作，不得阻塞等待 IO、Future 或其他线程。
 * close 正常返回即确认组件拥有的资源已清理；无法确认时必须抛错并保留重试所需状态，
 * 宿主可显式重试。close 不能仅发起异步清理后就正常返回。
 * close 的 context 提供“清理有效期”的依赖句柄：执行租约已撤销，但经声明的依赖
 * 能力退订/释放仍被允许（提供者按逆拓扑尚未关闭）。
 */
interface RoomComponent : AutoCloseable {
    fun start(context: RoomComponentContext)
    fun step(): Unit = Unit
    override fun close() { close(RoomCleanupContext.NONE) }
    fun close(context: RoomCleanupContext)
}

/**
 * 关闭期受限上下文；句柄仅在当前 close 调用栈内有效，不复查执行租约（active/busy），
 * 但仍绑定同一线程、同一 RoomRef 和同一发布实例。
 */
interface RoomCleanupContext {
    val room: RoomRef
    fun <T : Any> require(key: RoomCapabilityKey<T>): T

    companion object {
        /** 无依赖可退订的组件使用；require 会抛 IllegalStateException。 */
        val NONE: RoomCleanupContext = object : RoomCleanupContext {
            override val room: RoomRef get() = throw IllegalStateException("No room binding")
            override fun <T : Any> require(key: RoomCapabilityKey<T>): T =
                throw IllegalStateException("Component declared no cleanup dependencies")
        }
    }
}

/**
 * 绑定当前组件及精确 RoomRef 的宿主上下文；只可发布已声明的能力、请求已声明的依赖。
 * 依赖句柄的有效期受提供者及本组件租约共同约束，不能在撤销后继续使用。
 */
interface RoomComponentContext {
    val room: RoomRef
    /** 准入屏障：start 完成不代表可接纳；入口组件在门开放前不得接受业务（端口可提前绑定）。 */
    val isAdmissionOpen: Boolean
    fun <T : Any> publish(key: RoomCapabilityKey<T>, implementation: T)
    fun <T : Any> require(key: RoomCapabilityKey<T>): T
}

/** 插件仅能在宿主核发的装配租约内注册；不能选择其他插件的组件命名空间。 */
interface PluginRoomComponentRegistrar {
    fun register(definition: RoomComponentDefinition, factory: RoomComponentFactory): Registration

    object Unsupported : PluginRoomComponentRegistrar {
        override fun register(definition: RoomComponentDefinition, factory: RoomComponentFactory): Registration =
            throw tserver.api.UnsupportedCapabilityException(tserver.api.HostCapability.ROOM_CAPABILITIES)
    }
}

/** 插件发现阶段可选实现；不代表现有 PluginHost 已接入装配阶段。 */
interface RoomComponentContributor {
    fun registerRoomComponents(registrar: PluginRoomComponentRegistrar)
}

sealed interface RoomCapabilityLookup<out T : Any> {
    data class Available<T : Any>(val capability: T) : RoomCapabilityLookup<T>
    data object Unsupported : RoomCapabilityLookup<Nothing>
    data object NotReady : RoomCapabilityLookup<Nothing>
    data object NotAuthorized : RoomCapabilityLookup<Nothing>
    data object Stale : RoomCapabilityLookup<Nothing>
}

/** 宿主核发给房间插件的查询视图，已取得的代理仍在每次调用时复查租约。 */
interface PluginRoomCapabilities {
    fun <T : Any> find(key: RoomCapabilityKey<T>): RoomCapabilityLookup<T>

    object Unsupported : PluginRoomCapabilities {
        override fun <T : Any> find(key: RoomCapabilityKey<T>): RoomCapabilityLookup<T> = RoomCapabilityLookup.Unsupported
    }
}

/**
 * close 时抛出：清理已经提交、仍在推进且无需重发（例如引擎异步销毁）。宿主保留组件，
 * 在清理期限内再次调用 close 轮询；超过期限按清理失败处理。不能用来掩盖普通失败。
 */
class RoomComponentClosePendingException : IllegalStateException("Room component cleanup is still in progress")

/** capability 代理在房间或其提供者租约撤销后明确失效。 */
class RoomCapabilityRevokedException : IllegalStateException("Room capability lease has been revoked")
