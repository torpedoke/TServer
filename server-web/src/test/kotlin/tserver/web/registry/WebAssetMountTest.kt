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
import java.util.concurrent.CompletableFuture

class WebAssetMountTest {
    private val registry = WebRouteRegistry()
    private val lease = registry.owner("demo")

    private fun handler(): WebHandler = WebHandler { CompletableFuture.completedFuture(WebResponse.text("ok")) }

    private fun assetMatch(path: String): WebResolution.AssetMatch =
        registry.resolve(WebMethod.GET, path) as? WebResolution.AssetMatch
            ?: error("期望资源匹配: $path -> ${registry.resolve(WebMethod.GET, path)}")

    @Test
    fun `oversized resource roots are rejected before unicode scanning`() {
        val oversized = "x".repeat(AssetPathRules.MAX_RESOURCE_ROOT_LENGTH) + "\uD800"
        assertEquals(WebPathError.TOO_LONG,
            assertThrows(WebPathException::class.java) { lease.assets("/", oversized, WebAccess.Public) }.reason)
    }

    @Test
    fun `assets are mounted under the short root with a legacy ui alias`() {
        lease.assets("/", "panel", WebAccess.Public)

        val match = assetMatch("/demo/index.html")
        assertEquals("/", match.mountPath)
        assertEquals("panel", match.resourceRoot)
        assertEquals("index.html", match.relativePath)
        assertEquals("panel/index.html", match.resourceName)
        assertEquals(WebAccess.Public, match.access)
        assertEquals("demo", match.pluginId)
        assertTrue(match.isActive())
        assertEquals("/demo", lease.uiPrefix)

        val legacy = assetMatch("/plugins/demo/ui/index.html")
        assertEquals("panel/index.html", legacy.resourceName)

        // 资源挂载不能吞掉 API 前缀。
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/demo/api/v1/index.html"))
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/index.html"))
    }

    @Test
    fun `mount root matches the bare short path and legacy ui prefix`() {
        lease.assets("/", "panel", WebAccess.Public)
        val match = assetMatch("/demo")
        assertEquals("", match.relativePath)
        assertEquals("panel", match.resourceName)
        assertEquals("/demo", match.canonicalPath)
        assertEquals("/plugins/demo/ui", assetMatch("/plugins/demo/ui").canonicalPath)
    }

    @Test
    fun `the longest matching mount wins`() {
        lease.assets("/", "root", WebAccess.Public)
        lease.assets("/panel", "panel/", WebAccess.Permission("panel.read"))

        val nested = assetMatch("/plugins/demo/ui/panel/app.js")
        assertEquals("/panel", nested.mountPath)
        assertEquals("panel", nested.resourceRoot)
        assertEquals("app.js", nested.relativePath)
        assertEquals("panel/app.js", nested.resourceName)
        assertEquals(WebAccess.Permission("panel.read"), nested.access)

        val root = assetMatch("/plugins/demo/ui/other/app.js")
        assertEquals("/", root.mountPath)
        assertEquals("root/other/app.js", root.resourceName)
    }

    @Test
    fun `trailing slash on the mount path is normalised`() {
        lease.assets("/panel/", "panel", WebAccess.Public)
        assertEquals("/panel", assetMatch("/plugins/demo/ui/panel").mountPath)
        assertEquals("", assetMatch("/plugins/demo/ui/panel/").relativePath)
        assertEquals("app.js", assetMatch("/plugins/demo/ui/panel/app.js").relativePath)
    }

    @Test
    fun `duplicate mounts conflict within a lease`() {
        lease.assets("/", "one", WebAccess.Public)
        assertThrows(WebRouteConflictException::class.java) {
            lease.assets("/", "two", WebAccess.Public)
        }
        val other = WebRouteRegistry().owner("demo2")
        other.assets("/panel/", "one", WebAccess.Public)
        assertThrows(WebRouteConflictException::class.java) {
            other.assets("/panel", "two", WebAccess.Public)
        }
    }

    @Test
    fun `mount paths reject parameters traversal and encoding`() {
        for (path in listOf("/{name}", "/a/{b}", "/a/../b", "/a%2Fb", "a/b", "/a\\b", "//")) {
            assertThrows(WebPathException::class.java, { lease.assets(path, "panel", WebAccess.Public) }, path)
        }
    }

    @Test
    fun `resource roots must stay inside the jar`() {
        for (root in listOf("", "/panel", "../panel", "panel/../other", "panel//other", "panel\\other", "panel?x", "a b")) {
            assertThrows(WebPathException::class.java, { lease.assets("/", root, WebAccess.Public) }, root)
        }
        assertEquals("panel", AssetPathRules.normalizeResourceRoot("panel/"))
        assertEquals("panel/sub", AssetPathRules.normalizeResourceRoot("panel/sub"))
    }

    @Test
    fun `asset declarations reject lone surrogates but keep legitimate unicode`() {
        for (root in listOf("panel/\uD800", "\uDC00panel", "panel/\uD800x", "panel/😀\uD83D")) {
            assertEquals(
                WebPathError.INVALID_UTF8,
                assertThrows(WebPathException::class.java) {
                    AssetPathRules.normalizeResourceRoot(root)
                }.reason,
                root,
            )
        }
        assertEquals("面板/😀", AssetPathRules.normalizeResourceRoot("面板/😀/"))

        for (mount in listOf("/\uD800", "/a/\uDC00", "/\uDC00/😀")) {
            assertEquals(
                WebPathError.INVALID_UTF8,
                assertThrows(WebPathException::class.java) { lease.assets(mount, "panel", WebAccess.Public) }.reason,
                mount,
            )
        }
        lease.assets("/😀", "面板", WebAccess.Public)
        assertEquals("/😀", assetMatch("/plugins/demo/ui/😀").mountPath)
    }

    @Test
    fun `asset quota is enforced per lease`() {
        val limited = WebRouteRegistry(maxAssetMountsPerOwner = 1).owner("tiny")
        limited.assets("/", "one", WebAccess.Public)
        assertThrows(WebRegistrationQuotaException::class.java) {
            limited.assets("/panel", "two", WebAccess.Public)
        }
    }

    @Test
    fun `asset mounts must fit the full ui path budget`() {
        val maxDeclared = WebPathRules.MAX_SEGMENTS - WebRouteRegistry.UI_PREFIX_DEPTH
        val declared = "/" + (1..maxDeclared).joinToString("/") { "d$it" }
        lease.assets(declared, "root", WebAccess.Public)

        val fullPath = "/plugins/demo/ui$declared"
        assertEquals(WebPathRules.MAX_SEGMENTS, WebPathRules.normalize(fullPath).depth)
        val match = assetMatch(fullPath)
        assertEquals(declared, match.mountPath)
        assertEquals("", match.relativePath)

        val tooDeep = "/" + (1..maxDeclared + 1).joinToString("/") { "d$it" }
        assertEquals(
            WebPathError.TOO_MANY_SEGMENTS,
            assertThrows(WebPathException::class.java) { lease.assets(tooDeep, "root", WebAccess.Public) }.reason,
        )
    }

    @Test
    fun `closing an asset registration removes only that mount`() {
        val first = lease.assets("/", "root", WebAccess.Public)
        lease.assets("/panel", "panel", WebAccess.Public)

        first.close()
        first.close()
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/plugins/demo/ui/index.html"))
        assertEquals("/panel", assetMatch("/plugins/demo/ui/panel/index.html").mountPath)
    }

    @Test
    fun `lease close revokes asset mounts and stale matches`() {
        lease.assets("/", "panel", WebAccess.Public)
        val match = assetMatch("/plugins/demo/ui/index.html")
        assertTrue(match.isActive())

        lease.close()
        assertFalse(match.isActive())
        assertEquals(WebResolution.NotFound, registry.resolve(WebMethod.GET, "/plugins/demo/ui/index.html"))
    }

    @Test
    fun `assets and routes coexist without stealing each other`() {
        lease.register(WebRoute(WebMethod.GET, "/status", WebAccess.Public), handler())
        lease.assets("/", "panel", WebAccess.Public)

        assertTrue(registry.resolve(WebMethod.GET, "/plugins/demo/api/v1/status") is WebResolution.RouteMatch)
        assertTrue(registry.resolve(WebMethod.GET, "/plugins/demo/ui/status") is WebResolution.AssetMatch)
        assertEquals(
            WebResolution.InvalidPath(WebPathError.DOT_SEGMENT),
            registry.resolve(WebMethod.GET, "/plugins/demo/ui/../api/v1/status"),
        )
    }
}
