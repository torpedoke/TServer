package tserver.runtime.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tserver.api.AuthenticatedAccount
import tserver.api.room.*
import tserver.game.OperationResult
import tserver.room.*
import java.lang.reflect.Proxy

class PrivilegedRoomCapabilityGrantTest {
    private val authentication = StandardRoomCapabilityContracts.AUTHENTICATION
    private val routing = StandardRoomCapabilityContracts.ENTRY_ROUTING
    private val connectionKey = StandardRoomCapabilityContracts.CONNECTION
    private val questionKey = StandardRoomCapabilityContracts.QUESTION
    private val privileged: Set<RoomCapabilityKey<*>> = setOf(authentication, routing)
    private val ordinary: Set<RoomCapabilityKey<*>> = setOf(connectionKey, questionKey)
    private val privilegedIds = privileged.map { it.id }.toSet()
    private val providerId = RoomComponentId("trusted.services")
    private val consumerId = RoomComponentId("probe.consumer")
    private val ref = RoomRef(ServerRef(ClusterId("test"), ServerId("server")), RoomInstanceId("grant-test"))
    private val connection = ConnectionRef(ref, ConnectionId("player"))
    private val account = AuthenticatedAccount("account-1", "independent-provider", "subject-not-player-name")
    private val pool = PoolId("games")

    private fun contributor(definition: RoomComponentDefinition, factory: RoomComponentFactory) =
        object : RoomComponentContributor {
            override fun registerRoomComponents(registrar: PluginRoomComponentRegistrar) {
                registrar.register(definition, factory)
            }
        }

    private fun component(start: (RoomComponentContext) -> Unit) = RoomComponentFactory {
        object : RoomComponent {
            override fun start(context: RoomComponentContext) = start.invoke(context)
            override fun close(context: RoomCleanupContext) = Unit
        }
    }

    private fun <T : Any> available(view: PluginRoomCapabilities, key: RoomCapabilityKey<T>): T {
        val result = view.find(key)
        assertTrue(result is RoomCapabilityLookup.Available, "Expected available capability: ${key.id}")
        return (result as RoomCapabilityLookup.Available<T>).capability
    }

    private inner class Fixture : AutoCloseable {
        val builder = RoomCompositionBuilder()
        var providerActive = true
        var consumerActive = true
        var pluginActive = true
        var consumerCreations = 0
        var authenticated = 0
        var routed = 0
        var asked = 0
        var disconnected = 0
        var room: ComposedRoom? = null
        lateinit var authenticationHandle: RoomAuthenticationCapability
        lateinit var routingHandle: RoomEntryRoutingCapability
        lateinit var connectionHandle: RoomConnectionCapability
        lateinit var questionHandle: RoomQuestionCapability

        val authenticationService = object : RoomAuthenticationCapability {
            override fun authenticate(connection: ConnectionRef, account: AuthenticatedAccount): RoomResult<Unit> {
                assertEquals(this@PrivilegedRoomCapabilityGrantTest.connection, connection)
                assertEquals(this@PrivilegedRoomCapabilityGrantTest.account, account)
                authenticated++
                return RoomResult.Value(Unit)
            }
            override fun account(connection: ConnectionRef): AuthenticatedAccount? = null
            override fun forget(connection: ConnectionRef) = Unit
        }
        val routingService = object : RoomEntryRoutingCapability {
            override fun route(connection: ConnectionRef, pool: PoolId): RoomEntryRouteState {
                assertEquals(this@PrivilegedRoomCapabilityGrantTest.connection, connection)
                assertEquals(this@PrivilegedRoomCapabilityGrantTest.pool, pool)
                routed++
                return RoomEntryRouteState.InFlight
            }
            override fun state(connection: ConnectionRef): RoomEntryRouteState = RoomEntryRouteState.Idle
            override fun forget(connection: ConnectionRef) = Unit
        }

        init {
            val definition = RoomComponentDefinition(providerId, privileged + ordinary)
            builder.registerContributor("trusted", contributor(definition, component { context ->
                context.publish(authentication, authenticationService)
                context.publish(routing, routingService)
                context.publish(connectionKey, object : RoomConnectionCapability {
                    override fun connections(): List<ConnectionRef> = listOf(connection)
                    override fun disconnect(connection: ConnectionRef, reason: RoomDisconnectReason): RoomResult<Unit> {
                        disconnected++
                        return RoomResult.Value(Unit)
                    }
                })
                context.publish(questionKey, object : RoomQuestionCapability {
                    override fun ask(connection: ConnectionRef, prompt: RoomQuestionPrompt): RoomQuestionSubmission {
                        asked++
                        return RoomQuestionSubmission.Asked(RoomQuestionTicket(connection, "question-1"))
                    }
                    override fun poll(ticket: RoomQuestionTicket): RoomQuestionState = RoomQuestionState.Pending
                    override fun withdraw(ticket: RoomQuestionTicket) = Unit
                })
            }), (privileged + ordinary).map { it.id }.toSet()) { providerActive }
        }

        fun registerConsumer(
            required: Set<RoomCapabilityKey<*>>,
            consumes: Set<RoomCapabilityId> = emptySet(),
            provides: Set<RoomCapabilityId> = emptySet(),
            legacy: Boolean = false,
        ): AutoCloseable {
            val definition = RoomComponentDefinition(consumerId, emptySet(), required)
            val contribution = contributor(definition, RoomComponentFactory {
                consumerCreations++
                component { context ->
                    if (authentication in required) authenticationHandle = context.require(authentication)
                    if (routing in required) routingHandle = context.require(routing)
                    if (connectionKey in required) connectionHandle = context.require(connectionKey)
                    if (questionKey in required) questionHandle = context.require(questionKey)
                }.create(ref)
            })
            return if (legacy) builder.registerContributor("probe", contribution, provides) { consumerActive }
            else builder.registerContributorWithGrants("probe", contribution, provides, consumes) { consumerActive }
        }

        fun open(withConsumer: Boolean = true): ComposedRoom {
            val components = if (withConsumer) setOf(providerId, consumerId) else setOf(providerId)
            val instance = ComposedRoom(ref, builder.plan(StandardRoomTypes.ROOM, components, includeDefaults = false))
            room = instance
            assertEquals(OperationResult.Accepted, instance.open())
            return instance
        }

        fun view(declared: Set<RoomCapabilityId>, granted: Set<RoomCapabilityId>): PluginRoomCapabilities =
            builder.capabilitiesForPlugin(checkNotNull(room), ref, declared, granted) { pluginActive }

        fun assertPrivilegedCalls(auth: RoomAuthenticationCapability, route: RoomEntryRoutingCapability) {
            assertEquals(RoomResult.Value(Unit), auth.authenticate(connection, account))
            assertEquals(RoomEntryRouteState.InFlight, route.route(connection, pool))
        }

        fun assertRevoked(auth: RoomAuthenticationCapability, route: RoomEntryRoutingCapability) {
            val before = authenticated to routed
            assertThrows(RoomCapabilityRevokedException::class.java) { auth.authenticate(connection, account) }
            assertThrows(RoomCapabilityRevokedException::class.java) { route.route(connection, pool) }
            assertEquals(before, authenticated to routed, "Revoked handles must not reach the provider")
        }

        override fun close() {
            try { room?.let { assertEquals(OperationResult.Accepted, it.close()) } }
            finally { builder.close() }
        }
    }

    @Test fun `legacy contributor cannot require authentication or routing without consume grants`() {
        for (key in privileged) Fixture().use { fixture ->
            val failure = assertThrows(IllegalArgumentException::class.java) {
                fixture.registerConsumer(setOf(key), legacy = true)
            }
            assertEquals("Privileged capability consumer not granted", failure.message)
            assertEquals(0, fixture.consumerCreations)
        }
    }

    @Test fun `explicit contributor rejects ungranted privileged requirements before factory creation`() {
        for (key in privileged) Fixture().use { fixture ->
            val failure = assertThrows(IllegalArgumentException::class.java) {
                fixture.registerConsumer(setOf(key))
            }
            assertEquals("Privileged capability consumer not granted", failure.message)
            assertEquals(0, fixture.consumerCreations)
        }
    }

    @Test fun `provide grants never imply privileged consume permission`() {
        for (key in privileged) for (legacy in listOf(false, true)) Fixture().use { fixture ->
            val failure = assertThrows(IllegalArgumentException::class.java) {
                fixture.registerConsumer(setOf(key), provides = setOf(key.id), legacy = legacy)
            }
            assertEquals("Privileged capability consumer not granted", failure.message)
            assertEquals(0, fixture.consumerCreations)
        }
    }

    @Test fun `each privileged dependency requires its own consume grant`() {
        for (key in privileged) Fixture().use { fixture ->
            assertThrows(IllegalArgumentException::class.java) {
                fixture.registerConsumer(privileged, consumes = setOf(key.id))
            }
            assertEquals(0, fixture.consumerCreations)
        }
    }

    @Test fun `explicit consume grants yield proxies revoked by the consumer parent lease`() {
        Fixture().use { fixture ->
            fixture.registerConsumer(privileged, consumes = privilegedIds)
            fixture.open()
            assertTrue(Proxy.isProxyClass(fixture.authenticationHandle.javaClass))
            assertTrue(Proxy.isProxyClass(fixture.routingHandle.javaClass))
            assertNotSame(fixture.authenticationService, fixture.authenticationHandle)
            assertNotSame(fixture.routingService, fixture.routingHandle)
            fixture.assertPrivilegedCalls(fixture.authenticationHandle, fixture.routingHandle)
            assertEquals(1, fixture.authenticated)
            assertEquals(1, fixture.routed)
            fixture.consumerActive = false
            fixture.assertRevoked(fixture.authenticationHandle, fixture.routingHandle)
            fixture.consumerActive = true
            fixture.assertRevoked(fixture.authenticationHandle, fixture.routingHandle)
        }
    }

    @Test fun `provider parent revocation invalidates cached component authentication and route handles`() {
        Fixture().use { fixture ->
            fixture.registerConsumer(privileged, consumes = privilegedIds)
            fixture.open()
            fixture.assertPrivilegedCalls(fixture.authenticationHandle, fixture.routingHandle)
            fixture.providerActive = false
            fixture.assertRevoked(fixture.authenticationHandle, fixture.routingHandle)
            fixture.providerActive = true
            fixture.assertRevoked(fixture.authenticationHandle, fixture.routingHandle)
        }
    }

    @Test fun `connection and question dependencies still work without explicit consume grants`() {
        for (legacy in listOf(false, true)) Fixture().use { fixture ->
            fixture.registerConsumer(ordinary, legacy = legacy)
            fixture.open()
            assertEquals(listOf(connection), fixture.connectionHandle.connections())
            assertEquals(RoomResult.Value(Unit), fixture.connectionHandle.disconnect(connection, RoomDisconnectReason.POLICY))
            val submission = fixture.questionHandle.ask(connection, RoomQuestionPrompt("Continue?"))
            assertTrue(submission is RoomQuestionSubmission.Asked)
            val ticket = (submission as RoomQuestionSubmission.Asked).ticket
            assertEquals(RoomQuestionState.Pending, fixture.questionHandle.poll(ticket))
            fixture.questionHandle.withdraw(ticket)
            assertEquals(1, fixture.disconnected)
            assertEquals(1, fixture.asked)
            assertEquals(0, fixture.authenticated)
            assertEquals(0, fixture.routed)
        }
    }

    @Test fun `direct plugin lookup requires both declaration and grant before returning usable proxies`() {
        Fixture().use { fixture ->
            fixture.open(withConsumer = false)
            val missingDeclaration = fixture.view(emptySet(), privilegedIds)
            val missingGrant = fixture.view(privilegedIds, emptySet())
            val missingBoth = fixture.view(emptySet(), emptySet())
            for (key in privileged) {
                assertEquals(RoomCapabilityLookup.NotAuthorized, missingDeclaration.find(key))
                assertEquals(RoomCapabilityLookup.NotAuthorized, missingGrant.find(key))
                assertEquals(RoomCapabilityLookup.NotAuthorized, missingBoth.find(key))
            }
            assertEquals(0, fixture.authenticated)
            assertEquals(0, fixture.routed)
            val granted = fixture.view(privilegedIds, privilegedIds)
            val auth = available(granted, authentication)
            val route = available(granted, routing)
            assertTrue(Proxy.isProxyClass(auth.javaClass))
            assertTrue(Proxy.isProxyClass(route.javaClass))
            fixture.assertPrivilegedCalls(auth, route)
            assertEquals(1, fixture.authenticated)
            assertEquals(1, fixture.routed)
        }
    }

    @Test fun `a direct grant for one privileged capability never grants the other`() {
        Fixture().use { fixture ->
            fixture.open(withConsumer = false)
            val authOnly = fixture.view(privilegedIds, setOf(authentication.id))
            val routeOnly = fixture.view(privilegedIds, setOf(routing.id))
            assertEquals(RoomCapabilityLookup.NotAuthorized, authOnly.find(routing))
            assertEquals(RoomCapabilityLookup.NotAuthorized, routeOnly.find(authentication))
            fixture.assertPrivilegedCalls(available(authOnly, authentication), available(routeOnly, routing))
        }
    }

    @Test fun `cached plugin handles cannot authenticate or route after plugin or provider revocation`() {
        for (revokeProvider in listOf(false, true)) Fixture().use { fixture ->
            fixture.open(withConsumer = false)
            val view = fixture.view(privilegedIds, privilegedIds)
            val auth = available(view, authentication)
            val route = available(view, routing)
            fixture.assertPrivilegedCalls(auth, route)
            if (revokeProvider) fixture.providerActive = false else fixture.pluginActive = false
            fixture.assertRevoked(auth, route)
            if (revokeProvider) fixture.providerActive = true else fixture.pluginActive = true
            fixture.assertRevoked(auth, route)
            if (!revokeProvider) {
                assertEquals(RoomCapabilityLookup.Stale, view.find(authentication))
                assertEquals(RoomCapabilityLookup.Stale, view.find(routing))
            }
        }
    }
}
