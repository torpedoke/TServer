package tserver.runtime.room

import tserver.api.Registration
import tserver.api.room.PluginRoomComponentRegistrar
import tserver.api.room.RoomCapabilityKey
import tserver.api.room.RoomComponentDefinition
import tserver.api.room.RoomComponentFactory
import tserver.api.room.StandardRoomCapabilityContracts
import tserver.room.*
import java.util.Collections

/** 装配期单写者注册表；冻结后不再允许登记，撤销仍立即使原计划失效。 */
class RoomComponentRegistry(private val maxComponents: Int = 256, private val maxPerPlugin: Int = 32) {
    private val thread = RoomThread()
    private val entries = linkedMapOf<RoomComponentId, Provider>()
    private var sealed = false

    init { require(maxComponents > 0 && maxPerPlugin > 0) }

    internal class Provider(
        val definition: RoomComponentDefinition,
        val factory: RoomComponentFactory,
        val owner: String?,
        val ownerActive: () -> Boolean,
    ) {
        private val thread = RoomThread()
        private var registered = true
        private var revoked = false

        fun revoke() {
            thread.check()
            registered = false
            revoked = true
        }

        fun active(): Boolean {
            thread.check()
            if (!revoked && (!registered || !ownerActive())) revoked = true
            return !revoked
        }
    }

    /** 只能由可信宿主组装入口调用，不暴露给插件或远程请求。 */
    internal fun registerBuiltin(definition: RoomComponentDefinition, factory: RoomComponentFactory): Registration {
        require(definition.id.value.startsWith("core.")) { "Built-in component must use core namespace" }
        return register(definition, factory, null) { true }
    }

    /** 由宿主依据插件租约和授权创建；插件不可自行指定 owner 或扩大授予。 */
    internal fun pluginRegistrar(
        owner: String,
        ownerActive: () -> Boolean,
        grantedProvides: Set<RoomCapabilityId>,
        grantedConsumes: Set<RoomCapabilityId> = emptySet(),
    ): PluginRoomComponentRegistrar {
        thread.check()
        check(!sealed) { "Component registration is closed" }
        require(owner.matches(Regex("[a-z][a-z0-9_-]{0,63}")) && owner != "core") { "Invalid or reserved plugin ID" }
        val grants = grantedProvides.toSet()
        val consumeGrants = grantedConsumes.toSet()
        return object : PluginRoomComponentRegistrar {
            override fun register(definition: RoomComponentDefinition, factory: RoomComponentFactory): Registration {
                thread.check()
                check(ownerActive()) { "Plugin lease is inactive" }
                require(definition.id.value.startsWith("$owner.")) { "Component must use its plugin namespace" }
                require(definition.provides.all { it.id in grants }) { "Capability provider not granted" }
                require(definition.requires.none { StandardRoomCapabilityContracts.requiresExplicitConsumeGrant(it.id) && it.id !in consumeGrants }) { "Privileged capability consumer not granted" }
                check(entries.values.count { it.owner == owner && it.active() } < maxPerPlugin) { "Plugin component limit reached" }
                return register(definition, factory, owner, ownerActive)
            }
        }
    }

    private fun register(
        definition: RoomComponentDefinition,
        factory: RoomComponentFactory,
        owner: String?,
        ownerActive: () -> Boolean,
    ): Registration {
        thread.check()
        check(!sealed) { "Component registration is closed" }
        check(entries.size < maxComponents) { "Component limit reached" }
        require(definition.id !in entries) { "Duplicate component ID: ${definition.id.value}" }
        val provider = Provider(definition, factory, owner, ownerActive)
        entries[definition.id] = provider
        return Registration {
            thread.check()
            provider.revoke()
            if (!sealed && entries[definition.id] === provider) entries.remove(definition.id)
        }
    }

    /** 冻结后返回的提供者仍绑定原注册及插件租约，不会被同名后续注册复活。 */
    internal fun seal(): Map<RoomComponentId, Provider> {
        thread.check()
        sealed = true
        return Collections.unmodifiableMap(LinkedHashMap(entries))
    }
}

/** 内建类型的默认组件与不能被配置覆盖的能力约束。 */
internal data class RoomTypeProfile(
    val defaults: Set<RoomComponentId>,
    val required: Set<RoomCapabilityId>,
    val forbiddenNames: Set<String>,
)

internal object StandardRoomProfiles {
    private val c = StandardRoomCapabilities
    private val entry = RoomTypeProfile(
        setOf(StandardRoomComponents.ENTRY_PROTOCOL),
        emptySet(),
        setOf(c.GAME_ENGINE.value, c.AUTHORITATIVE_GAME.value, c.START_GAME.value),
    )
    private val game = RoomTypeProfile(
        setOf(StandardRoomComponents.OFFICIAL_GAME),
        setOf(c.GAME_ENGINE, c.AUTHORITATIVE_GAME, c.START_GAME),
        emptySet(),
    )

    fun forType(type: RoomTypeId): RoomTypeProfile = when (type) {
        StandardRoomTypes.ROOM -> RoomTypeProfile(emptySet(), emptySet(), emptySet())
        StandardRoomTypes.ENTRY -> entry
        StandardRoomTypes.GAME -> game
        else -> throw IllegalArgumentException("Unknown room type: ${type.value}")
    }
}

/** 装配前验证错误；调用方可展示 error code 而不是尝试开放监听。 */
class RoomAssemblyException(val code: String, detail: String) : IllegalArgumentException("$code: $detail")

/** 已验证拓扑；组件/工厂不进入目录、HTTP 或线协议。 */
class RoomAssemblyPlan internal constructor(
    val type: RoomTypeId,
    ordered: List<RoomComponentRegistry.Provider>,
) {
    internal val ordered: List<RoomComponentRegistry.Provider> = Collections.unmodifiableList(ArrayList(ordered))
    val components: List<RoomComponentId> = Collections.unmodifiableList(this.ordered.map { it.definition.id })
    val capabilities: Set<RoomCapabilityId> = Collections.unmodifiableSet(this.ordered.flatMap { it.definition.provides.map { key -> key.id } }.toSet())
    /** 选中组件的提供插件（内建为 null）；插件必需性按此集合判定，而不是贡献标志。 */
    val owners: Set<String?> = Collections.unmodifiableSet(this.ordered.map { it.owner }.toSet())
}

/** 解析无副作用；任何缺失、冲突或循环都在工厂调用前失败。 */
class RoomAssemblyPlanner(private val registry: RoomComponentRegistry) {
    fun plan(
        type: RoomTypeId,
        components: Set<RoomComponentId> = emptySet(),
        includeDefaults: Boolean = true,
        excludedDefaults: Set<RoomComponentId> = emptySet(),
    ): RoomAssemblyPlan {
        val profile = StandardRoomProfiles.forType(type)
        require(excludedDefaults.all { it in profile.defaults }) { "Excluded component is not a type default" }
        val catalog = registry.seal()
        val selectedIds = (if (includeDefaults) profile.defaults - excludedDefaults else emptySet()) + components
        val selected = selectedIds.sortedBy { it.value }.map { id ->
            catalog[id]?.takeIf { it.active() } ?: throw RoomAssemblyException("COMPONENT_MISSING", id.value)
        }
        val selectedSet = selectedIds.toSet()
        selected.forEach { provider ->
            val d = provider.definition
            if (d.conflicts.any { it in selectedSet }) throw RoomAssemblyException("COMPONENT_CONFLICT", d.id.value)
            if ((d.provides + d.requires).any { it.id.value in profile.forbiddenNames })
                throw RoomAssemblyException("TYPE_FORBIDDEN", d.id.value)
        }
        // 能力名称代表同一契约；不能借不同版本或接口绕开单写者约束。
        // 所有声明（包括纯依赖）都参加检查，避免错误取决于组件的登记顺序。
        val contracts = linkedMapOf<String, RoomCapabilityKey<*>>()
        selected.forEach { provider ->
            (provider.definition.provides + provider.definition.requires)
                .sortedWith(compareBy({ it.id.value }, { it.id.version }, { it.contract.name }))
                .forEach { key ->
                    val previous = contracts.putIfAbsent(key.id.value, key)
                    if (previous != null && previous.id.version != key.id.version)
                        throw RoomAssemblyException("CAPABILITY_VERSION_MISMATCH", key.id.value)
                    if (previous != null && previous.contract != key.contract)
                        throw RoomAssemblyException("CAPABILITY_CONTRACT_MISMATCH", key.id.value)
                    // 标准能力 ID 固定绑定标准接口；自定义能力不受限。
                    val standard = StandardRoomCapabilityContracts.standardContractFor(key.id)
                    if (standard != null && standard.contract != key.contract)
                        throw RoomAssemblyException("CAPABILITY_CONTRACT_MISMATCH", key.id.value)
                }
        }
        val owners = linkedMapOf<RoomCapabilityId, Pair<RoomCapabilityKey<*>, RoomComponentRegistry.Provider>>()
        selected.forEach { provider -> provider.definition.provides.forEach { key ->
            if (owners.putIfAbsent(key.id, key to provider) != null) throw RoomAssemblyException("DUPLICATE_PROVIDER", key.id.value)
        } }
        val missing = profile.required - owners.keys
        if (missing.isNotEmpty()) throw RoomAssemblyException("TYPE_REQUIRED", missing.sortedBy { it.value }.first().value)
        val edges = selected.associateWith { provider ->
            provider.definition.requires.map { required ->
                val owner = owners[required.id] ?: throw RoomAssemblyException("CAPABILITY_MISSING", required.id.value)
                if (owner.first.contract != required.contract) throw RoomAssemblyException("CAPABILITY_CONTRACT_MISMATCH", required.id.value)
                owner.second
            }.toSet()
        }
        val remaining = selected.toMutableList()
        val ordered = mutableListOf<RoomComponentRegistry.Provider>()
        while (remaining.isNotEmpty()) {
            val next = remaining.firstOrNull { edges.getValue(it).all(ordered::contains) }
                ?: throw RoomAssemblyException("DEPENDENCY_CYCLE", remaining.joinToString { it.definition.id.value })
            ordered += next
            remaining.remove(next)
        }
        return RoomAssemblyPlan(type, Collections.unmodifiableList(ordered))
    }
}
