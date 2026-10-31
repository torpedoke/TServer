package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.room.*
import tserver.game.OperationResult
import tserver.game.RejectReason
import tserver.room.*
import tserver.runtime.application.HostState
import tserver.runtime.application.RoomHost

interface TestRoomService { fun value(): String }
interface OtherRoomService { fun value(): String }

class RoomAssemblyTest {
    private val ref = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("room-1"))
    private val alpha = RoomCapabilityKey(RoomCapabilityId("test.alpha"), TestRoomService::class.java)
    private val beta = RoomCapabilityKey(RoomCapabilityId("test.beta"), TestRoomService::class.java)
    private val events = mutableListOf<String>()

    private fun component(
        registry: RoomComponentRegistry,
        name: String,
        provides: Set<RoomCapabilityKey<*>> = emptySet(),
        requires: Set<RoomCapabilityKey<*>> = emptySet(),
        conflicts: Set<RoomComponentId> = emptySet(),
        start: (RoomComponentContext) -> Unit = {},
        close: () -> Unit = {},
    ): RegistrationPair {
        val id = RoomComponentId("core.$name")
        val definition = RoomComponentDefinition(id, provides, requires, conflicts)
        val registration = registry.registerBuiltin(definition, RoomComponentFactory {
            events += "create:$name"
            object : RoomComponent {
                override fun start(context: RoomComponentContext) { events += "start:$name"; start(context) }
                override fun close(context: RoomCleanupContext) { events += "close:$name"; close() }
            }
        })
        return RegistrationPair(id, registration)
    }
    private data class RegistrationPair(val id: RoomComponentId, val registration: tserver.api.Registration)
    private fun plan(registry: RoomComponentRegistry, vararg ids: RoomComponentId) =
        RoomAssemblyPlanner(registry).plan(StandardRoomTypes.ROOM, ids.toSet())

    @Test fun `admission remains closed until activation and after close`() {
        val room = ComposedRoom(ref, plan(RoomComponentRegistry()))
        assertEquals(AdmissionDecision.CLOSED, room.admissionDecision())
        assertEquals(OperationResult.Accepted, room.open())
        assertEquals(AdmissionDecision.CLOSED, room.admissionDecision())
        assertEquals(OperationResult.Accepted, room.activateAdmission())
        assertEquals(AdmissionDecision.OPEN, room.admissionDecision())
        assertEquals(OperationResult.Accepted, room.close())
        assertEquals(AdmissionDecision.CLOSED, room.admissionDecision())
    }

    @Test fun `empty room has no implicit components or capabilities`() {
        val plan = plan(RoomComponentRegistry())
        assertTrue(plan.components.isEmpty()); assertTrue(plan.capabilities.isEmpty())
        val room = ComposedRoom(ref, plan)
        assertEquals(OperationResult.Accepted, room.open())
        assertEquals(ComposedRoomState.READY, room.state)
        assertTrue(room.capabilities().isEmpty())
        assertEquals(OperationResult.Accepted, room.close())
        assertTrue(room.isCloseConfirmed())
    }

    @Test fun `dependencies determine order and cleanup is reversed`() {
        val registry = RoomComponentRegistry()
        val consumer = component(registry, "a-consumer", setOf(beta), setOf(alpha), start = { ctx ->
            val dependency = ctx.require(alpha)
            ctx.publish(beta, object : TestRoomService { override fun value() = "consumer:${dependency.value()}" })
        })
        val provider = component(registry, "z-provider", setOf(alpha), start = { ctx ->
            ctx.publish(alpha, object : TestRoomService { override fun value() = "ready" })
        })
        val room = ComposedRoom(ref, plan(registry, consumer.id, provider.id))
        assertEquals(OperationResult.Accepted, room.open())
        val view = room.pluginAccess(ref, setOf(beta.id), setOf(beta.id)) { true }
        val service = (view.find(beta) as RoomCapabilityLookup.Available).capability
        assertEquals("consumer:ready", service.value())
        assertEquals(OperationResult.Accepted, room.close())
        assertEquals(listOf("create:z-provider", "start:z-provider", "create:a-consumer", "start:a-consumer", "close:a-consumer", "close:z-provider"), events)
        assertThrows(RoomCapabilityRevokedException::class.java) { service.value() }
    }

    @Test fun `invalid assembly rejects before invoking factories`() {
        fun errorCode(block: () -> Unit) = assertThrows(RoomAssemblyException::class.java, block).code
        val missing = RoomComponentRegistry()
        val uses = component(missing, "uses", requires = setOf(alpha))
        assertEquals("CAPABILITY_MISSING", errorCode { plan(missing, uses.id) })
        val duplicate = RoomComponentRegistry()
        val a = component(duplicate, "one", setOf(alpha)); val b = component(duplicate, "two", setOf(alpha))
        assertEquals("DUPLICATE_PROVIDER", errorCode { plan(duplicate, a.id, b.id) })
        val cyclic = RoomComponentRegistry()
        val x = component(cyclic, "x", setOf(alpha), setOf(beta)); val y = component(cyclic, "y", setOf(beta), setOf(alpha))
        assertEquals("DEPENDENCY_CYCLE", errorCode { plan(cyclic, x.id, y.id) })
        val conflict = RoomComponentRegistry()
        val c = component(conflict, "conflict", conflicts = setOf(RoomComponentId("core.other")))
        val d = component(conflict, "other")
        assertEquals("COMPONENT_CONFLICT", errorCode { plan(conflict, c.id, d.id) })
        assertTrue(events.isEmpty())
    }

    @Test fun `standard entry default and mixed room assemble without role inheritance`() {
        val registry = RoomComponentRegistry()
        val entryKeys = setOf(StandardRoomCapabilities.CONNECTION, StandardRoomCapabilities.QUESTION, StandardRoomCapabilities.REDIRECT)
            .map { StandardRoomCapabilityContracts.bindings.getValue(it) }.toSet()
        val gameKeys = setOf(StandardRoomCapabilities.GAME_ENGINE, StandardRoomCapabilities.AUTHORITATIVE_GAME, StandardRoomCapabilities.START_GAME)
            .map { StandardRoomCapabilityContracts.bindings.getValue(it) }.toSet()
        fun register(id: RoomComponentId, keys: Set<RoomCapabilityKey<*>>) {
            registry.registerBuiltin(RoomComponentDefinition(id, keys), RoomComponentFactory {
                object : RoomComponent {
                    override fun start(context: RoomComponentContext) {
                        keys.forEach { key -> publish(context, key) }
                    }
                    override fun close(context: RoomCleanupContext) {}
                    private fun <T : Any> publish(context: RoomComponentContext, key: RoomCapabilityKey<T>) {
                        context.publish(key, key.contract.cast(java.lang.reflect.Proxy.newProxyInstance(
                            key.contract.classLoader, arrayOf(key.contract)
                        ) { _, method, _ ->
                            when (method.name) { "toString" -> key.id.value; "hashCode" -> key.id.value.hashCode(); "equals" -> false; else -> null }
                        }) as T)
                    }
                }
            })
        }
        register(StandardRoomComponents.ENTRY_PROTOCOL, entryKeys)
        register(StandardRoomComponents.OFFICIAL_GAME, gameKeys)
        val planner = RoomAssemblyPlanner(registry)
        val entry = planner.plan(StandardRoomTypes.ENTRY)
        assertEquals(setOf(StandardRoomComponents.ENTRY_PROTOCOL), entry.components.toSet())
        assertEquals(OperationResult.Accepted, ComposedRoom(ref, entry).open())
        val mixed = planner.plan(StandardRoomTypes.ROOM, setOf(StandardRoomComponents.ENTRY_PROTOCOL, StandardRoomComponents.OFFICIAL_GAME))
        assertTrue(StandardRoomCapabilities.START_GAME in mixed.capabilities)
        val host = ComposedRoomHost(ref.server, mixed)
        val first = (host.open() as RoomResult.Value).value
        assertEquals(RoomResult.Value(Unit), host.close(first))
        val second = (host.open() as RoomResult.Value).value
        assertNotEquals(first, second)
        assertEquals(RoomResult.Rejected(RoomFailure.STALE_ROOM), host.close(first))
        assertEquals(RoomResult.Value(Unit), host.close(second))
    }

    @Test fun `entry forbids engine and game requires real providers`() {
        val registry = RoomComponentRegistry()
        val forbidden = RoomCapabilityKey(StandardRoomCapabilities.GAME_ENGINE, TestRoomService::class.java)
        val component = component(registry, "engine", setOf(forbidden))
        val error = assertThrows(RoomAssemblyException::class.java) {
            RoomAssemblyPlanner(registry).plan(StandardRoomTypes.ENTRY, setOf(component.id), includeDefaults = false)
        }
        assertEquals("TYPE_FORBIDDEN", error.code)
        val missing = assertThrows(RoomAssemblyException::class.java) {
            RoomAssemblyPlanner(RoomComponentRegistry()).plan(StandardRoomTypes.GAME, includeDefaults = false)
        }
        assertEquals("TYPE_REQUIRED", missing.code)
        assertTrue(events.isEmpty())
    }

    @Test fun `entry type rejects plugin supplying engine or start even if granted`() {
        val registry = RoomComponentRegistry()
        val key = RoomCapabilityKey(StandardRoomCapabilities.START_GAME, TestRoomService::class.java)
        var active = true
        val registrar = registry.pluginRegistrar("example", { active }, setOf(key.id))
        registrar.register(RoomComponentDefinition(RoomComponentId("example.game"), setOf(key)), RoomComponentFactory { error("never") })
        assertEquals("TYPE_FORBIDDEN", assertThrows(RoomAssemblyException::class.java) {
            RoomAssemblyPlanner(registry).plan(StandardRoomTypes.ENTRY, setOf(RoomComponentId("example.game")), false)
        }.code)
        active = false
    }

    @Test fun `failed startup retains failed cleanup under RoomHost and retries without losing instance`() {
        val registry = RoomComponentRegistry()
        var failClose = true
        val a = component(registry, "a", close = { if (failClose) error("close") })
        val b = component(registry, "b", start = { error("start") })
        val plan = plan(registry, a.id, b.id)
        val host = RoomHost { ComposedRoom(ref, plan) }
        assertEquals(OperationResult.Rejected(RejectReason.OPEN_FAILED), host.open())
        assertEquals(HostState.CLEANUP_FAILED, host.state)
        assertEquals(ref, host.room?.ref)
        assertEquals(OperationResult.Rejected(RejectReason.INVALID_STATE), host.open())
        assertEquals(listOf("create:a", "start:a", "create:b", "start:b", "close:b", "close:a"), events)
        failClose = false
        assertEquals(OperationResult.Accepted, host.close())
        assertEquals(HostState.CLOSED, host.state)
        assertEquals("close:a", events.last())
        assertNull(host.room)
    }

    @Test fun `capability availability cannot outlive plugin or provider lease`() {
        val registry = RoomComponentRegistry()
        val provider = component(registry, "provider", setOf(alpha), start = { ctx ->
            ctx.publish(alpha, object : TestRoomService { override fun value() = "ok" })
        })
        val room = ComposedRoom(ref, plan(registry, provider.id))
        assertEquals(OperationResult.Accepted, room.open())
        var pluginActive = true
        val denied = room.pluginAccess(ref, emptySet(), setOf(alpha.id)) { true }
        assertEquals(RoomCapabilityLookup.NotAuthorized, denied.find(alpha))
        val stale = room.pluginAccess(ref.copy(instance = RoomInstanceId("old")), setOf(alpha.id), setOf(alpha.id)) { true }
        assertEquals(RoomCapabilityLookup.Stale, stale.find(alpha))
        val view = room.pluginAccess(ref, setOf(alpha.id), setOf(alpha.id)) { pluginActive }
        val service = (view.find(alpha) as RoomCapabilityLookup.Available).capability
        assertEquals("ok", service.value())
        pluginActive = false
        assertThrows(RoomCapabilityRevokedException::class.java) { service.value() }
        pluginActive = true
        assertThrows(RoomCapabilityRevokedException::class.java) { service.value() }
        val newView = room.pluginAccess(ref, setOf(alpha.id), setOf(alpha.id)) { true }
        val newService = (newView.find(alpha) as RoomCapabilityLookup.Available).capability
        provider.registration.close()
        assertEquals(ComposedRoomState.DEGRADED, room.state)
        assertThrows(RoomCapabilityRevokedException::class.java) { newService.value() }
        assertEquals(OperationResult.Accepted, room.close())
    }

    @Test fun `contributor registration checks owner grants and revokes with lease`() {
        val registry = RoomComponentRegistry(maxComponents = 8, maxPerPlugin = 1)
        val id = RoomComponentId("example.widget")
        val definition = RoomComponentDefinition(id, setOf(alpha))
        var retained: PluginRoomComponentRegistrar? = null
        val lease = RoomComponentContributorLease(registry, "example", setOf(alpha.id), object : RoomComponentContributor {
            override fun registerRoomComponents(registrar: PluginRoomComponentRegistrar) {
                retained = registrar
                registrar.register(definition, RoomComponentFactory { object : RoomComponent {
                    override fun start(context: RoomComponentContext) { context.publish(alpha, object : TestRoomService { override fun value() = "plugin" }) }
                    override fun close(context: RoomCleanupContext) {}
                } })
                assertThrows(IllegalStateException::class.java) {
                    registrar.register(RoomComponentDefinition(RoomComponentId("example.extra"), emptySet()), RoomComponentFactory { error("unused") })
                }
            }
        })
        val plan = plan(registry, id)
        val room = ComposedRoom(ref, plan)
        assertEquals(OperationResult.Accepted, room.open())
        val view = room.pluginAccess(ref, setOf(alpha.id), setOf(alpha.id)) { true }
        val service = (view.find(alpha) as RoomCapabilityLookup.Available).capability
        lease.close()
        assertThrows(RoomCapabilityRevokedException::class.java) { service.value() }
        assertThrows(IllegalStateException::class.java) { retained!!.register(definition, RoomComponentFactory { error("unused") }) }
        assertEquals(OperationResult.Accepted, room.close())
    }
}
