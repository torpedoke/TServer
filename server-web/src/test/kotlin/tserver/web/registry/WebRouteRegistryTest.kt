package tserver.web.registry

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tserver.api.web.WebAccess
import tserver.api.web.WebHandler
import tserver.api.web.WebMethod
import tserver.api.web.WebResponse
import tserver.api.web.WebRoute
import tserver.api.web.get
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WebRouteRegistryTest {
    private val registry = WebRouteRegistry()
    private val lease = registry.owner("demo")

    private fun handler(): WebHandler = WebHandler { CompletableFuture.completedFuture(WebResponse.text("ok")) }

    private fun route(method: WebMethod, path: String, access: WebAccess = WebAccess.Public) =
        WebRoute(method, path, access)

    private fun routeMatch(method: WebMethod, path: String): WebResolution.RouteMatch {
        val resolution = registry.resolve(method, path)
        assertTrue(resolution is WebResolution.RouteMatch, "期望路由匹配: $path -> $resolution")
        return resolution as WebResolution.RouteMatch
    }

    @Test
    fun `registers routes under the default short api prefix and keeps the legacy alias`() {
        val handler = handler()
        lease.register(route(WebMethod.GET, "/status", WebAccess.Permission("server.read")), handler)

        val match = routeMatch(WebMethod.GET, "/demo/api/v1/status")
        assertEquals("/status", match.pattern)
        assertEquals("/demo/api/v1/status", match.canonicalPath)
        assertEquals(WebMethod.GET, match.method)
        assertEquals(WebAccess.Permission("server.read"), match.access)
        assertEquals(handler, match.handler)
        assertEquals("demo", match.pluginId)
        assertTrue(match.isActive())
        assertEquals("/demo/api/v1", lease.apiPrefix)
        assertEquals("/demo", lease.uiPrefix)

        val legacy = routeMatch(WebMethod.GET, "/plugins/demo/api/v1/status")
        assertEquals("/plugins/demo/api/v1/status", legacy.canonicalPath)
        assertEquals(handler, legacy.handler)
    }

    @Test
    fun `explicit web path changes canonical routing without changing plugin identity`() {
        val first = registry.owner("first-plugin", "first")

        first.register(route(WebMethod.GET, "/status"), handler())

        val canonical = routeMatch(WebMethod.GET, "/first/api/v1/status")
        assertEquals("first-plugin", canonical.pluginId)
        assertEquals("first", canonical.lease.webPath)
        assertEquals("first-plugin", routeMatch(WebMethod.GET, "/plugins/first-plugin/api/v1/status").pluginId)
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/first-plugin/api/v1/status"))
    }

    @Test
    fun `resolve never executes the plugin handler`() {
        val executed = AtomicBoolean(false)
        lease.get("/status", WebAccess.Public) {
            executed.set(true)
            WebResponse.text("ok")
        }
        repeat(3) { assertTrue(registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/status") is WebResolution.RouteMatch) }
        assertFalse(executed.get())
    }

    @Test
    fun `path parameters are decoded once and exposed by name`() {
        lease.register(route(WebMethod.GET, "/rooms/{roomId}/players/{player}"), handler())
        val match = routeMatch(WebMethod.GET, "/plugins/demo/api/v1/rooms/a%20b/players/7")
        assertEquals(mapOf("roomId" to "a b", "player" to "7"), match.pathParameters)
    }

    @Test
    fun `shared parameter edges report the names of the matched pattern`() {
        lease.register(route(WebMethod.GET, "/rooms/{roomId}/info"), handler())
        lease.register(route(WebMethod.GET, "/rooms/{id}/status"), handler())

        assertEquals(
            mapOf("roomId" to "7"),
            routeMatch(WebMethod.GET, "/plugins/demo/api/v1/rooms/7/info").pathParameters,
        )
        assertEquals(
            mapOf("id" to "7"),
            routeMatch(WebMethod.GET, "/plugins/demo/api/v1/rooms/7/status").pathParameters,
        )
    }

    @Test
    fun `parameter names stay correct across shared edges at every depth`() {
        lease.register(route(WebMethod.GET, "/a/{x}"), handler())
        lease.register(route(WebMethod.GET, "/a/{y}/b"), handler())
        lease.register(route(WebMethod.GET, "/a/{z}/b/{w}"), handler())

        assertEquals(mapOf("x" to "1"), routeMatch(WebMethod.GET, "/plugins/demo/api/v1/a/1").pathParameters)
        assertEquals(mapOf("y" to "1"), routeMatch(WebMethod.GET, "/plugins/demo/api/v1/a/1/b").pathParameters)
        assertEquals(
            mapOf("z" to "1", "w" to "2"),
            routeMatch(WebMethod.GET, "/plugins/demo/api/v1/a/1/b/2").pathParameters,
        )
    }

    @Test
    fun `literal segments win over parameters and parameters still match other paths`() {
        lease.register(route(WebMethod.GET, "/rooms/{id}"), handler())
        lease.register(route(WebMethod.GET, "/rooms/current"), handler())

        val literal = routeMatch(WebMethod.GET, "/plugins/demo/api/v1/rooms/current")
        assertEquals("/rooms/current", literal.pattern)
        assertEquals(emptyMap<String, String>(), literal.pathParameters)

        val parameter = routeMatch(WebMethod.GET, "/plugins/demo/api/v1/rooms/42")
        assertEquals("/rooms/{id}", parameter.pattern)
        assertEquals(mapOf("id" to "42"), parameter.pathParameters)
    }

    @Test
    fun `literal priority backtracks when the literal subtree cannot complete`() {
        lease.register(route(WebMethod.GET, "/a/{x}/c"), handler())
        lease.register(route(WebMethod.GET, "/a/b"), handler())

        assertEquals("/a/b", routeMatch(WebMethod.GET, "/plugins/demo/api/v1/a/b").pattern)
        val deeper = routeMatch(WebMethod.GET, "/plugins/demo/api/v1/a/b/c")
        assertEquals("/a/{x}/c", deeper.pattern)
        assertEquals(mapOf("x" to "b"), deeper.pathParameters)
    }

    @Test
    fun `same pattern with a different parameter name conflicts per method`() {
        lease.register(route(WebMethod.GET, "/rooms/{id}"), handler())
        assertThrows(WebRouteConflictException::class.java) {
            lease.register(route(WebMethod.GET, "/rooms/{roomId}"), handler())
        }
        // 其他方法不冲突。
        lease.register(route(WebMethod.POST, "/rooms/{roomId}"), handler())
        assertEquals("/rooms/{id}", routeMatch(WebMethod.GET, "/plugins/demo/api/v1/rooms/1").pattern)
        assertEquals("/rooms/{roomId}", routeMatch(WebMethod.POST, "/plugins/demo/api/v1/rooms/1").pattern)
    }

    @Test
    fun `identical literal routes conflict instead of overriding`() {
        lease.register(route(WebMethod.GET, "/status"), handler())
        assertThrows(WebRouteConflictException::class.java) {
            lease.register(route(WebMethod.GET, "/status"), handler())
        }
    }

    @Test
    fun `trailing slash and single decoding still match the same route`() {
        lease.register(route(WebMethod.GET, "/status"), handler())
        assertEquals("/status", routeMatch(WebMethod.GET, "/plugins/demo/api/v1/status/").pattern)
        assertEquals("/status", routeMatch(WebMethod.GET, "/plugins/demo/api/v1/%73tatus").pattern)
    }

    @Test
    fun `root route matches the bare api prefix`() {
        lease.register(route(WebMethod.GET, "/"), handler())
        assertEquals("/", routeMatch(WebMethod.GET, "/plugins/demo/api/v1").pattern)
        assertEquals("/", routeMatch(WebMethod.GET, "/plugins/demo/api/v1/").pattern)
    }

    @Test
    fun `methods do not fall back to each other`() {
        lease.register(route(WebMethod.GET, "/status"), handler())
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.HEAD, "/plugins/demo/api/v1/status"))
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.POST, "/plugins/demo/api/v1/status"))
    }

    @Test
    fun `core and unknown prefixes are not routable`() {
        lease.register(route(WebMethod.GET, "/status"), handler())
        for (path in listOf(
            "/",
            "/plugins",
            "/plugins/demo",
            "/plugins/demo/api",
            "/plugins/demo/api/v2/status",
            "/plugins/other/api/v1/status",
            "/plugins/demo/other/status",
            "/admin/status",
        )) {
            assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, path), path)
        }
    }

    @Test
    fun `invalid request paths are reported with a reason`() {
        assertEquals(
            WebResolution.InvalidPath(WebPathError.ENCODED_SEPARATOR),
            registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/a%2Fb"),
        )
        assertEquals(
            WebResolution.InvalidPath(WebPathError.DOT_SEGMENT),
            registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/../status"),
        )
        assertEquals(
            WebResolution.InvalidPath(WebPathError.NOT_ABSOLUTE),
            registry.resolve(WebMethod.GET, "plugins/demo/api/v1/status"),
        )
        assertEquals(
            WebResolution.InvalidPath(WebPathError.QUERY_IN_PATH),
            registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/status?x=1"),
        )
        assertEquals(
            WebResolution.InvalidPath(WebPathError.INVALID_UTF8),
            registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/%FF"),
        )
    }

    @Test
    fun `registration close removes only its own route and is idempotent`() {
        val first = lease.register(route(WebMethod.GET, "/one"), handler())
        lease.register(route(WebMethod.GET, "/two"), handler())

        first.close()
        first.close()
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/one"))
        assertTrue(registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/two") is WebResolution.RouteMatch)
    }

    @Test
    fun `lease close revokes every route and rejects further registration`() {
        lease.register(route(WebMethod.GET, "/one"), handler())
        val match = routeMatch(WebMethod.GET, "/plugins/demo/api/v1/one")
        assertTrue(match.isActive())

        lease.close()
        assertFalse(lease.isActive)
        assertFalse(match.isActive())
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/one"))
        assertThrows(IllegalStateException::class.java) { lease.register(route(WebMethod.GET, "/two"), handler()) }
        assertThrows(IllegalStateException::class.java) { lease.assets("/", "panel", WebAccess.Public) }
        lease.close()
    }

    @Test
    fun `a plugin id can only have one live owner at a time`() {
        assertThrows(IllegalStateException::class.java) { registry.owner("demo") }
        lease.close()
        val again = registry.owner("demo")
        assertTrue(again.isActive)
        assertTrue(registry.activePluginIds().contains("demo"))
    }

    @Test
    fun `web paths are unique across live owners and released with their lease`() {
        val first = registry.owner("first", "shared")
        first.register(route(WebMethod.GET, "/status"), handler())

        assertThrows(WebRouteConflictException::class.java) {
            registry.owner("second", "shared")
        }
        assertEquals(setOf("demo", "first"), registry.activePluginIds())
        assertEquals(setOf("demo", "shared"), registry.activeWebPaths())
        assertTrue(registry.resolve(WebMethod.GET, "/shared/api/v1/status") is WebResolution.RouteMatch)

        first.close()
        val second = registry.owner("second", "shared")
        second.register(route(WebMethod.GET, "/status"), handler())

        val match = routeMatch(WebMethod.GET, "/shared/api/v1/status")
        assertEquals("second", match.pluginId)
    }

    @Test
    fun `failed path reservation does not leave the plugin id active`() {
        val first = registry.owner("first", "shared")

        assertThrows(WebRouteConflictException::class.java) {
            registry.owner("second", "shared")
        }

        assertFalse(registry.activePluginIds().contains("second"))
        val retried = registry.owner("second", "second-short")
        assertTrue(retried.isActive)
        first.close()
    }

    @Test
    fun `stale registrations cannot remove routes of a re-enabled plugin`() {
        val staleLease = registry.owner("other")
        val stale = staleLease.register(route(WebMethod.GET, "/status"), handler())
        staleLease.close()

        val freshLease = registry.owner("other")
        val freshHandler = handler()
        freshLease.register(route(WebMethod.GET, "/status"), freshHandler)

        stale.close()
        val match = routeMatch(WebMethod.GET, "/plugins/other/api/v1/status")
        assertEquals(freshHandler, match.handler)
        assertTrue(match.isActive())
    }

    @Test
    fun `per owner route quota is enforced`() {
        val limited = WebRouteRegistry(maxRoutesPerOwner = 2).owner("tiny")
        limited.register(route(WebMethod.GET, "/one"), handler())
        limited.register(route(WebMethod.GET, "/two"), handler())
        assertThrows(WebRegistrationQuotaException::class.java) {
            limited.register(route(WebMethod.GET, "/three"), handler())
        }
        // 其他租约不受影响。
        lease.register(route(WebMethod.GET, "/status"), handler())
    }

    @Test
    fun `route quota counts every method and is restored when a registration closes`() {
        val limitedRegistry = WebRouteRegistry(maxRoutesPerOwner = 3)
        val limited = limitedRegistry.owner("tiny")
        val first = limited.register(route(WebMethod.GET, "/a"), handler())
        limited.register(route(WebMethod.POST, "/b"), handler())
        limited.register(route(WebMethod.PUT, "/c"), handler())
        assertThrows(WebRegistrationQuotaException::class.java) {
            limited.register(route(WebMethod.DELETE, "/d"), handler())
        }

        first.close()
        limited.register(route(WebMethod.DELETE, "/d"), handler())
        assertEquals(WebResolution.NotFound, limitedRegistry.resolve(WebMethod.GET, "/plugins/tiny/api/v1/a"))
        assertTrue(limitedRegistry.resolve(WebMethod.DELETE, "/plugins/tiny/api/v1/d") is WebResolution.RouteMatch)
        assertTrue(limited.isActive)
    }

    @Test
    fun `plugin ids follow the plugin host directory rule`() {
        for (id in listOf(
            "",
            "a/b",
            "..",
            ".",
            "%41",
            "a b",
            "a\\b",
            "x".repeat(65),
            "1abc",
            "Demo",
            "a.b",
            "_abc",
        )) {
            assertThrows(IllegalArgumentException::class.java) { WebRouteRegistry().owner(id) }
        }
        assertEquals("demo", WebRouteRegistry.validatePluginId("demo"))
        assertEquals("plugin_1", WebRouteRegistry.validatePluginId("plugin_1"))
        assertEquals("a-b", WebRouteRegistry.validatePluginId("a-b"))
        assertEquals("a".repeat(64), WebRouteRegistry.validatePluginId("a".repeat(64)))
    }

    @Test
    fun `web paths use one safe segment and reserve the legacy prefix`() {
        for (path in listOf("", "a/b", "..", ".", "%41", "a b", "a\\b", "x".repeat(65), "1abc", "Demo", "a.b", "_abc", "plugins")) {
            assertThrows(IllegalArgumentException::class.java) { WebRouteRegistry().owner("plugin", path) }
        }
        assertEquals("sw", WebRouteRegistry.validateWebPath("sw"))
        assertEquals("plugin_1", WebRouteRegistry.validateWebPath("plugin_1"))
    }

    @Test
    fun `declared routes must fit the full request path budget`() {
        val maxDeclared = WebPathRules.MAX_SEGMENTS - WebRouteRegistry.API_PREFIX_DEPTH
        val declared = "/" + (1..maxDeclared).joinToString("/") { "s$it" }
        lease.register(route(WebMethod.GET, declared), handler())

        val fullPath = "/plugins/demo/api/v1" + declared
        assertEquals(WebPathRules.MAX_SEGMENTS, WebPathRules.normalize(fullPath).depth)
        assertEquals(declared, routeMatch(WebMethod.GET, fullPath).pattern)

        val tooDeep = "/" + (1..maxDeclared + 1).joinToString("/") { "s$it" }
        assertEquals(
            WebPathError.TOO_MANY_SEGMENTS,
            assertThrows(WebPathException::class.java) {
                lease.register(route(WebMethod.GET, tooDeep), handler())
            }.reason,
        )
    }

    @Test
    fun `invalid registration paths are rejected before touching the table`() {
        assertEquals(
            WebPathError.INVALID_PARAMETER,
            assertThrows(WebPathException::class.java) {
                lease.register(route(WebMethod.GET, "/rooms/{*rest}"), handler())
            }.reason,
        )
        assertEquals(
            WebPathError.NOT_ABSOLUTE,
            assertThrows(WebPathException::class.java) {
                lease.register(route(WebMethod.GET, "rooms"), handler())
            }.reason,
        )
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/rooms"))
    }

    @Test
    fun `concurrent resolve observes only complete published versions`() {
        lease.register(route(WebMethod.GET, "/stable"), handler())
        val failures = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val start = CountDownLatch(1)
        val done = CountDownLatch(4)
        val executor = Executors.newFixedThreadPool(4)
        try {
            repeat(4) {
                executor.execute {
                    start.await()
                    try {
                        repeat(400) {
                            val resolution = registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/stable")
                            if (resolution !is WebResolution.RouteMatch) {
                                failures += AssertionError("稳定路由在并发解析中丢失: $resolution")
                            }
                            registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/a%2Fb")
                        }
                    } catch (error: Throwable) {
                        failures += error
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            val counter = AtomicInteger()
            repeat(50) {
                val registration = lease.register(route(WebMethod.GET, "/churn/${counter.incrementAndGet()}"), handler())
                registration.close()
            }
            assertTrue(done.await(30, TimeUnit.SECONDS), "并发解析未在期限内完成")
        } finally {
            executor.shutdownNow()
        }
        assertEquals(emptyList<Throwable>(), failures.toList())
    }

    @Test
    fun `resolution stays usable after the lease is closed and recreated`() {
        lease.register(route(WebMethod.GET, "/status"), handler())
        val match = routeMatch(WebMethod.GET, "/plugins/demo/api/v1/status")

        lease.close()
        assertFalse(match.isActive())
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/status"))

        val recreated = registry.owner("demo")
        recreated.register(route(WebMethod.GET, "/status"), handler())
        assertTrue(registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/status") is WebResolution.RouteMatch)
    }
}
