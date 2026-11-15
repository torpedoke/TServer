package tserver.runtime.plugin

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tserver.api.AuthenticatedAccount
import tserver.api.Plugin
import tserver.api.PluginApiLevel
import tserver.api.application.PluginState
import tserver.api.room.*
import tserver.room.*
import tserver.runtime.room.RoomCompositionBuilder
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import javax.tools.DiagnosticCollector
import javax.tools.JavaFileObject
import javax.tools.ToolProvider

/**
 * Trusted, deterministic test credential providers, NOT a production passwordless-login design.
 * javac sees only server-api, room-contract and the host Kotlin stdlib, never runtime or test classes.
 */
class EntryProviderIsolationTest {
    private val connectionKey = StandardRoomCapabilityContracts.CONNECTION
    private val authenticationKey = StandardRoomCapabilityContracts.AUTHENTICATION
    private val routingKey = StandardRoomCapabilityContracts.ENTRY_ROUTING
    private val keys: Set<RoomCapabilityKey<*>> = setOf(connectionKey, authenticationKey, routingKey)
    private val consume = keys.map { it.id }.toSet()
    private val componentId = RoomComponentId("core.fixture-entry-services")
    private val server = ServerRef(ClusterId("fixture"), ServerId("isolation"))
    private val ref = RoomRef(server, RoomInstanceId("entry"))

    private data class ProviderFixture(
        val id: String,
        val main: String,
        val provider: String,
        val subject: String,
        val pool: String,
        val condition: String,
        val probe: String = "entry-provider-fixture." + UUID.randomUUID(),
    )

    private fun alpha() = ProviderFixture("fixture-alpha", "IndependentAlphaProvider", "fixture-alpha-credentials",
        "opaque:alpha/17", "alpha-games", """if (snapshot.size() != 1) throw new IllegalStateException("Requires one connection");""")
    private fun beta() = ProviderFixture("fixture-beta", "IndependentBetaProvider", "fixture-beta-proof",
        "opaque:beta/92", "beta-games", "if (snapshot.isEmpty() || !connections.connections().contains(snapshot.get(0))) " +
            """throw new IllegalStateException("Requires a stable live snapshot");""")

    private data class AuthenticationCall(val connection: ConnectionRef, val account: AuthenticatedAccount)
    private data class RouteCall(val connection: ConnectionRef, val account: AuthenticatedAccount, val pool: PoolId)

    /** One component and one set of service objects, shared by both independently loaded consumers. */
    private inner class HostServices {
        val liveConnection = ConnectionRef(ref, ConnectionId("live-player"))
        val clientIdentity = ConnectionIdentity("FixtureDisplayName", "untrusted-client-fingerprint")
        val authentications = mutableListOf<AuthenticationCall>()
        val routes = mutableListOf<RouteCall>()
        var publications = 0

        private val connections = object : RoomConnectionCapability {
            override fun connections(): List<ConnectionRef> = listOf(liveConnection)
            override fun disconnect(connection: ConnectionRef, reason: RoomDisconnectReason): RoomResult<Unit> =
                error("Fixture providers must not disconnect clients")
        }
        private val authentication = object : RoomAuthenticationCapability {
            override fun authenticate(connection: ConnectionRef, account: AuthenticatedAccount): RoomResult<Unit> {
                assertSame(liveConnection, connection, "Provider must use the host-issued live ConnectionRef")
                assertNotEquals(clientIdentity.name, account.subject)
                authentications += AuthenticationCall(connection, account)
                return RoomResult.Value(Unit)
            }
            override fun account(connection: ConnectionRef): AuthenticatedAccount? =
                authentications.lastOrNull { it.connection == connection }?.account
            override fun forget(connection: ConnectionRef) = Unit
        }
        private val routing = object : RoomEntryRoutingCapability {
            override fun route(connection: ConnectionRef, pool: PoolId): RoomEntryRouteState {
                assertSame(liveConnection, connection)
                val account = checkNotNull(authentication.account(connection)) { "No fixture identity assertion" }
                routes += RouteCall(connection, account, pool)
                return RoomEntryRouteState.Redirected // Submission only, not destination admission.
            }
            override fun state(connection: ConnectionRef): RoomEntryRouteState = RoomEntryRouteState.Idle
            override fun forget(connection: ConnectionRef) = Unit
        }

        fun builder(withAuthentication: Boolean = true): RoomCompositionBuilder = RoomCompositionBuilder().also { builder ->
            val provided = if (withAuthentication) keys else keys - authenticationKey
            builder.registerHostComponent(RoomComponentDefinition(componentId, provided), RoomComponentFactory {
                object : RoomComponent {
                    override fun start(context: RoomComponentContext) {
                        publications++
                        context.publish(connectionKey, connections)
                        if (withAuthentication) context.publish(authenticationKey, authentication)
                        context.publish(routingKey, routing)
                    }
                    override fun close(context: RoomCleanupContext) = Unit
                }
            })
        }
    }

    private fun location(type: Class<*>): Path =
        Path.of(requireNotNull(type.protectionDomain.codeSource) { "Missing codeSource: ${type.name}" }.location.toURI())

    /** Explicit javac -classpath, not java.class.path, Gradle's test classpath, or a developer SDK path. */
    private fun publicCompileClasspath(): List<Path> {
        val result = listOf(Plugin::class.java, RoomRef::class.java, Unit::class.java).map(::location).distinct()
        assertFalse(location(RoomCompositionPluginHost::class.java) in result, "runtime must not be a compiler dependency")
        assertFalse(location(javaClass) in result, "test helpers must not be a compiler dependency")
        assertEquals(location(Plugin::class.java), location(RoomAuthenticationCapability::class.java))
        assertEquals(location(Plugin::class.java), location(RoomEntryRoutingCapability::class.java))
        result.forEach { assertTrue(Files.exists(it), "Missing public compiler input: $it") }
        return result
    }

    private fun compile(directory: Path, fixture: ProviderFixture, required: Boolean = true): Path {
        Files.createDirectories(directory)
        val scratch = Files.createTempDirectory(directory, ".public-provider-javac-")
        val sources = Files.createDirectories(scratch.resolve("sources"))
        val source = sources.resolve("${fixture.main}.java")
        Files.writeString(source, javaSource(fixture), Charsets.UTF_8)
        val classes = Files.createDirectories(scratch.resolve("classes"))
        val compiler = requireNotNull(ToolProvider.getSystemJavaCompiler()) { "Provider isolation acceptance requires a JDK" }
        val diagnostics = DiagnosticCollector<JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, Locale.ROOT, Charsets.UTF_8).use { manager ->
            val options = listOf("-encoding", "UTF-8", "-proc:none", "-implicit:none", "-classpath",
                publicCompileClasspath().joinToString(File.pathSeparator), "-sourcepath", sources.toString(), "-d", classes.toString())
            val compiled = compiler.getTask(null, manager, diagnostics, options, null,
                manager.getJavaFileObjects(source.toFile())).call()
            assertTrue(compiled, "Public-only Java fixture compilation failed:\n" + diagnostics.diagnostics.joinToString("\n"))
        }
        val jarPath = directory.resolve("${fixture.id}.jar")
        JarOutputStream(Files.newOutputStream(jarPath)).use { jar ->
            val kind = if (required) "required" else "optional"
            val declarations = consume.sortedBy { it.value }.joinToString(",") { "${it.value}@${it.version}" }
            val metadata = "id=${fixture.id}\nname=Independent fixture\nversion=1\nauthor=Tests\n" +
                "api-version=${PluginApiLevel.CURRENT}\nmain=independent.${fixture.main}\nlifecycle=room\n" +
                "host-capabilities.required=core.room.capabilities\nroom-capabilities.$kind=$declarations\n"
            jar.putNextEntry(JarEntry("tserver-plugin.properties"))
            jar.write(metadata.toByteArray(Charsets.UTF_8))
            jar.closeEntry()
            Files.walk(classes).use { paths ->
                paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }.sorted().forEach { file ->
                    val entry = classes.relativize(file).toString().replace(File.separatorChar, '/')
                    assertTrue(entry.startsWith("independent/"), "Do not bundle SDK or host classes")
                    jar.putNextEntry(JarEntry(entry))
                    Files.copy(file, jar)
                    jar.closeEntry()
                }
            }
        }
        JarFile(jarPath.toFile()).use { jar ->
            assertNotNull(jar.getJarEntry("independent/${fixture.main}.class"))
            assertTrue(jar.entries().asSequence().all { it.name == "tserver-plugin.properties" || it.name.startsWith("independent/") })
        }
        return jarPath
    }

    private fun acceptedCatalog(root: Path, fixtures: List<ProviderFixture>): PluginCatalog = PluginCatalog.scan(root).also {
        assertEquals(fixtures.map { fixture -> fixture.id }.toSet(), it.descriptors.map { descriptor -> descriptor.id }.toSet(),
            "Independent JARs must be accepted before exercising the host: ${it.diagnostics.snapshot()}")
    }

    private fun host(root: Path, catalog: PluginCatalog, services: HostServices, grants: Map<String, RoomPluginGrants>,
        withAuthentication: Boolean = true,
        selected: Set<String> = catalog.descriptors.map { it.id }.toSet(),
    ) = RoomCompositionPluginHost(root, catalog, services.builder(withAuthentication),
        server, StandardRoomTypes.ROOM, components = setOf(componentId), grants = grants,
        requiredPlugins = selected, includeDefaults = false, roomRef = ref, pluginFilter = { it.id in selected })

    private fun probe(fixture: ProviderFixture, suffix: String): Any =
        requireNotNull(System.getProperties()[fixture.probe + suffix]) { "Missing independent fixture observation: $suffix" }

    private fun clear(fixture: ProviderFixture) {
        for (suffix in listOf(".loader", ".authRetry", ".routeRetry", ".badPoolRetry", ".invalidPoolChecks", ".enabled", ".disabled", ".denied")) {
            System.getProperties().remove(fixture.probe + suffix)
        }
    }

    private fun publicAndHostFingerprints(): List<String> = listOf(Plugin::class.java, RoomRef::class.java,
        RoomAuthenticationCapability::class.java, RoomEntryRoutingCapability::class.java, RoomCompositionPluginHost::class.java).map { type ->
        val resource = "/" + type.name.replace('.', '/') + ".class"
        val bytes = requireNotNull(type.getResourceAsStream(resource)).use { it.readAllBytes() }
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    @Test fun `independent public SDK providers share one host publication and lose handles on disable`(@TempDir root: Path) {
        val before = publicAndHostFingerprints()
        val fixtures = listOf(alpha(), beta())
        fixtures.forEach { compile(root, it) }
        val catalog = acceptedCatalog(root, fixtures)
        val services = HostServices()
        val grants = fixtures.associate { it.id to RoomPluginGrants(consume = consume) }
        val host = host(root, catalog, services, grants)
        try {
            assertEquals(RoomResult.Value(ref), host.open())
            assertEquals(fixtures.map { it.id }.toSet(), host.enabledPluginIds())
            assertEquals(1, services.publications, "Both consumers must use the same published host services")
            val loaders = fixtures.map { fixture -> probe(fixture, ".loader") as ClassLoader }
            assertNotSame(loaders[0], loaders[1])
            for (loader in loaders) {
                assertNotSame(javaClass.classLoader, loader)
                assertSame(Plugin::class.java, loader.loadClass(Plugin::class.java.name))
                assertSame(RoomRef::class.java, loader.loadClass(RoomRef::class.java.name))
                assertThrows(ClassNotFoundException::class.java) { loader.loadClass(RoomCompositionPluginHost::class.java.name) }
            }
            for (fixture in fixtures) {
                assertEquals(true, probe(fixture, ".enabled"))
                assertEquals(2, probe(fixture, ".invalidPoolChecks"))
                val assertion = services.authentications.single { it.account.provider == fixture.provider }
                assertSame(services.liveConnection, assertion.connection)
                assertEquals(fixture.subject, assertion.account.subject)
                assertNotEquals(services.clientIdentity.name, assertion.account.subject)
                val route = services.routes.single { it.account.provider == fixture.provider }
                assertEquals(assertion.account, route.account)
                assertEquals(PoolId(fixture.pool), route.pool)
                assertSame(services.liveConnection, route.connection)
            }
            assertEquals(2, services.authentications.size)
            assertEquals(2, services.routes.size)
            host.close()
            for (fixture in fixtures) {
                assertEquals(true, probe(fixture, ".disabled"))
                assertThrows(RoomCapabilityRevokedException::class.java) { (probe(fixture, ".authRetry") as Runnable).run() }
                assertThrows(RoomCapabilityRevokedException::class.java) { (probe(fixture, ".routeRetry") as Runnable).run() }
                assertThrows(RoomCapabilityRevokedException::class.java) { (probe(fixture, ".badPoolRetry") as Runnable).run() }
            }
            assertEquals(2, services.authentications.size)
            assertEquals(2, services.routes.size)
            assertEquals(before, publicAndHostFingerprints(), "Changing consumers must not change host or public contracts")
        } finally {
            try { host.close() } finally { fixtures.forEach(::clear) }
        }
    }

    @Test fun `switching the selected independent provider changes only fixture business assertions`(@TempDir root: Path) {
        val before = publicAndHostFingerprints()
        val fixtures = listOf(alpha(), beta())
        fixtures.forEach { compile(root, it) }
        val catalog = acceptedCatalog(root, fixtures)
        val services = HostServices()
        val grants = fixtures.associate { it.id to RoomPluginGrants(consume = consume) }
        try {
            for (fixture in fixtures) {
                // Only the selected independent JAR changes; the service objects, SDK and host code do not.
                host(root, catalog, services, grants, selected = setOf(fixture.id)).use { host ->
                    assertEquals(RoomResult.Value(ref), host.open())
                    assertEquals(setOf(fixture.id), host.enabledPluginIds())
                    assertEquals(fixture.provider, services.authentications.last().account.provider)
                    assertEquals(fixture.subject, services.authentications.last().account.subject)
                    assertEquals(PoolId(fixture.pool), services.routes.last().pool)
                    assertSame(services.liveConnection, services.routes.last().connection)
                }
            }
            assertEquals(fixtures.map { it.provider }, services.authentications.map { it.account.provider })
            assertEquals(fixtures.map { it.pool }, services.routes.map { it.pool.value })
            assertEquals(before, publicAndHostFingerprints())
        } finally { fixtures.forEach(::clear) }
    }

    @Test fun `manifest declarations without privileged consume grants fail closed before authentication`(@TempDir root: Path) {
        // Required declarations fail during preflight; optional declarations reach find(NotAuthorized).
        for (required in listOf(true, false)) {
            val directory = root.resolve(if (required) "required" else "optional")
            val fixture = alpha()
            compile(directory, fixture, required)
            val catalog = acceptedCatalog(directory, listOf(fixture))
            val services = HostServices()
            val grants = mapOf(fixture.id to RoomPluginGrants(consume = setOf(connectionKey.id)))
            val host = host(directory, catalog, services, grants)
            try {
                assertEquals(RoomResult.Rejected(RoomFailure.FAILED), host.open())
                assertTrue(host.enabledPluginIds().isEmpty())
                assertTrue(host.room == null || host.room!!.admissionDecision() == AdmissionDecision.CLOSED)
                assertTrue(services.authentications.isEmpty())
                assertTrue(services.routes.isEmpty())
                assertNull(System.getProperties()[fixture.probe + ".enabled"])
                assertEquals(if (required) 0 else 1, services.publications)
                if (required) assertNull(System.getProperties()[fixture.probe + ".denied"])
                else assertEquals(RoomCapabilityLookup.NotAuthorized, probe(fixture, ".denied"))
                assertEquals(PluginState.FAILED, catalog.diagnostics.snapshot().single().state)
            } finally { try { host.close() } finally { clear(fixture) } }
        }
    }

    @Test fun `missing authentication provider fails a required independent plugin closed`(@TempDir root: Path) {
        val fixture = beta()
        compile(root, fixture)
        val catalog = acceptedCatalog(root, listOf(fixture))
        val services = HostServices()
        val host = host(root, catalog, services, mapOf(fixture.id to RoomPluginGrants(consume = consume)), withAuthentication = false)
        try {
            assertEquals(RoomResult.Rejected(RoomFailure.FAILED), host.open())
            assertTrue(host.enabledPluginIds().isEmpty())
            assertTrue(services.authentications.isEmpty())
            assertTrue(services.routes.isEmpty())
            assertNull(System.getProperties()[fixture.probe + ".enabled"])
            assertEquals(0, services.publications)
            assertEquals("ROOM_CAPABILITY_MISSING", catalog.diagnostics.snapshot().single().code)
            assertEquals(PluginState.FAILED, catalog.diagnostics.snapshot().single().state)
        } finally { try { host.close() } finally { clear(fixture) } }
    }

    private fun javaSource(fixture: ProviderFixture): String = """
        package independent;
        import java.lang.reflect.Proxy;
        import java.util.*;
        import tserver.api.*;
        import tserver.api.room.*;
        import tserver.room.*;

        // Trusted deterministic acceptance fixture, not a production credential verifier.
        public final class ${fixture.main} implements Plugin {
            private static final String PROBE = "${fixture.probe}";
            private static <T> T require(PluginRoomCapabilities view, RoomCapabilityKey<T> key) {
                RoomCapabilityLookup<T> found = view.find(key);
                if (!(found instanceof RoomCapabilityLookup.Available)) {
                    System.getProperties().put(PROBE + ".denied", found);
                    throw new IllegalStateException("Capability refused: " + found);
                }
                return key.getContract().cast(((RoomCapabilityLookup.Available<?>) found).getCapability());
            }
            @Override public void onEnable(PluginContext context) {
                PluginRoomCapabilities view = context.getRoomCapabilities();
                RoomConnectionCapability connections = require(view, StandardRoomCapabilityContracts.INSTANCE.getCONNECTION());
                RoomAuthenticationCapability authentication = require(view, StandardRoomCapabilityContracts.INSTANCE.getAUTHENTICATION());
                RoomEntryRoutingCapability routing = require(view, StandardRoomCapabilityContracts.INSTANCE.getENTRY_ROUTING());
                if (!Proxy.isProxyClass(connections.getClass()) || !Proxy.isProxyClass(authentication.getClass()) ||
                    !Proxy.isProxyClass(routing.getClass())) throw new IllegalStateException("Expected host lease proxies");
                List<ConnectionRef> snapshot = connections.connections();
                if (snapshot == null) throw new IllegalStateException("Connection backend not ready");
                ${fixture.condition}
                ConnectionRef live = snapshot.get(0);
                // Invalid pools must be rejected before authentication or any typed route submission.
                int rejectedPools = 0;
                for (String badPool : new String[] { "", "../outside" }) {
                    RoomEntryRouteState rejected = routing.routePool(live, badPool);
                    if (!(rejected instanceof RoomEntryRouteState.Rejected) ||
                        ((RoomEntryRouteState.Rejected) rejected).getFailure() != RoomFailure.INVALID_ARGUMENT) {
                        throw new IllegalStateException("Invalid pool was not rejected by the public bridge");
                    }
                    rejectedPools++;
                }
                System.getProperties().put(PROBE + ".invalidPoolChecks", Integer.valueOf(rejectedPools));
                AuthenticatedAccount account = new AuthenticatedAccount("fixture-account-${fixture.id}", "${fixture.provider}", "${fixture.subject}");
                if (!(authentication.authenticate(live, account) instanceof RoomResult.Value)) {
                    throw new IllegalStateException("Host rejected trusted fixture assertion");
                }
                if (routing.routePool(live, "${fixture.pool}") != RoomEntryRouteState.Redirected.INSTANCE) {
                    throw new IllegalStateException("Host did not submit fixture route");
                }
                System.getProperties().put(PROBE + ".loader", getClass().getClassLoader());
                System.getProperties().put(PROBE + ".authRetry", (Runnable) () -> authentication.authenticate(live, account));
                System.getProperties().put(PROBE + ".routeRetry", (Runnable) () -> routing.routePool(live, "${fixture.pool}"));
                System.getProperties().put(PROBE + ".badPoolRetry", (Runnable) () -> routing.routePool(live, "../outside"));
                System.getProperties().put(PROBE + ".enabled", Boolean.TRUE);
            }
            @Override public void onDisable() { System.getProperties().put(PROBE + ".disabled", Boolean.TRUE); }
        }
    """.trimIndent()
}
